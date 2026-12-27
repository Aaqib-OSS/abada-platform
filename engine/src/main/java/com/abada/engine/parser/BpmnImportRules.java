package com.abada.engine.parser;

import static com.abada.engine.bpmn.compatibility.BpmnErrorCodes.UNSUPPORTED_ELEMENT;
import static com.abada.engine.bpmn.compatibility.BpmnErrorCodes.UNSUPPORTED_EXTENSION;

import com.abada.engine.bpmn.compatibility.BpmnCompatibilityDetector;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.parser.assignment.AssignmentXml;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Reports what a BPMN file declares and the runtime would otherwise ignore, so
 * that a process never runs differently from its diagram. Elements the parser
 * itself refuses are left to {@link SupportedBpmnValidator}.
 *
 * <p>Applied at deployment only: definitions stored by an earlier release must
 * keep loading.
 */
public final class BpmnImportRules {
    private static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";

    private static final Set<String> GATEWAYS = Set.of("exclusiveGateway", "inclusiveGateway", "parallelGateway",
            "eventBasedGateway", "complexGateway");
    /** Steps the parser reads, either to execute them or to refuse them by name. */
    private static final Set<String> STEPS = Set.of("startEvent", "endEvent", "intermediateCatchEvent",
            "intermediateThrowEvent", "boundaryEvent", "task", "userTask", "serviceTask", "scriptTask",
            "businessRuleTask", "sendTask", "receiveTask", "manualTask", "callActivity", "subProcess", "transaction");
    /** Process content that documents the diagram and never changes how it runs. */
    private static final Set<String> DESCRIPTIVE = Set.of("sequenceFlow", "documentation", "extensionElements",
            "laneSet", "textAnnotation", "association", "group", "dataObject", "dataObjectReference",
            "dataStoreReference", "ioSpecification", "property", "auditing", "monitoring", "supports");

    /** Camunda 7 extension elements that change what a step does. */
    private static final Set<String> CAMUNDA_EXECUTION = Set.of("inputOutput", "executionListener", "taskListener",
            "connector", "field", "formData", "in", "out", "errorEventDefinition");
    /** Engines whose directives Abada does not read. */
    private static final Map<String, String> OTHER_ENGINES = Map.of(
            "http://flowable.org/bpmn", "Flowable",
            "http://activiti.org/bpmn", "Activiti",
            "http://camunda.org/schema/zeebe/1.0", "Camunda 8");

    private BpmnImportRules() {}

    public static List<BpmnValidationIssue> check(String xml) {
        List<Element> elements = AssignmentXml.parse(xml).elements();
        List<BpmnValidationIssue> issues = new ArrayList<>();
        checkProcesses(elements, issues);
        checkFlows(elements, issues);
        for (Element element : elements) {
            if (is(element, "standardLoopCharacteristics")) {
                refuse(issues, (Element) element.getParentNode(), "has a loop marker, which is not supported",
                        "Model the loop as a cycle back to a step that declares abada:maxIterations.");
            }
            if (Set.of("true", "1").contains(element.getAttribute("isForCompensation"))) {
                refuse(issues, element, "is a compensation activity, which is not supported",
                        "Model the undo step as an ordinary step after a gateway.");
            }
            if (is(element, "eventDefinitionRef")) {
                refuse(issues, (Element) element.getParentNode(), "refers to an event definition declared elsewhere",
                        "Write the message or timer definition inside the event.");
            }
            if (Set.of("true", "1").contains(element.getAttribute("parallelMultiple"))) {
                refuse(issues, element, "waits for all of its definitions, which is not supported",
                        "Wait for each one in a branch of a parallel gateway.");
            }
            checkVendorDirectives(element, issues);
        }
        return List.copyOf(issues);
    }

    private static void checkProcesses(List<Element> elements, List<BpmnValidationIssue> issues) {
        List<Element> processes = elements.stream().filter(element -> is(element, "process")).toList();
        boolean found = false;
        for (Element process : processes) {
            List<Element> starts = new ArrayList<>();
            boolean hasSteps = false;
            for (Element child : children(process)) {
                if (!BPMN.equals(child.getNamespaceURI())) continue;
                String name = child.getLocalName();
                if (name.equals("startEvent")) starts.add(child);
                if (STEPS.contains(name) || GATEWAYS.contains(name)) {
                    hasSteps = true;
                } else if (!DESCRIPTIVE.contains(name)) {
                    hasSteps = true;
                    refuse(issues, child, "is not supported", "Replace it with supported steps.");
                }
            }
            if (hasSteps && found) {
                refuse(issues, process, "is a second process: Abada deploys one process per file",
                        "Deploy each pool as its own file.");
            }
            if (!hasSteps && !found && processes.size() > 1) {
                refuse(issues, process, "comes first in the file but has no steps",
                        "Remove the empty process, or move it after the process to deploy.");
            }
            found = found || hasSteps;
            if (hasSteps && starts.isEmpty()) {
                refuse(issues, process, "has no start event", "Add one start event.");
            }
            starts.stream().skip(1).forEach(start -> refuse(issues, start,
                    "is an extra start event: a process has exactly one", "Keep one start event."));
        }
        if (!found) {
            issues.add(new BpmnValidationIssue(UNSUPPORTED_ELEMENT, ValidationSeverity.ERROR,
                    "The file has no process with steps", null, null, BPMN, null,
                    "Deploy a BPMN file that contains a process."));
        }
    }

    /** Only gateways split a path, and only exclusive and inclusive ones read the conditions of their flows. */
    private static void checkFlows(List<Element> elements, List<BpmnValidationIssue> issues) {
        Map<String, Element> steps = new LinkedHashMap<>();
        elements.stream().filter(element -> BPMN.equals(element.getNamespaceURI())
                && STEPS.contains(element.getLocalName())).forEach(step -> steps.put(step.getAttribute("id"), step));
        Set<String> deciding = elements.stream()
                .filter(element -> is(element, "exclusiveGateway") || is(element, "inclusiveGateway"))
                .map(gateway -> gateway.getAttribute("id")).collect(Collectors.toSet());
        Map<String, Integer> outgoing = new LinkedHashMap<>();
        for (Element flow : elements) {
            if (!is(flow, "sequenceFlow")) continue;
            String source = flow.getAttribute("sourceRef");
            if (steps.containsKey(source)) outgoing.merge(source, 1, Integer::sum);
            if (!deciding.contains(source)
                    && children(flow).stream().anyMatch(child -> is(child, "conditionExpression"))) {
                refuse(issues, flow, "has a condition but does not leave an exclusive or inclusive gateway",
                        "Add an exclusive or inclusive gateway and move the condition to its outgoing flow.");
            }
        }
        outgoing.forEach((id, count) -> {
            if (count > 1 && !is(steps.get(id), "boundaryEvent")) {
                refuse(issues, steps.get(id), "has " + count + " outgoing sequence flows, only gateways can split",
                        "Add a parallel, inclusive or exclusive gateway after it.");
            }
        });
    }

    private static void checkVendorDirectives(Element element, List<BpmnValidationIssue> issues) {
        String namespace = element.getNamespaceURI();
        boolean extension = is(element.getParentNode(), "extensionElements");
        if (extension && BpmnCompatibilityDetector.CAMUNDA_NAMESPACE.equals(namespace)) {
            boolean execution = CAMUNDA_EXECUTION.contains(element.getLocalName());
            issues.add(vendorIssue(element, (Element) element.getParentNode().getParentNode(),
                    execution ? ValidationSeverity.ERROR : ValidationSeverity.WARNING,
                    "camunda:" + element.getLocalName()));
        }
        if (extension && OTHER_ENGINES.containsKey(namespace)) {
            issues.add(vendorIssue(element, (Element) element.getParentNode().getParentNode(),
                    ValidationSeverity.ERROR, OTHER_ENGINES.get(namespace) + " '" + element.getLocalName() + "'"));
        }
        if (!BPMN.equals(namespace)) return;
        for (int i = 0; i < element.getAttributes().getLength(); i++) {
            Node attribute = element.getAttributes().item(i);
            String engine = attribute.getNamespaceURI() == null ? null
                    : OTHER_ENGINES.get(attribute.getNamespaceURI());
            if (engine != null) {
                issues.add(vendorIssue(attribute, element, ValidationSeverity.ERROR,
                        engine + " '" + attribute.getLocalName() + "'"));
            }
        }
    }

    private static BpmnValidationIssue vendorIssue(Node directive, Element owner, ValidationSeverity severity,
            String name) {
        return new BpmnValidationIssue(UNSUPPORTED_EXTENSION, severity,
                owner.getLocalName() + " '" + owner.getAttribute("id") + "' uses the " + name
                        + " extension, which Abada does not " + (severity == ValidationSeverity.ERROR
                                ? "execute" : "use"),
                null, owner.getAttribute("id"), directive.getNamespaceURI(), null,
                "Remove the directive or translate it to a supported Abada construct.");
    }

    private static void refuse(List<BpmnValidationIssue> issues, Element element, String problem, String resolution) {
        String id = element.getAttribute("id");
        issues.add(new BpmnValidationIssue(UNSUPPORTED_ELEMENT, ValidationSeverity.ERROR,
                element.getLocalName() + " '" + id + "' " + problem, null, id, element.getNamespaceURI(), null,
                resolution));
    }

    private static boolean is(Node node, String name) {
        return node != null && BPMN.equals(node.getNamespaceURI()) && name.equals(node.getLocalName());
    }

    private static List<Element> children(Element parent) {
        List<Element> children = new ArrayList<>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) children.add(element);
        }
        return children;
    }
}
