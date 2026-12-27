package com.abada.engine.core.messaging;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.ActivityHistoryService;
import com.abada.engine.core.AtomicRuntimeCommand;
import com.abada.engine.core.model.ParsedProcessDefinition;
import com.abada.engine.core.model.StartTriggerMeta;
import com.abada.engine.core.model.TimerSpec;
import com.abada.engine.persistence.entity.StartTriggerEntity;
import com.abada.engine.persistence.repository.StartTriggerRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** What starts processes without a person: keeps one row per trigger of each current version, and fires schedules. */
@Service
public class StartTriggerService {
    public static final String PAST_START_DATE = "PAST_START_DATE";

    private static final int MAX_ATTEMPTS = 3;
    private static final Duration RETRY = Duration.ofMinutes(1);

    private final StartTriggerRepository triggers;
    private final AbadaEngine engine;
    private final ActivityHistoryService history;

    public StartTriggerService(StartTriggerRepository triggers, AbadaEngine engine, ActivityHistoryService history) {
        this.triggers = triggers;
        this.engine = engine;
        this.history = history;
    }

    /** A start failed and its transaction rolls back; says which occurrence of which trigger. */
    static final class StartFailedException extends RuntimeException {
        final String triggerId;
        final Instant scheduledFor;

        StartFailedException(String triggerId, Instant scheduledFor, RuntimeException cause) {
            super(cause.getMessage(), cause);
            this.triggerId = triggerId;
            this.scheduledFor = scheduledFor;
        }
    }

    /** One warning per fixed start date that is already past: it never starts anything. */
    public static List<BpmnValidationIssue> warnings(ParsedProcessDefinition definition, Instant now) {
        List<BpmnValidationIssue> warnings = new ArrayList<>();
        for (StartTriggerMeta trigger : definition.getStartTriggers()) {
            if (trigger.isMessage() || trigger.timer().kind() != TimerSpec.Kind.AT
                    || trigger.timer().first(now) != null) continue;
            warnings.add(new BpmnValidationIssue(PAST_START_DATE, ValidationSeverity.WARNING, "The start date "
                    + trigger.timer().value() + " is past; it starts nothing", definition.getId(),
                    definition.getStartEventId(), "abada.io/v1", null, "Give a future date or remove the trigger"));
        }
        return warnings;
    }

    /**
     * Makes the stored triggers those of the version just deployed, in the deployment's transaction. An
     * unchanged trigger keeps its schedule, its count and its pause; a removed one is deleted.
     */
    public void sync(String projectId, ParsedProcessDefinition definition, String deploymentId, Instant now) {
        List<StartTriggerEntity> before = new ArrayList<>(
                triggers.findOfProcessForUpdate(projectId, definition.getId()));
        List<StartTriggerMeta> declared = definition.getStartTriggers();
        for (int position = 0; position < declared.size(); position++) {
            StartTriggerMeta trigger = declared.get(position);
            String fingerprint = trigger.fingerprint();
            StartTriggerEntity row = before.stream().filter(old -> old.getFingerprint().equals(fingerprint))
                    .findFirst().orElse(null);
            if (row != null) before.remove(row);
            else row = create(projectId, definition.getId(), trigger, now);
            row.setDeploymentId(deploymentId);
            row.setPosition(position);
            triggers.save(row);
        }
        triggers.deleteAll(before);
    }

    private static StartTriggerEntity create(String projectId, String processKey, StartTriggerMeta trigger,
            Instant now) {
        StartTriggerEntity row = new StartTriggerEntity();
        row.setProjectId(projectId);
        row.setProcessKey(processKey);
        row.setFingerprint(trigger.fingerprint());
        row.setCreatedAt(now);
        if (trigger.isMessage()) {
            row.setType(StartTriggerEntity.Type.MESSAGE);
            row.setMessageName(trigger.message());
        } else {
            row.setType(StartTriggerEntity.Type.TIMER);
            row.setRemainingStarts(trigger.timer().times());
            schedule(row, trigger.timer().first(now));
        }
        return row;
    }

    /**
     * Starts the instance of the next due schedule and plans its next occurrence, in one transaction.
     * Occurrences missed while no engine ran are not caught up: one instance starts, on the same rhythm
     * afterwards.
     *
     * @return false when nothing is due
     */
    @AtomicRuntimeCommand
    public boolean fireNext(Instant now) {
        StartTriggerEntity row = triggers.claimDue(now).orElse(null);
        if (row == null) return false;
        try {
            StartTriggerMeta trigger = declared(row);
            Map<String, Object> origin = Map.of("trigger", "timer", "triggerId", row.getId(),
                    "scheduledFor", row.getScheduledFor().toString());
            String instanceId = engine.startByTrigger(row.getProjectId(), row.getProcessKey(), "system",
                    trigger.variables(), new AbadaEngine.StartOrigin(origin, 0)).getId();
            row.setLastStartedAt(now);
            row.setLastInstanceId(instanceId);
            row.setLastError(null);
            row.setLastErrorAt(null);
            advance(row, trigger.timer(), now);
            triggers.save(row);
            return true;
        } catch (RuntimeException exception) {
            throw new StartFailedException(row.getId(), row.getScheduledFor(), exception);
        }
    }

    /** Keeps why a start failed, after its transaction rolled back: tried again twice, then skipped. */
    @AtomicRuntimeCommand
    public void recordFailure(String triggerId, Instant scheduledFor, String error, Instant now) {
        StartTriggerEntity row = triggers.findByIdForUpdate(triggerId).orElse(null);
        if (row == null || !scheduledFor.equals(row.getScheduledFor())) return;
        row.setLastError(ProcessMessageService.shorten(error));
        row.setLastErrorAt(now);
        row.setAttempts(row.getAttempts() + 1);
        boolean skipped = row.getAttempts() >= MAX_ATTEMPTS;
        Map<String, Object> details = new LinkedHashMap<>(Map.of("triggerId", triggerId, "projectId",
                row.getProjectId(), "scheduledFor", scheduledFor.toString(), "attempts", row.getAttempts(),
                "skipped", skipped, "error", row.getLastError()));
        if (skipped) advance(row, declared(row).timer(), now);
        else row.setNextFireAt(now.plus(RETRY));
        triggers.save(row);
        history.record("PROCESS_START_FAILED", null, row.getProcessKey(), null, details);
    }

    public List<StartTriggerEntity> list(String projectId) {
        return triggers.findByProjectIdOrderByProcessKeyAscPositionAsc(projectId);
    }

    /**
     * Pauses or resumes one trigger. A paused schedule does not count the occurrences it misses: once
     * resumed it continues with the next one to come. A fixed date that passed meanwhile starts nothing.
     */
    @AtomicRuntimeCommand
    public StartTriggerEntity setPaused(String projectId, String triggerId, boolean paused, Instant now) {
        StartTriggerEntity row = triggers.findForUpdate(projectId, triggerId).orElseThrow(() -> new ApiException(
                HttpStatus.NOT_FOUND, ApiErrorCode.RESOURCE_NOT_FOUND, "Start trigger not found"));
        if (row.isPaused() == paused) return row;
        row.setPaused(paused);
        if (!paused && row.getScheduledFor() != null && !row.getScheduledFor().isAfter(now)) {
            row.setAttempts(0);
            schedule(row, declared(row).timer().after(row.getScheduledFor(), now));
        }
        history.record(paused ? "START_TRIGGER_PAUSED" : "START_TRIGGER_RESUMED", null, row.getProcessKey(), null,
                Map.of("triggerId", triggerId, "projectId", projectId));
        return triggers.save(row);
    }

    /** The declared schedule of a trigger; null for a message. */
    public TimerSpec timer(StartTriggerEntity row) {
        return row.getType() == StartTriggerEntity.Type.MESSAGE ? null : declared(row).timer();
    }

    private StartTriggerMeta declared(StartTriggerEntity row) {
        List<StartTriggerMeta> declared = engine.getStartTriggers(row.getProjectId(), row.getProcessKey());
        if (row.getPosition() >= declared.size()
                || !declared.get(row.getPosition()).fingerprint().equals(row.getFingerprint())) {
            throw new IllegalStateException("Start trigger " + row.getId() + " is not in the current version of '"
                    + row.getProcessKey() + "'");
        }
        return declared.get(row.getPosition());
    }

    private static void advance(StartTriggerEntity row, TimerSpec timer, Instant now) {
        row.setAttempts(0);
        if (row.getRemainingStarts() != null) row.setRemainingStarts(row.getRemainingStarts() - 1);
        boolean ended = row.getRemainingStarts() != null && row.getRemainingStarts() <= 0;
        schedule(row, ended ? null : timer.after(row.getScheduledFor(), now));
    }

    private static void schedule(StartTriggerEntity row, Instant next) {
        // Databases keep microseconds: an occurrence must compare equal once read back.
        Instant stored = next == null ? null : next.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        row.setScheduledFor(stored);
        row.setNextFireAt(stored);
    }
}
