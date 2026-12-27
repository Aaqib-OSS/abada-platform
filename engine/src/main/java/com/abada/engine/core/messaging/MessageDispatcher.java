package com.abada.engine.core.messaging;

import com.abada.engine.lifecycle.WorkDrain;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Decides when a sent message is tried: right after the command that sent it commits, when an instance
 * comes to wait for it, and at each poll until it is delivered or expires.
 */
@Component
public class MessageDispatcher {
    private static final Logger log = LoggerFactory.getLogger(MessageDispatcher.class);

    private final ProcessMessageService messages;
    private final WorkDrain drain;
    private final boolean immediately;

    public MessageDispatcher(ProcessMessageService messages, WorkDrain drain,
            @Value("${abada.messages.deliver-immediately:true}") boolean immediately) {
        this.messages = messages;
        this.drain = drain;
        this.immediately = immediately;
    }

    public void deliverAfterCommit(String messageId) {
        afterCommit(() -> List.of(messageId));
    }

    /** The sender and the receiver both look once they are committed, so neither order loses the message. */
    public void wakeAfterCommit(String projectId, String messageName, String correlationKey) {
        afterCommit(() -> messages.waitingIds(projectId, messageName, correlationKey));
    }

    /** Tries every message that is due; returns how many were handled. */
    public int deliverDue(Instant now, int limit) {
        int handled = 0;
        for (String id : messages.dueIds(now, limit)) {
            if (!drain.isAccepting()) break;
            if (tryDeliver(id, now)) handled++;
        }
        return handled;
    }

    private void afterCommit(Supplier<List<String>> ids) {
        if (!immediately || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // During shutdown the message stays pending; another instance's poll delivers it.
                if (!drain.tryEnter()) return;
                Thread.ofVirtual().name("abada-message").start(() -> {
                    try {
                        for (String id : ids.get()) tryDeliver(id, Instant.now());
                    } catch (RuntimeException exception) {
                        log.warn("Immediate message delivery failed; the next poll retries it: {}",
                                exception.getMessage());
                    } finally {
                        drain.exit();
                    }
                });
            }
        });
    }

    private boolean tryDeliver(String id, Instant now) {
        try {
            return messages.deliver(id, now);
        } catch (RuntimeException exception) {
            log.warn("Delivery of message {} failed and is retried: {}", id, exception.getMessage());
            messages.recordFailure(id, exception.getMessage(), now);
            return true;
        }
    }
}
