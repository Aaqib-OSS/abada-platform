package com.abada.engine.core.model;

import java.io.Serializable;
import java.time.Duration;
import java.util.Map;

/**
 * A {@code message-send} step.
 *
 * @param correlationKey expression giving the key of the instance to reach; null when the message
 *        only starts processes
 * @param variables receiver variable to expression over the sender's variables
 * @param expiresAfter how long the message waits for a receiver
 */
public record MessageSendMeta(String id, String name, String message, String correlationKey,
        Map<String, String> variables, Duration expiresAfter) implements Serializable {

    public static final Duration DEFAULT_EXPIRY = Duration.ofDays(1);
    public static final Duration MIN_EXPIRY = Duration.ofMinutes(1);
    public static final Duration MAX_EXPIRY = Duration.ofDays(365);
}
