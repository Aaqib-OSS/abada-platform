package com.abada.engine.dto;

import com.abada.engine.core.model.TimerSpec;
import com.abada.engine.persistence.entity.StartTriggerEntity;
import java.time.Instant;

/**
 * Something that starts a process without a person.
 *
 * @param type {@code MESSAGE} or {@code TIMER}
 * @param nextStartAt when a schedule starts its next instance; null for a message, a paused trigger and a
 *        schedule that has ended
 * @param remainingStarts starts left when the schedule declares {@code times}
 * @param lastError why the last planned start failed; null once one succeeds
 */
public record StartTriggerDTO(String id, String processKey, String type, String messageName, String at, String cron,
        String every, String timezone, Instant nextStartAt, Integer remainingStarts, boolean paused,
        Instant lastStartedAt, String lastInstanceId, String lastError, Instant lastErrorAt) {

    public static StartTriggerDTO from(StartTriggerEntity row, TimerSpec timer) {
        return new StartTriggerDTO(row.getId(), row.getProcessKey(), row.getType().name(), row.getMessageName(),
                value(timer, TimerSpec.Kind.AT), value(timer, TimerSpec.Kind.CRON),
                value(timer, TimerSpec.Kind.EVERY), timer == null ? null : timer.timezone(),
                row.isPaused() ? null : row.getNextFireAt(), row.getRemainingStarts(), row.isPaused(),
                row.getLastStartedAt(), row.getLastInstanceId(), row.getLastError(), row.getLastErrorAt());
    }

    private static String value(TimerSpec timer, TimerSpec.Kind kind) {
        return timer != null && timer.kind() == kind ? timer.value() : null;
    }
}
