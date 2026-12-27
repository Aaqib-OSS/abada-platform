package com.abada.engine.core.messaging;

import com.abada.engine.lifecycle.WorkDrain;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Starts processes whose schedule is due and tries pending messages again, at the rhythm of the timer jobs. */
@Component
public class AutomaticWorkPoller {
    private static final Logger log = LoggerFactory.getLogger(AutomaticWorkPoller.class);
    private static final int BATCH = 50;

    private final StartTriggerService triggers;
    private final MessageDispatcher messages;
    private final WorkDrain drain;

    public AutomaticWorkPoller(StartTriggerService triggers, MessageDispatcher messages, WorkDrain drain) {
        this.triggers = triggers;
        this.messages = messages;
        this.drain = drain;
    }

    @Scheduled(
            fixedDelayString = "${abada.jobs.poll-interval-ms:60000}",
            initialDelayString = "${abada.jobs.initial-delay-ms:60000}")
    public void poll() {
        if (!drain.tryEnter()) return;
        try {
            Instant now = Instant.now();
            startDue(now);
            messages.deliverDue(now, BATCH);
        } finally {
            drain.exit();
        }
    }

    /** Starts what is due at {@code now}, each start in its own transaction; returns how many started. */
    public int startDue(Instant now) {
        int started = 0;
        for (int tried = 0; tried < BATCH && drain.isAccepting(); tried++) {
            try {
                if (!triggers.fireNext(now)) break;
                started++;
            } catch (StartTriggerService.StartFailedException failed) {
                log.warn("Scheduled start of trigger {} failed: {}", failed.triggerId, failed.getMessage());
                triggers.recordFailure(failed.triggerId, failed.scheduledFor, failed.getMessage(), now);
            }
        }
        return started;
    }
}
