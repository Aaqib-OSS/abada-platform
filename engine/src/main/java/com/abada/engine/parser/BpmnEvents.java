package com.abada.engine.parser;

import com.abada.engine.bpmn.compatibility.BpmnCompatibilityDetector;
import com.abada.engine.core.model.EventMeta;
import com.abada.engine.core.model.MessageSendMeta;
import com.abada.engine.core.model.StartTriggerMeta;
import com.abada.engine.core.model.TimerSpec;
import com.abada.engine.expression.ExpressionCompileException;
import com.abada.engine.expression.WorkflowExpressions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.BpmnModelElementInstance;
import org.camunda.bpm.model.bpmn.instance.EndEvent;
import org.camunda.bpm.model.bpmn.instance.EventDefinition;
import org.camunda.bpm.model.bpmn.instance.FlowNode;
import org.camunda.bpm.model.bpmn.instance.IntermediateCatchEvent;
import org.camunda.bpm.model.bpmn.instance.Message;
import org.camunda.bpm.model.bpmn.instance.MessageEventDefinition;
import org.camunda.bpm.model.bpmn.instance.SendTask;
import org.camunda.bpm.model.bpmn.instance.SignalEventDefinition;
import org.camunda.bpm.model.bpmn.instance.StartEvent;
import org.camunda.bpm.model.bpmn.instance.ThrowEvent;
import org.camunda.bpm.model.bpmn.instance.TimerEventDefinition;
import org.camunda.bpm.model.xml.instance.ModelElementInstance;

/** Reads BPMN events and send tasks as the start triggers, waits and message sends of the runtime. */
final class BpmnEvents {
    private static final String CAMUNDA = BpmnCompatibilityDetector.CAMUNDA_NAMESPACE;
    private static final String ABADA = BpmnCompatibilityDetector.ABADA_NAMESPACE;
    private static final int MAX_MESSAGE_NAME = 255;
    /** ISO-8601 repetition: {@code R/PT1H}, {@code R3/PT1H} or {@code R3/2027-01-25T08:00:00Z/PT1H}. */
    private static final Pattern REPETITION = Pattern.compile("R(\\d*)/(?:([^/P][^/]*)/)?(P[^/]+)");
    private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** The event cannot run as drawn; the message says why. */
    static final class UnsupportedEventException extends RuntimeException {
        UnsupportedEventException(String message) {
            super(message);
        }
    }

    private BpmnEvents() {}

    /** Why this event or send task cannot run, or null when it can (or is neither). */
    static String problem(FlowNode node) {
        try {
            if (node instanceof StartEvent start) startTriggers(start);
            else if (node instanceof IntermediateCatchEvent event) wait(event);
            else messageSend(node);
            return null;
        } catch (UnsupportedEventException | TimerSpec.InvalidTimerException exception) {
            return exception.getMessage();
        } catch (ExpressionCompileException exception) {
            return "invalid expression: " + exception.getMessage();
        }
    }

    /** Message and timer definitions of a start event: any one of them starts an instance. */
    static List<StartTriggerMeta> startTriggers(StartEvent start) {
        List<StartTriggerMeta> triggers = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (EventDefinition definition : start.getEventDefinitions()) {
            StartTriggerMeta trigger;
            if (definition instanceof MessageEventDefinition message) {
                trigger = new StartTriggerMeta(messageName(message.getMessage()), null, Map.of());
            } else if (definition instanceof TimerEventDefinition timer) {
                trigger = new StartTriggerMeta(null, startTimer(timer), Map.of());
            } else {
                throw new UnsupportedEventException("only a message or a timer can start a process");
            }
            if (!seen.add(trigger.fingerprint())) throw new UnsupportedEventException("repeats the same trigger");
            triggers.add(trigger);
        }
        if (triggers.size() > StartTriggerMeta.MAX_TRIGGERS) {
            throw new UnsupportedEventException("has more than " + StartTriggerMeta.MAX_TRIGGERS + " triggers");
        }
        return List.copyOf(triggers);
    }

    static EventMeta wait(IntermediateCatchEvent event) {
        if (event.getEventDefinitions().size() != 1) {
            throw new UnsupportedEventException("exactly one message, signal or timer definition is required");
        }
        EventDefinition definition = event.getEventDefinitions().iterator().next();
        if (definition instanceof MessageEventDefinition message && message.getMessage() != null) {
            return new EventMeta(event.getId(), event.getName(), EventMeta.EventType.MESSAGE,
                    message.getMessage().getName());
        }
        if (definition instanceof SignalEventDefinition signal && signal.getSignal() != null) {
            return new EventMeta(event.getId(), event.getName(), EventMeta.EventType.SIGNAL,
                    signal.getSignal().getName());
        }
        if (definition instanceof TimerEventDefinition timer) {
            // A stored duration keeps loading as it was accepted; the runtime reports one it cannot read.
            if (timer.getTimeDuration() != null) {
                return new EventMeta(event.getId(), event.getName(), EventMeta.EventType.TIMER,
                        timer.getTimeDuration().getTextContent());
            }
            TimerSpec spec = timer(timer);
            if (spec.kind() == TimerSpec.Kind.EVERY) {
                throw new UnsupportedEventException("a repeating interval can only start a process; wait for a"
                        + " duration, a date or a cron expression");
            }
            return EventMeta.timer(event.getId(), event.getName(), spec);
        }
        throw new UnsupportedEventException("only a named message, a named signal or a timer can be waited for");
    }

    /** Message sends of a send task, a throwing event or an end event; null for any other node. */
    static MessageSendMeta messageSend(FlowNode node) {
        Message message;
        if (node instanceof SendTask task) {
            refuseDelegation(task);
            message = task.getMessage();
        } else if (node instanceof ThrowEvent event) {
            if (event instanceof EndEvent && event.getEventDefinitions().isEmpty()) return null;
            if (event.getEventDefinitions().size() != 1
                    || !(event.getEventDefinitions().iterator().next() instanceof MessageEventDefinition thrown)) {
                throw new UnsupportedEventException("only one message can be thrown");
            }
            refuseDelegation(thrown);
            message = thrown.getMessage();
        } else {
            return null;
        }
        String key = node.getAttributeValueNs(ABADA, "correlationKey");
        // Without the attribute the key is the variable that message waits use; "none" sends no key.
        key = key == null || key.isBlank() ? "${correlationKey}" : key.strip();
        if (key.equals("none")) key = null;
        if (key != null) WorkflowExpressions.compile(key);
        return new MessageSendMeta(node.getId(), node.getName(), messageName(message), key,
                messageVariables(node), MessageSendMeta.DEFAULT_EXPIRY);
    }

    static Map<String, MessageSendMeta> messageSends(BpmnModelInstance model, List<StartTriggerMeta> triggers) {
        Map<String, MessageSendMeta> sends = new LinkedHashMap<>();
        for (FlowNode node : model.getModelElementsByType(FlowNode.class)) {
            MessageSendMeta send = messageSend(node);
            if (send == null) continue;
            if (triggers.stream().anyMatch(trigger -> send.message().equals(trigger.message()))) {
                throw new UnsupportedEventException("'" + node.getId() + "' sends '" + send.message()
                        + "', the message that starts this same process: it would start itself without end");
            }
            sends.put(node.getId(), send);
        }
        return sends;
    }

    /** {@code abada:messageVariables="orderId,amount"}: the variables the receiver gets, under the same names. */
    private static Map<String, String> messageVariables(FlowNode node) {
        String declared = node.getAttributeValueNs(ABADA, "messageVariables");
        if (declared == null || declared.isBlank()) return Map.of();
        Map<String, String> variables = new LinkedHashMap<>();
        Arrays.stream(declared.split(",")).map(String::strip).filter(name -> !name.isEmpty()).forEach(name -> {
            if (!VARIABLE.matcher(name).matches()) {
                throw new UnsupportedEventException("abada:messageVariables: '" + name + "' is not a variable name");
            }
            variables.put(name, "${" + name + "}");
        });
        return variables;
    }

    private static TimerSpec startTimer(TimerEventDefinition definition) {
        TimerSpec spec = timer(definition);
        if (spec.kind() == TimerSpec.Kind.DURATION) {
            throw new UnsupportedEventException("a start timer needs timeDate or timeCycle, not timeDuration");
        }
        if (spec.kind() == TimerSpec.Kind.AT && !TimerSpec.isDate(spec.value())) {
            throw new UnsupportedEventException("the timeDate of a start timer must be a date such as"
                    + " 2027-01-25T09:00:00+01:00");
        }
        return spec;
    }

    private static TimerSpec timer(TimerEventDefinition definition) {
        String duration = text(definition.getTimeDuration());
        String date = text(definition.getTimeDate());
        String cycle = text(definition.getTimeCycle());
        if (java.util.stream.Stream.of(duration, date, cycle).filter(java.util.Objects::nonNull).count() != 1) {
            throw new UnsupportedEventException("a timer needs exactly one of timeDuration, timeDate and timeCycle");
        }
        String zone = definition.getAttributeValueNs(ABADA, "timezone");
        zone = zone == null || zone.isBlank() ? null : zone.strip();
        TimerSpec spec;
        if (duration != null) spec = TimerSpec.duration(duration);
        else if (date != null) spec = new TimerSpec(TimerSpec.Kind.AT, date, zone, null, null);
        else spec = cycle(cycle, zone);
        spec.check();
        return spec;
    }

    private static TimerSpec cycle(String value, String zone) {
        if (value.startsWith("R")) {
            Matcher repetition = REPETITION.matcher(value);
            if (!repetition.matches()) {
                throw new UnsupportedEventException("timeCycle '" + value + "' must be R/interval or"
                        + " R/start/interval, for example R/PT1H");
            }
            Integer times;
            try {
                times = repetition.group(1).isEmpty() ? null : Integer.valueOf(repetition.group(1));
            } catch (NumberFormatException exception) {
                throw new UnsupportedEventException("timeCycle '" + value + "' repeats too often");
            }
            return new TimerSpec(TimerSpec.Kind.EVERY, repetition.group(3), zone, repetition.group(2), times);
        }
        List<String> fields = new ArrayList<>(Arrays.asList(value.split("\\s+")));
        if (fields.size() == 7 && fields.get(6).equals("*")) fields.remove(6);
        if (fields.size() == 6) {
            // Six fields start with the seconds, and Quartz numbers the days of the week from Sunday = 1.
            if (!fields.getFirst().equals("0")) {
                throw new UnsupportedEventException("timeCycle '" + value + "' must have 0 seconds: schedules are"
                        + " checked by the minute");
            }
            if (fields.get(5).replaceAll("#\\d", "").matches(".*\\d.*")) {
                throw new UnsupportedEventException("timeCycle '" + value + "' numbers the days of the week, which"
                        + " engines count differently; write MON, TUE and so on");
            }
            fields.removeFirst();
        }
        return new TimerSpec(TimerSpec.Kind.CRON, String.join(" ", fields), zone, null, null);
    }

    /** Code or a worker topic behind a send step would replace the message, so it is never ignored. */
    private static void refuseDelegation(BpmnModelElementInstance element) {
        for (String directive : List.of("class", "topic")) {
            if (element.getAttributeValueNs(CAMUNDA, directive) != null) {
                throw new UnsupportedEventException("camunda:" + directive + " is not supported on a message; use a"
                        + " service task for work done outside the engine");
            }
        }
    }

    private static String messageName(Message message) {
        String name = message == null ? null : message.getName();
        if (name == null || name.isBlank()) throw new UnsupportedEventException("needs a message with a name");
        if (name.length() > MAX_MESSAGE_NAME) {
            throw new UnsupportedEventException("message name is longer than " + MAX_MESSAGE_NAME + " characters");
        }
        return name.strip();
    }

    private static String text(ModelElementInstance expression) {
        String value = expression == null ? "" : expression.getTextContent().strip();
        return value.isEmpty() ? null : value;
    }
}
