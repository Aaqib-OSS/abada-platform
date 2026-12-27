package com.abada.engine.core.model;

import java.io.Serializable;
import java.util.Map;

/**
 * Something that starts an instance without a person: a message with this name, or a schedule.
 * Exactly one of {@code message} and {@code timer} is set.
 *
 * @param variables fixed start variables of a schedule; empty for a message, whose sender gives them
 */
public record StartTriggerMeta(String message, TimerSpec timer, Map<String, Object> variables)
        implements Serializable {

    public static final int MAX_TRIGGERS = 20;

    public boolean isMessage() {
        return message != null;
    }

    /** Identifies what the trigger waits for, so an unchanged one keeps its schedule across versions. */
    public String fingerprint() {
        return isMessage() ? "message " + message
                : String.join(" | ", timer.kind().name(), timer.value(), String.valueOf(timer.timezone()),
                        String.valueOf(timer.from()), String.valueOf(timer.times()));
    }
}
