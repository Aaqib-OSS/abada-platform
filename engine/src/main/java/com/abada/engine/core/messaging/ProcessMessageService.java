package com.abada.engine.core.messaging;

import com.abada.engine.core.ActivityHistoryService;
import com.abada.engine.core.AtomicRuntimeCommand;
import com.abada.engine.core.EventManager;
import com.abada.engine.core.ProcessInstance;
import com.abada.engine.persistence.entity.ProcessInstanceEntity;
import com.abada.engine.persistence.entity.ProcessMessageEntity;
import com.abada.engine.persistence.repository.ProcessInstanceRepository;
import com.abada.engine.persistence.repository.ProcessMessageRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

/**
 * The messages processes send. A message is stored in the transaction of the step that sent it and
 * delivered in a later one, so a sender never fails or waits because of its receiver. One that finds no
 * receiver is tried again until it expires.
 */
@Service
public class ProcessMessageService {
    private static final Duration FIRST_RETRY = Duration.ofMinutes(1);
    private static final Duration LONGEST_RETRY = Duration.ofMinutes(15);

    private final ProcessMessageRepository messages;
    private final ProcessInstanceRepository instances;
    private final EventManager events;
    private final MessageDispatcher dispatcher;
    private final ActivityHistoryService history;
    private final ObjectMapper json;

    public ProcessMessageService(ProcessMessageRepository messages, ProcessInstanceRepository instances,
            @Lazy EventManager events, @Lazy MessageDispatcher dispatcher, ActivityHistoryService history,
            ObjectMapper json) {
        this.messages = messages;
        this.instances = instances;
        this.events = events;
        this.dispatcher = dispatcher;
        this.history = history;
        this.json = json;
    }

    /** Stores what the instance sent in this command, in the caller's transaction. */
    public void store(ProcessInstance instance) {
        for (ProcessInstance.SentMessage sent : instance.takeSentMessages()) {
            Instant now = Instant.now();
            ProcessMessageEntity message = new ProcessMessageEntity();
            message.setProjectId(instance.getProjectId());
            message.setMessageName(sent.name());
            message.setCorrelationKey(sent.correlationKey());
            message.setVariablesJson(write(sent.variables()));
            message.setStatus(ProcessMessageEntity.Status.PENDING);
            message.setSenderInstanceId(instance.getId());
            message.setSenderActivityId(sent.activityId());
            message.setStartedBy(instance.getStartedBy());
            message.setCreatedAt(now);
            message.setExpiresAt(now.plus(sent.expiresAfter()));
            message.setNextAttemptAt(now);
            messages.save(message);
            Map<String, Object> details = describe(message);
            details.put("expiresAt", message.getExpiresAt().toString());
            history.record("MESSAGE_SENT", instance, sent.activityId(), details);
            dispatcher.deliverAfterCommit(message.getId());
        }
    }

    /**
     * Tries one message once, together with everything its receiver does with it.
     *
     * @return false when it is settled already or another replica is delivering it
     */
    @AtomicRuntimeCommand
    public boolean deliver(String messageId, Instant now) {
        ProcessMessageEntity message = messages.claim(messageId).orElse(null);
        if (message == null) return false;
        if (!message.getExpiresAt().isAfter(now)) {
            expire(message, now);
            return true;
        }
        ProcessInstanceEntity sender = instances.findById(message.getSenderInstanceId()).orElseThrow();
        EventManager.Delivery delivery = events.deliverMessage(message.getProjectId(), message.getMessageName(),
                message.getCorrelationKey(), read(message.getVariablesJson()), message.getStartedBy(),
                sender.getMessageDepth(), message.getId());
        if (delivery.instanceIds().isEmpty()) {
            retryLater(message, now);
        } else {
            settle(message, ProcessMessageEntity.Status.DELIVERED, now);
            Map<String, Object> details = describe(message);
            details.put("started", delivery.started());
            details.put("receiverInstanceIds", delivery.instanceIds());
            record("MESSAGE_DELIVERED", message, details);
        }
        messages.save(message);
        return true;
    }

    /** Keeps why a delivery failed, after its transaction rolled back, and plans the next attempt. */
    @AtomicRuntimeCommand
    public void recordFailure(String messageId, String error, Instant now) {
        ProcessMessageEntity message = messages.findByIdForUpdate(messageId).orElse(null);
        if (message == null || message.getStatus() != ProcessMessageEntity.Status.PENDING) return;
        message.setLastError(shorten(error));
        if (message.getExpiresAt().isAfter(now)) retryLater(message, now);
        else expire(message, now);
        messages.save(message);
    }

    public List<String> dueIds(Instant now, int limit) {
        return messages.findDueIds(now, Limit.of(limit));
    }

    /** The oldest pending message for a wait that was just registered. */
    public List<String> waitingIds(String projectId, String messageName, String correlationKey) {
        return messages.findWaitingIds(projectId, messageName, correlationKey, Limit.of(1));
    }

    private void retryLater(ProcessMessageEntity message, Instant now) {
        int attempts = message.getAttempts();
        Duration wait = attempts >= 4 ? LONGEST_RETRY : FIRST_RETRY.multipliedBy(1L << attempts);
        Instant next = now.plus(wait);
        message.setAttempts(attempts + 1);
        message.setNextAttemptAt(next.isBefore(message.getExpiresAt()) ? next : message.getExpiresAt());
    }

    private void expire(ProcessMessageEntity message, Instant now) {
        settle(message, ProcessMessageEntity.Status.EXPIRED, now);
        Map<String, Object> details = describe(message);
        if (message.getLastError() != null) details.put("lastError", message.getLastError());
        record("MESSAGE_EXPIRED", message, details);
        messages.save(message);
    }

    /** The payload is not kept once nobody can receive it any more. */
    private static void settle(ProcessMessageEntity message, ProcessMessageEntity.Status status, Instant now) {
        message.setStatus(status);
        message.setSettledAt(now);
        message.setVariablesJson(null);
    }

    private void record(String eventType, ProcessMessageEntity message, Map<String, Object> details) {
        String processKey = instances.findById(message.getSenderInstanceId())
                .map(ProcessInstanceEntity::getProcessDefinitionId).orElse(null);
        history.record(eventType, message.getSenderInstanceId(), processKey, message.getSenderActivityId(), details);
    }

    private static Map<String, Object> describe(ProcessMessageEntity message) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("messageId", message.getId());
        details.put("messageName", message.getMessageName());
        if (message.getCorrelationKey() != null) details.put("correlationKey", message.getCorrelationKey());
        return details;
    }

    static String shorten(String error) {
        if (error == null) return "unknown error";
        return error.length() <= 1024 ? error : error.substring(0, 1024);
    }

    private String write(Map<String, Object> variables) {
        try {
            return json.writeValueAsString(variables);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Serialize message variables failed", exception);
        }
    }

    private Map<String, Object> read(String variables) {
        try {
            return json.readValue(variables, new TypeReference<>() {});
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored message variables are invalid", exception);
        }
    }
}
