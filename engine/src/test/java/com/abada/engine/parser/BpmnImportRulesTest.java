package com.abada.engine.parser;

import static org.assertj.core.api.Assertions.assertThat;

import com.abada.engine.bpmn.compatibility.BpmnErrorCodes;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a BPMN file declares is either executed or refused at deployment, never dropped. */
class BpmnImportRulesTest {
    private static final String TO_TASK = "<sequenceFlow id=\"in\" sourceRef=\"start\" targetRef=\"task\"/>";
    private static final String TO_END = "<sequenceFlow id=\"out\" sourceRef=\"task\" targetRef=\"end\"/>";

    @Test
    void acceptsAPlainProcess() {
        assertThat(check(task("userTask", "", ""), TO_TASK + TO_END)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"userTask", "serviceTask", "scriptTask", "businessRuleTask"})
    void refusesAnActivityWithSeveralOutgoingFlows(String type) {
        assertRefused(check(task(type, "", ""), TO_TASK + TO_END
                + "<sequenceFlow id=\"out2\" sourceRef=\"task\" targetRef=\"start\"/>"), "task", "2 outgoing sequence flows");
    }

    @Test
    void refusesAStartEventWithSeveralOutgoingFlows() {
        assertRefused(check(task("userTask", "", ""), TO_TASK + TO_END
                + "<sequenceFlow id=\"in2\" sourceRef=\"start\" targetRef=\"end\"/>"), "start", "2 outgoing sequence flows");
    }

    @Test
    void refusesAConditionOnAFlowThatLeavesATask() {
        assertRefused(check(task("userTask", "", ""), TO_TASK
                + "<sequenceFlow id=\"out\" sourceRef=\"task\" targetRef=\"end\">"
                + "<conditionExpression>${ok}</conditionExpression></sequenceFlow>"), "out", "condition");
    }

    @Test
    void acceptsSeveralConditionalFlowsLeavingAGateway() {
        assertThat(check("<exclusiveGateway id=\"task\" default=\"out\"/>", TO_TASK + TO_END
                + "<sequenceFlow id=\"other\" sourceRef=\"task\" targetRef=\"end\">"
                + "<conditionExpression>${ok}</conditionExpression></sequenceFlow>")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"parallelGateway", "eventBasedGateway"})
    void refusesAConditionAfterAGatewayThatDoesNotReadIt(String type) {
        assertRefused(check("<" + type + " id=\"task\"/>", TO_TASK + TO_END
                + "<sequenceFlow id=\"other\" sourceRef=\"task\" targetRef=\"end\">"
                + "<conditionExpression>${ok}</conditionExpression></sequenceFlow>"), "other", "condition");
    }

    @Test
    void refusesAStandardLoop() {
        assertRefused(check(task("userTask", "", "<standardLoopCharacteristics/>"), TO_TASK + TO_END), "task", "loop");
    }

    @Test
    void refusesACompensationActivity() {
        assertRefused(check(task("userTask", "isForCompensation=\"true\"", ""), TO_TASK + TO_END), "task", "compensation");
        assertThat(check(task("userTask", "isForCompensation=\"false\"", ""), TO_TASK + TO_END)).isEmpty();
    }

    @Test
    void refusesEventDefinitionsItWouldNotRead() {
        assertRefused(check(task("intermediateCatchEvent", "", "<eventDefinitionRef>shared</eventDefinitionRef>"),
                TO_TASK + TO_END), "task", "declared elsewhere");
        assertRefused(check(task("intermediateCatchEvent", "parallelMultiple=\"true\"", ""), TO_TASK + TO_END),
                "task", "all of its definitions");
    }

    @Test
    void refusesSeveralStartEvents() {
        assertRefused(check("<startEvent id=\"second\"/>" + task("userTask", "", ""), TO_TASK + TO_END),
                "second", "start event");
    }

    @Test
    void refusesAProcessWithoutAStartEvent() {
        String xml = xml(task("userTask", "", ""), TO_END).replace("<startEvent id=\"start\"/>", "");
        assertRefused(BpmnImportRules.check(xml), "p", "no start event");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<process id=\"box\"/>"})
    void refusesAFileWithoutStepsToRun(String content) {
        assertThat(BpmnImportRules.check("<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\">" + content
                + "</definitions>")).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("no process with steps"));
    }

    @Test
    void refusesAnElementTheEngineDoesNotKnow() {
        assertRefused(check("<adHocSubProcess id=\"task\"/>", TO_TASK + TO_END), "task", "adHocSubProcess");
    }

    @Test
    void acceptsDescriptiveElements() {
        assertThat(check(task("userTask", "", "") + "<documentation>d</documentation>"
                + "<laneSet id=\"l\"><lane id=\"l1\"><flowNodeRef>task</flowNodeRef></lane></laneSet>"
                + "<dataObject id=\"d\"/><dataObjectReference id=\"dr\" dataObjectRef=\"d\"/>"
                + "<dataStoreReference id=\"ds\"/><textAnnotation id=\"t\"/><group id=\"g\"/>"
                + "<association id=\"a\" sourceRef=\"task\" targetRef=\"t\"/>", TO_TASK + TO_END)).isEmpty();
    }

    @Test
    void refusesASecondProcessWithSteps() {
        String xml = xml(task("userTask", "", ""), TO_TASK + TO_END).replace("</definitions>",
                "<process id=\"other\"><startEvent id=\"os\"/></process></definitions>");
        assertRefused(BpmnImportRules.check(xml), "other", "one process per file");
    }

    @Test
    void acceptsAnEmptySecondPoolButNotAnEmptyFirstOne() {
        String xml = xml(task("userTask", "", ""), TO_TASK + TO_END);
        assertThat(BpmnImportRules.check(xml.replace("</definitions>", "<process id=\"box\"/></definitions>"))).isEmpty();
        assertRefused(BpmnImportRules.check(xml.replace("<process id=\"p\"", "<process id=\"box\"/><process id=\"p\"")),
                "box", "no steps");
    }

    @ParameterizedTest
    @ValueSource(strings = {"inputOutput", "executionListener", "taskListener", "connector", "field", "formData",
            "in", "out", "errorEventDefinition"})
    void refusesCamundaExtensionsThatChangeExecution(String name) {
        assertRefused(check(task("serviceTask", "camunda:topic=\"t\"",
                "<extensionElements><camunda:" + name + "/></extensionElements>"), TO_TASK + TO_END),
                "task", "camunda:" + name);
    }

    @Test
    void warnsAboutOtherCamundaExtensions() {
        List<BpmnValidationIssue> issues = check(task("serviceTask", "camunda:topic=\"t\"",
                "<extensionElements><camunda:properties><camunda:property name=\"a\"/></camunda:properties>"
                        + "</extensionElements>"), TO_TASK + TO_END);
        assertThat(issues).singleElement().satisfies(issue -> {
            assertThat(issue.severity()).isEqualTo(ValidationSeverity.WARNING);
            assertThat(issue.message()).contains("camunda:properties");
        });
    }

    @ParameterizedTest
    @CsvSource({"http://flowable.org/bpmn,Flowable", "http://activiti.org/bpmn,Activiti",
            "http://camunda.org/schema/zeebe/1.0,Camunda 8"})
    void refusesDirectivesOfOtherEngines(String namespace, String engine) {
        assertRefused(check(task("userTask", "xmlns:v=\"" + namespace + "\" v:assignee=\"alice\"", ""),
                TO_TASK + TO_END), "task", engine);
        assertRefused(check(task("userTask", "", "<extensionElements><v:taskDefinition xmlns:v=\"" + namespace
                + "\" type=\"x\"/></extensionElements>"), TO_TASK + TO_END), "task", engine);
    }

    @Test
    void reportsEveryProblemAtOnce() {
        assertThat(check(task("userTask", "isForCompensation=\"true\"", "<standardLoopCharacteristics/>"),
                TO_TASK + TO_END)).hasSize(2);
    }

    private static void assertRefused(List<BpmnValidationIssue> issues, String elementId, String message) {
        assertThat(issues).singleElement().satisfies(issue -> {
            assertThat(issue.severity()).isEqualTo(ValidationSeverity.ERROR);
            assertThat(issue.code()).isIn(BpmnErrorCodes.UNSUPPORTED_ELEMENT, BpmnErrorCodes.UNSUPPORTED_EXTENSION);
            assertThat(issue.elementId()).isEqualTo(elementId);
            assertThat(issue.message()).contains(message).contains(elementId);
        });
    }

    private static List<BpmnValidationIssue> check(String nodes, String flows) {
        return BpmnImportRules.check(xml(nodes, flows));
    }

    private static String task(String type, String attributes, String children) {
        return "<" + type + " id=\"task\" " + attributes + ">" + children + "</" + type + ">";
    }

    private static String xml(String nodes, String flows) {
        return """
                <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    xmlns:camunda="http://camunda.org/schema/1.0/bpmn" targetNamespace="t">
                  <process id="p" isExecutable="true"><startEvent id="start"/>%s<endEvent id="end"/>%s</process>
                </definitions>
                """.formatted(nodes, flows);
    }
}
