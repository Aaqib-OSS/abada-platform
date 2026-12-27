package com.abada.engine.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.core.model.MessageSendMeta;
import com.abada.engine.core.model.ParsedProcessDefinition;
import com.abada.engine.core.model.StartTriggerMeta;
import com.abada.engine.core.model.TimerSpec;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** BPMN message and timer starts, dated waits and message sends compile to the same model as APL. */
class BpmnEventsTest {

    @Test
    void readsScheduledStartsAndDatedWaits() throws Exception {
        ParsedProcessDefinition definition = fixture("scheduled-start");
        assertThat(definition.getStartTriggers()).extracting(StartTriggerMeta::timer).containsExactly(
                new TimerSpec(TimerSpec.Kind.CRON, "0 8 ? * MON-FRI", "Europe/Paris", null, null),
                new TimerSpec(TimerSpec.Kind.EVERY, "PT2H", null, "2027-01-04T06:00:00Z", 3),
                new TimerSpec(TimerSpec.Kind.AT, "2099-01-25T09:00:00Z", null, null, null));
        assertThat(definition.getEvents().get("untilDue").timer())
                .isEqualTo(new TimerSpec(TimerSpec.Kind.AT, "${due_date}", "Europe/Paris", null, null));
    }

    @Test
    void readsMessageStartsAndSends() throws Exception {
        assertThat(fixture("order-shop-messages").getMessageSends().get("sendOrder")).isEqualTo(new MessageSendMeta(
                "sendOrder", "Send the order", "order.placed", "${correlationKey}", Map.of("quantity", "${quantity}"),
                MessageSendMeta.DEFAULT_EXPIRY));
        ParsedProcessDefinition warehouse = fixture("order-warehouse-messages");
        assertThat(warehouse.getStartTriggers()).extracting(StartTriggerMeta::message).containsExactly("order.placed");
        assertThat(warehouse.getMessageSends().get("tellPacked").correlationKey()).isNull();
        assertThat(warehouse.getMessageSends().get("tellShipped").message()).isEqualTo("order.shipped");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "R/PT1H; EVERY; PT1H", "R5/PT1H; EVERY; PT1H", "0 9 * * 1-5; CRON; 0 9 * * 1-5",
            "0 0 9 ? * MON *; CRON; 0 9 ? * MON", "0 30 6 1 * ?; CRON; 30 6 1 * ?"})
    void readsCycles(String cycle, TimerSpec.Kind kind, String value) {
        assertThat(start("<timerEventDefinition><timeCycle>" + cycle + "</timeCycle></timerEventDefinition>")
                .getStartTriggers()).extracting(StartTriggerMeta::timer).singleElement()
                .satisfies(timer -> assertThat(List.of(timer.kind(), timer.value())).isEqualTo(List.of(kind, value)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "<timeDuration>PT1H</timeDuration>; timeDate or timeCycle",
            "<timeDate>${when}</timeDate>; must be a date",
            "<timeDate>tomorrow</timeDate>; must be a date",
            "<timeCycle>R/PT10S</timeCycle>; between PT1M",
            "<timeCycle>R/PT1H/2027-01-01T00:00:00Z</timeCycle>; must be R/interval",
            "<timeCycle>30 0 9 * * ?</timeCycle>; must have 0 seconds",
            "<timeCycle>0 0 9 ? * 2-6</timeCycle>; count differently",
            "<timeCycle>0 0 9 ? * MON 2027</timeCycle>; five fields",
            "<timeCycle>${cycle}</timeCycle>; five fields"})
    void refusesAScheduleItWouldRunDifferently(String timer, String reason) {
        assertThatThrownBy(() -> start("<timerEventDefinition>" + timer + "</timerEventDefinition>"))
                .hasMessageContaining("startEvent(start): ").hasMessageContaining(reason);
    }

    @Test
    void refusesOtherStartsAndRepeatedTriggers() {
        assertThatThrownBy(() -> start("<signalEventDefinition/>")).hasMessageContaining("only a message or a timer");
        assertThatThrownBy(() -> start("<messageEventDefinition/>")).hasMessageContaining("a message with a name");
        String message = "<messageEventDefinition messageRef=\"m\"/>";
        assertThatThrownBy(() -> start(message + message)).hasMessageContaining("repeats");
    }

    @Test
    void refusesToWaitForARepeatingInterval() {
        assertThatThrownBy(() -> step("<intermediateCatchEvent id=\"step\"><timerEventDefinition><timeCycle>R/PT1H"
                + "</timeCycle></timerEventDefinition></intermediateCatchEvent>"))
                .hasMessageContaining("intermediateCatchEvent(step): ").hasMessageContaining("only start a process");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "<sendTask id=\"step\"/>; a message with a name",
            "<sendTask id=\"step\" messageRef=\"m\" camunda:topic=\"mail\"/>; camunda:topic",
            "<sendTask id=\"step\" messageRef=\"m\" camunda:class=\"com.acme.Mail\"/>; camunda:class",
            "<sendTask id=\"step\" messageRef=\"m\" abada:correlationKey=\"${a +}\"/>; invalid expression",
            "<sendTask id=\"step\" messageRef=\"m\" abada:messageVariables=\"a b\"/>; not a variable name",
            "<intermediateThrowEvent id=\"step\"/>; only one message",
            "<intermediateThrowEvent id=\"step\"><signalEventDefinition/></intermediateThrowEvent>; only one message"})
    void refusesASendItCannotDeliver(String step, String reason) {
        assertThatThrownBy(() -> step(step)).hasMessageContaining("(step): ").hasMessageContaining(reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"terminateEventDefinition", "errorEventDefinition", "signalEventDefinition"})
    void refusesAnEndEventThatDoesMoreThanSendAMessage(String definition) {
        String xml = xml("", "<endEvent id=\"step\"><" + definition + "/></endEvent>");
        assertThatThrownBy(() -> parse(xml)).hasMessageContaining("endEvent(step)");
    }

    @Test
    void refusesAProcessThatWouldStartItself() {
        assertThatThrownBy(() -> parse(xml("<messageEventDefinition messageRef=\"m\"/>",
                "<sendTask id=\"step\" messageRef=\"m\"/>"))).hasMessageContaining("start itself without end");
    }

    private static ParsedProcessDefinition start(String definitions) {
        return parse(xml(definitions, "<userTask id=\"step\"/>"));
    }

    private static ParsedProcessDefinition step(String step) {
        return parse(xml("", step));
    }

    private static ParsedProcessDefinition fixture(String name) throws Exception {
        return parse(Files.readString(Path.of("src/test/resources/bpmn/" + name + ".bpmn")));
    }

    private static ParsedProcessDefinition parse(String xml) {
        return new BpmnParser().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String xml(String startDefinitions, String step) {
        return """
                <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" targetNamespace="t"
                    xmlns:camunda="http://camunda.org/schema/1.0/bpmn" xmlns:abada="https://abada.io/schema/bpmn">
                  <message id="m" name="ping"/>
                  <process id="p" isExecutable="true"><startEvent id="start">%s</startEvent>%s
                    <sequenceFlow id="f" sourceRef="start" targetRef="step"/>
                  </process>
                </definitions>
                """.formatted(startDefinitions, step);
    }
}
