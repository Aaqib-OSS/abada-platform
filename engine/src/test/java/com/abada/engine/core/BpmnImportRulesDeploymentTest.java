package com.abada.engine.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.parser.BpmnParser;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** A deployment refuses what the engine would ignore; a definition stored by an earlier release still loads. */
@SpringBootTest(classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class BpmnImportRulesDeploymentTest {

    @Autowired AbadaEngine engine;
    @Autowired DatabaseTestHelper database;

    @BeforeEach
    void clean() {
        database.cleanup();
    }

    private static final String IMPLICIT_SPLIT = xml("""
            <bpmn:userTask id="review"/>
            <bpmn:userTask id="notify"/>
            <bpmn:sequenceFlow id="f1" sourceRef="start" targetRef="review"/>
            <bpmn:sequenceFlow id="f2" sourceRef="review" targetRef="end"/>
            <bpmn:sequenceFlow id="f3" sourceRef="review" targetRef="notify"/>
            """);

    @Test
    void anImplicitSplitIsRefusedAtDeployment() {
        assertThatThrownBy(() -> deploy(IMPLICIT_SPLIT))
                .isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("ABADA-BPMN-ELEMENT-001").hasMessageContaining("'review'");
        assertThat(engine.getDeployedProcesses()).isEmpty();
    }

    @Test
    void aStoredDefinitionWithAnImplicitSplitStillLoads() {
        assertThat(new BpmnParser().parse(stream(IMPLICIT_SPLIT)).getId()).isEqualTo("p");
    }

    @Test
    void elementsOnlyTheParserRefusesAreReportedTogetherWithTheRest() {
        assertThatThrownBy(() -> deploy(xml("""
                <bpmn:receiveTask id="wait" isForCompensation="true"/>
                <bpmn:sequenceFlow id="f1" sourceRef="start" targetRef="wait"/>
                """)))
                .isInstanceOfSatisfying(BpmnValidationException.class, error -> assertThat(error.getIssues())
                        .extracting(BpmnValidationIssue::message)
                        .anyMatch(message -> message.contains("compensation"))
                        .anyMatch(message -> message.contains("receiveTask(wait)")));
    }

    @Test
    void anAdHocSubProcessIsAValidationErrorNotACrash() {
        assertThatThrownBy(() -> deploy(xml("<bpmn:adHocSubProcess id=\"tools\"/>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"start\" targetRef=\"tools\"/>")))
                .isInstanceOf(BpmnValidationException.class).hasMessageContaining("adHocSubProcess");
    }

    @Test
    void aFileThatBreaksTheBpmnSchemaIsAValidationErrorNotACrash() {
        assertThatThrownBy(() -> deploy(xml("<bpmn:userTask id=\"review\"/><bpmn:sequenceFlow id=\"f1\"/>")))
                .isInstanceOf(BpmnValidationException.class).hasMessageContaining("BPMN 2.0 schema")
                .hasMessageContaining("sourceRef");
    }

    private void deploy(String xml) {
        engine.deploy(stream(xml));
    }

    private static ByteArrayInputStream stream(String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }

    private static String xml(String content) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" id="d" targetNamespace="t">
                  <bpmn:process id="p" name="P" isExecutable="true">
                    <bpmn:startEvent id="start"/><bpmn:endEvent id="end"/>%s
                  </bpmn:process>
                </bpmn:definitions>
                """.formatted(content);
    }
}
