package com.abada.engine.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.core.model.ParsedProcessDefinition;
import com.abada.engine.core.model.TimerSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Start triggers, message-send steps and dated or cron timers. */
class AplMessagesAndTriggersParserTest {
    private final AplParser parser = new AplParser();

    @Test
    void readsTriggersWithTheirSchedule() throws Exception {
        ParsedProcessDefinition definition = fixture("invoice-reminder");
        assertThat(definition.getStartTriggers()).hasSize(2);
        assertThat(definition.getStartTriggers().get(0).timer()).isEqualTo(new TimerSpec(TimerSpec.Kind.CRON,
                "0 8 * * MON-FRI", "Europe/Paris", null, null));
        assertThat(definition.getStartTriggers().get(1).timer()).isEqualTo(new TimerSpec(TimerSpec.Kind.EVERY,
                "PT2H", null, "2027-01-04T06:00:00Z", 3));
        assertThat(definition.getStartTriggers().get(1).variables())
                .isEqualTo(Map.of("origin", "interval", "due_date", "2020-01-01"));
        assertThat(definition.getEvents().get("untilDue").timer().kind()).isEqualTo(TimerSpec.Kind.AT);
        assertThat(definition.getEvents().get("firstOf_e1").timer().kind()).isEqualTo(TimerSpec.Kind.CRON);
    }

    @Test
    void readsAMessageSend() throws Exception {
        var send = fixture("order-shop").getMessageSend("sendOrder");
        assertThat(send.message()).isEqualTo("order.placed");
        assertThat(send.correlationKey()).isEqualTo("${order_id}");
        assertThat(send.variables()).containsOnlyKeys("reference", "quantity");
        assertThat(send.expiresAfter()).isEqualTo(Duration.ofHours(2));
        assertThat(fixture("order-warehouse").getStartTriggers()).singleElement()
                .satisfies(trigger -> assertThat(trigger.message()).isEqualTo("order.placed"));
        assertThat(fixture("order-warehouse").getMessageSend("confirm").expiresAfter()).isEqualTo(Duration.ofDays(1));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{}|exactly one of message",
            "{message: a, cron: 0 8 * * *}|exactly one of message",
            "{message: a, times: 3}|takes no 'times'",
            "{message: '  '}|has an empty 'message'",
            "{at: '${due}'}|must be a date",
            "{at: '2027-02-31'}|is not a date",
            "{at: '2027-02-01', times: 2}|fires once",
            "{cron: 0 0 8 * * *}|five fields",
            "{cron: 0 8 * * *, timezone: Nowhere}|not known",
            "{cron: 0 8 * * *, from: '2027-01-01'}|only 'every' uses",
            "{every: PT10S}|between PT1M",
            "{every: PT1H, times: 0}|times must be between",
            "{every: PT1H, times: 1.5}|whole number",
            "{every: PT1H, variables: {a: [1]}}|must be a text",
            "{every: PT1H, variables: {'a b': 1}}|not a variable name"})
    void refusesATriggerThatCannotStart(String trigger, String message) {
        refused(process("triggers: [" + trigger + "]", ""), "start", message);
    }

    @Test
    void refusesRepeatedTriggersAndTooMany() {
        refused(process("triggers: [{message: a}, {message: a}]", ""), "start", "repeats an earlier trigger");
        refused(process("triggers: [" + "{message: a}, ".repeat(20) + "{message: b}]", ""), "start", "more than 20");
        refused(process("triggers: []", ""), "start", "non-empty list");
    }

    @Test
    void refusesTriggersOnAProcessThatStartsOnAnEntity() throws Exception {
        String source = Files.readString(Path.of("src/test/resources/apl/kyc-review-start.apl.yaml"));
        String triggered = source.replaceFirst("type: webhook", "type: webhook\n      triggers: [{message: a}]");
        assertThat(triggered).isNotEqualTo(source);
        assertThat(errors(triggered)).anySatisfy(issue -> assertThat(issue.message()).contains("starts on an entity"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "type: timer|requires a non-empty 'duration'",
            "type: timer, duration: PT1H, at: '2027-01-01'|declares duration and at",
            "type: timer, duration: PT1H, timezone: Europe/Paris|declares a timezone",
            "type: timer, cron: '* * *'|five fields",
            "type: timer, at: '${1 +}'|neither a date",
            "type: message-send|non-empty 'message'",
            "type: message-send, message: a, correlation_key: '${1 +}'|not a valid expression",
            "type: message-send, message: a, variables: {'x y': 1}|not a variable name",
            "type: message-send, message: a, expires_after: PT1S|between PT1M and P365D",
            "type: message-send, message: a, expires_after: later|ISO-8601"})
    void refusesAStepThatCannotRun(String node, String message) {
        refused(process("", "{id: step, " + node + ", next: done}"), "step", message);
    }

    @Test
    void refusesAProcessThatStartsItselfWithoutEnd() {
        refused(process("triggers: [{message: again}]",
                "{id: step, type: message-send, message: again, next: done}"), "step", "the message that starts this");
    }

    @Test
    void warnsAboutAVariableNoStepSets() {
        String source = process("",
                "{id: step, type: message-send, message: a, correlation_key: '${order_idd}', next: done}")
                .replace("{name: Sample}", "{name: Sample, variables: [{name: order_id, type: string}]}");
        assertThat(parser.parseDetailed(source.getBytes(StandardCharsets.UTF_8)).report().issues()).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("order_idd", "correlation_key"));
    }

    private void refused(String source, String node, String message) {
        assertThat(errors(source)).anySatisfy(issue -> {
            assertThat(issue.elementId()).isEqualTo(node);
            assertThat(issue.message()).contains(message);
        });
    }

    private List<BpmnValidationIssue> errors(String source) {
        List<BpmnValidationIssue> issues = new java.util.ArrayList<>();
        assertThatThrownBy(() -> parser.parse(source.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(BpmnValidationException.class, refused -> issues.addAll(refused.getIssues()));
        return issues;
    }

    private static String process(String start, String step) {
        return "version: abada.io/v1\nmetadata: {name: Sample}\nflow:\n  entry: start\n  nodes:\n"
                + "    - id: start\n      type: webhook\n" + (start.isEmpty() ? "" : "      " + start + "\n")
                + "      next: " + (step.isEmpty() ? "done" : "step") + "\n"
                + (step.isEmpty() ? "" : "    - " + step + "\n") + "    - {id: done, type: end}\n";
    }

    private ParsedProcessDefinition fixture(String name) throws Exception {
        return parser.parse(Files.readAllBytes(Path.of("src/test/resources/apl/" + name + ".apl.yaml")));
    }
}
