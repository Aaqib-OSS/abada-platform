package com.abada.engine.core;

import com.abada.engine.core.model.EventMeta;
import com.abada.engine.observability.EngineMetrics;
import com.abada.engine.observability.TraceLogContext;
import com.abada.engine.persistence.entity.EventSubscriptionEntity;
import com.abada.engine.persistence.entity.StartTriggerEntity;
import com.abada.engine.persistence.repository.EventSubscriptionRepository;
import com.abada.engine.persistence.repository.StartTriggerRepository;
import com.abada.engine.security.IdentityContext;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.annotation.SpanTag;
import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Instant;

@Component
public class EventManager {

    private static final Logger log = LoggerFactory.getLogger(EventManager.class);

    private AbadaEngine abadaEngine;
    private final EngineMetrics engineMetrics;
    private final Tracer tracer;
    private final EventSubscriptionRepository subscriptionRepository;
    private final StartTriggerRepository startTriggers;
    private final com.abada.engine.core.messaging.MessageDispatcher messageDispatcher;
    /** Longest chain of processes started by each other's messages. */
    private final int maxStartDepth;

    @Autowired
    public EventManager(EngineMetrics engineMetrics, Tracer tracer,
            EventSubscriptionRepository subscriptionRepository, StartTriggerRepository startTriggers,
            @Lazy com.abada.engine.core.messaging.MessageDispatcher messageDispatcher,
            @Value("${abada.messages.max-start-depth:20}") int maxStartDepth) {
        this.startTriggers = startTriggers;
        this.messageDispatcher = messageDispatcher;
        this.maxStartDepth = maxStartDepth;
        this.engineMetrics = engineMetrics;
        this.tracer = tracer;
        this.subscriptionRepository = subscriptionRepository;
    }

    public void setAbadaEngine(AbadaEngine abadaEngine) {
        this.abadaEngine = abadaEngine;
    }

    /**
     * Registers a process instance that is waiting for one or more events.
     */
    void registerWaitStates(ProcessInstance instance) {
        for (ProcessToken token : instance.getWaitingTokens()) {
            if (instance.getDefinition().isCatchEvent(token.activityId())) {
                EventMeta eventMeta = instance.getDefinition().getEvents().get(token.activityId());
                if (eventMeta == null) continue;

                switch (eventMeta.type()) {
                    case MESSAGE -> registerMessageSubscription(instance, eventMeta, token.id());
                    case SIGNAL -> registerSignalSubscription(instance, eventMeta, token.id());
                    case CONDITIONAL -> log.debug("Conditional events not yet implemented for instance {}", instance.getId());
                    case TIMER -> log.debug("Timer events are handled by the JobScheduler, not here for instance {}", instance.getId());
                }
            }
        }
    }

    private void registerMessageSubscription(ProcessInstance instance, EventMeta eventMeta, String tokenId) {
        // A wait without a key never reaches here: the token stops with a
        // MISSING_CORRELATION_KEY incident instead (ProcessInstance).
        Object key = instance.getVariable("correlationKey");
        if (key == null || key.toString().isBlank()) return;
        String correlationKey = key.toString();
        persistSubscription(instance, eventMeta, EventSubscriptionEntity.Type.MESSAGE, correlationKey, tokenId);
    }

    private void registerSignalSubscription(ProcessInstance instance, EventMeta eventMeta, String tokenId) {
        persistSubscription(instance, eventMeta, EventSubscriptionEntity.Type.SIGNAL, null, tokenId);
    }

    private void persistSubscription(ProcessInstance instance, EventMeta eventMeta,
            EventSubscriptionEntity.Type type, String correlationKey, String tokenId) {
        boolean waiting = subscriptionRepository.existsByProcessInstanceIdAndActivityIdAndTokenIdIsNullAndConsumedAtIsNull(
                instance.getId(), eventMeta.id())
                || tokenId != null && subscriptionRepository.existsByTokenIdAndConsumedAtIsNull(tokenId);
        if (waiting) return;
        EventSubscriptionEntity subscription = new EventSubscriptionEntity();
        subscription.setProcessInstanceId(instance.getId());
        subscription.setActivityId(eventMeta.id());
        subscription.setEventType(type);
        subscription.setEventName(eventMeta.definitionRef());
        subscription.setCorrelationKey(correlationKey);
        subscription.setTokenId(tokenId);
        subscriptionRepository.save(subscription);
        log.info("Registered instance {} waiting for {} '{}'", instance.getId(), type, eventMeta.definitionRef());
        if (type == EventSubscriptionEntity.Type.MESSAGE) {
            // The message may have been sent before the instance came to wait for it.
            messageDispatcher.wakeAfterCommit(instance.getProjectId(), eventMeta.definitionRef(), correlationKey);
        }
    }

    @WithSpan("abada.event.correlate.message")
    @AtomicRuntimeCommand
    public void correlateMessage(@SpanTag("event.name") String messageName, 
                                @SpanTag("correlation.key") String correlationKey, 
                                Map<String, Object> variables) {
        Span span = tracer.spanBuilder("abada.event.correlate.message").startSpan();
        
        try (var scope = TraceLogContext.open(span)) {
            span.setAttribute("event.name", messageName);
            span.setAttribute("event.type", "MESSAGE");
            span.setAttribute("correlation.key", correlationKey);
            
            // Record event consumption
            engineMetrics.recordEventConsumed("MESSAGE", messageName);
            
            var subscription = subscriptionRepository
                    .findFirstByEventTypeAndEventNameAndCorrelationKeyAndConsumedAtIsNull(
                            EventSubscriptionEntity.Type.MESSAGE, messageName, correlationKey);
            if (subscription.isPresent()) {
                    EventSubscriptionEntity waiting = subscription.get();
                    waiting.setConsumedAt(Instant.now());
                    subscriptionRepository.save(waiting);
                    span.setAttribute("process.instance.id", waiting.getProcessInstanceId());
                    span.setAttribute("event.id", waiting.getActivityId());
                    
                    log.info("Correlated message '{}' with key '{}' to instance {}. Resuming...", messageName, correlationKey, waiting.getProcessInstanceId());
                    abadaEngine.resumeFromEvent(waiting.getProcessInstanceId(), waiting.getActivityId(),
                            waiting.getTokenId(), variables);
                    
                    engineMetrics.recordEventCorrelated("MESSAGE", messageName);
            } else {
                span.setAttribute("correlation.result", "no_matching_subscription");
            }
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, e.getMessage());
            throw e;
        } finally {
            span.end();
        }
    }

    /**
     * Delivers a message an external caller sent to a project: see {@link #deliverMessage}. A message
     * nothing in the project takes is dropped; the caller sends it again if it must.
     */
    @AtomicRuntimeCommand
    public void correlateMessage(String projectId, String messageName, String correlationKey,
            Map<String, Object> variables) {
        deliverMessage(projectId, messageName, correlationKey, variables,
                IdentityContext.get().map(identity -> identity.username()).orElse("system"), 0, null);
    }

    /** The instances a message reached: the one it resumed, or those it started. Empty when none took it. */
    public record Delivery(boolean started, List<String> instanceIds) {}

    /**
     * Delivers a message within one project, in one transaction. The instance that has waited longest for
     * this name and key takes it. When none waits, it starts one instance of each process whose current
     * version declares it as a start trigger; that instance keeps the key as its {@code correlationKey}.
     *
     * @param startedBy who the started instances are recorded as started by
     * @param depth how many messages in a row already started one process after another
     * @param messageId the stored message a process sent, or null for an external one
     */
    @AtomicRuntimeCommand
    public Delivery deliverMessage(String projectId, String messageName, String correlationKey,
            Map<String, Object> variables, String startedBy, int depth, String messageId) {
        boolean keyed = correlationKey != null && !correlationKey.isBlank();
        List<EventSubscriptionEntity> subscriptions = keyed ? subscriptionRepository.findProjectMessages(projectId,
                EventSubscriptionEntity.Type.MESSAGE, messageName, correlationKey,
                org.springframework.data.domain.Limit.of(1)) : List.of();
        if (!subscriptions.isEmpty()) {
            EventSubscriptionEntity waiting = subscriptions.getFirst();
            waiting.setConsumedAt(Instant.now());
            subscriptionRepository.save(waiting);
            abadaEngine.resumeFromEvent(waiting.getProcessInstanceId(), waiting.getActivityId(),
                    waiting.getTokenId(), variables);
            engineMetrics.recordEventConsumed("MESSAGE", messageName);
            engineMetrics.recordEventCorrelated("MESSAGE", messageName);
            return new Delivery(false, List.of(waiting.getProcessInstanceId()));
        }
        List<StartTriggerEntity> starts = messageName == null ? List.of()
                : startTriggers.findStartedBy(projectId, messageName);
        if (starts.isEmpty()) return new Delivery(false, List.of());
        if (depth >= maxStartDepth) {
            throw new com.abada.engine.core.exception.ProcessEngineException("message '" + messageName
                    + "' started nothing: " + depth + " processes already started each other in a row");
        }
        Map<String, Object> initial = new LinkedHashMap<>();
        if (keyed) initial.put("correlationKey", correlationKey);
        if (variables != null) initial.putAll(variables);
        Map<String, Object> origin = new LinkedHashMap<>(Map.of("trigger", "message", "messageName", messageName));
        if (keyed) origin.put("correlationKey", correlationKey);
        if (messageId != null) origin.put("messageId", messageId);
        List<String> started = new ArrayList<>();
        for (StartTriggerEntity trigger : starts) {
            started.add(abadaEngine.startByTrigger(projectId, trigger.getProcessKey(), startedBy, initial,
                    new AbadaEngine.StartOrigin(origin, depth + 1)).getId());
        }
        engineMetrics.recordEventConsumed("MESSAGE", messageName);
        engineMetrics.recordEventCorrelated("MESSAGE", messageName);
        return new Delivery(true, started);
    }

    @WithSpan("abada.event.broadcast.signal")
    @AtomicRuntimeCommand
    public void broadcastSignal(@SpanTag("event.name") String signalName, Map<String, Object> variables) {
        Span span = tracer.spanBuilder("abada.event.broadcast.signal").startSpan();
        
        try (var scope = TraceLogContext.open(span)) {
            span.setAttribute("event.name", signalName);
            span.setAttribute("event.type", "SIGNAL");
            
            // Record event consumption
            engineMetrics.recordEventConsumed("SIGNAL", signalName);
            
            List<EventSubscriptionEntity> subs = subscriptionRepository
                    .findByEventTypeAndEventNameAndConsumedAtIsNullOrderByIdAsc(
                            EventSubscriptionEntity.Type.SIGNAL, signalName);
            if (subs != null && !subs.isEmpty()) {
                span.setAttribute("instances.count", subs.size());
                log.info("Broadcasting signal '{}' to {} waiting instances.", signalName, subs.size());
                for (EventSubscriptionEntity waiting : subs) {
                    waiting.setConsumedAt(Instant.now());
                    subscriptionRepository.save(waiting);
                    abadaEngine.resumeFromEvent(waiting.getProcessInstanceId(), waiting.getActivityId(),
                            waiting.getTokenId(), variables);
                    engineMetrics.recordEventCorrelated("SIGNAL", signalName);
                }
            } else {
                span.setAttribute("instances.count", 0);
                log.warn("Received signal '{}' but no instances were waiting.", signalName);
            }
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, e.getMessage());
            throw e;
        } finally {
            span.end();
        }
    }

    @AtomicRuntimeCommand
    public void broadcastSignal(String projectId, String signalName, Map<String, Object> variables) {
        List<EventSubscriptionEntity> subscriptions = subscriptionRepository.findProjectSignals(projectId,
                EventSubscriptionEntity.Type.SIGNAL, signalName);
        engineMetrics.recordEventConsumed("SIGNAL", signalName);
        for (EventSubscriptionEntity waiting : subscriptions) {
            waiting.setConsumedAt(Instant.now());
            subscriptionRepository.save(waiting);
            abadaEngine.resumeFromEvent(waiting.getProcessInstanceId(), waiting.getActivityId(),
                            waiting.getTokenId(), variables);
            engineMetrics.recordEventCorrelated("SIGNAL", signalName);
        }
    }

    /**
     * Publishes a message event to the engine.
     * This method should be called when an external system sends a message event.
     */
    @WithSpan("abada.event.publish.message")
    public void publishMessage(@SpanTag("event.name") String messageName, 
                              @SpanTag("correlation.key") String correlationKey, 
                              Map<String, Object> variables) {
        Span span = tracer.spanBuilder("abada.event.publish.message").startSpan();
        Timer.Sample processingSample = engineMetrics.startEventProcessingTimer();
        
        try (var scope = TraceLogContext.open(span)) {
            span.setAttribute("event.name", messageName);
            span.setAttribute("event.type", "MESSAGE");
            span.setAttribute("correlation.key", correlationKey);
            
            // Record event publication
            engineMetrics.recordEventPublished("MESSAGE", messageName);
            
            // Increment queue size
            engineMetrics.incrementEventQueueSize();
            
            log.info("Publishing message '{}' with correlation key '{}'", messageName, correlationKey);
            
            // Process the message correlation
            correlateMessage(messageName, correlationKey, variables);
            
            // Record processing latency
            engineMetrics.recordEventProcessingLatency(processingSample, "MESSAGE", messageName);
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, e.getMessage());
            throw e;
        } finally {
            // Decrement queue size
            engineMetrics.decrementEventQueueSize();
            span.end();
        }
    }

    /**
     * Publishes a signal event to the engine.
     * This method should be called when an external system sends a signal event.
     */
    @WithSpan("abada.event.publish.signal")
    public void publishSignal(@SpanTag("event.name") String signalName, 
                             Map<String, Object> variables) {
        Span span = tracer.spanBuilder("abada.event.publish.signal").startSpan();
        Timer.Sample processingSample = engineMetrics.startEventProcessingTimer();
        
        try (var scope = TraceLogContext.open(span)) {
            span.setAttribute("event.name", signalName);
            span.setAttribute("event.type", "SIGNAL");
            
            // Record event publication
            engineMetrics.recordEventPublished("SIGNAL", signalName);
            
            // Increment queue size
            engineMetrics.incrementEventQueueSize();
            
            log.info("Publishing signal '{}'", signalName);
            
            // Process the signal broadcast
            broadcastSignal(signalName, variables);
            
            // Record processing latency
            engineMetrics.recordEventProcessingLatency(processingSample, "SIGNAL", signalName);
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, e.getMessage());
            throw e;
        } finally {
            // Decrement queue size
            engineMetrics.decrementEventQueueSize();
            span.end();
        }
    }
}
