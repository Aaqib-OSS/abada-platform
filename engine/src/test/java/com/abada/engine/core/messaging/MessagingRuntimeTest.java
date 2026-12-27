package com.abada.engine.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.EventManager;
import com.abada.engine.core.ProcessInstance;
import com.abada.engine.core.model.ProcessStatus;
import com.abada.engine.persistence.entity.ActivityHistoryEntity;
import com.abada.engine.persistence.entity.JobEntity;
import com.abada.engine.persistence.entity.ProcessMessageEntity;
import com.abada.engine.persistence.entity.ProjectEntity;
import com.abada.engine.persistence.entity.StartTriggerEntity;
import com.abada.engine.persistence.repository.ActivityHistoryRepository;
import com.abada.engine.persistence.repository.IncidentRepository;
import com.abada.engine.persistence.repository.JobRepository;
import com.abada.engine.persistence.repository.ProcessInstanceRepository;
import com.abada.engine.persistence.repository.ProcessMessageRepository;
import com.abada.engine.persistence.repository.ProjectRepository;
import com.abada.engine.persistence.repository.StartTriggerRepository;
import com.abada.engine.project.ProjectConstants;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** Messages between processes, automatic starts and dated timers; deliveries are driven by hand. */
@SpringBootTest(properties = { "abada.messages.deliver-immediately=false", "abada.jobs.initial-delay-ms=3600000",
        // Its own database: the pollers of other test contexts must not take its work, nor it theirs.
        "spring.datasource.url=jdbc:h2:mem:messaging;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=false" })
@ActiveProfiles("test")
class MessagingRuntimeTest {
    private static final String PROJECT = ProjectConstants.DEFAULT_PROJECT_ID;

    @Autowired AbadaEngine engine;
    @Autowired EventManager events;
    @Autowired MessageDispatcher dispatcher;
    @Autowired AutomaticWorkPoller poller;
    @Autowired StartTriggerService triggers;
    @Autowired StartTriggerRepository triggerRows;
    @Autowired ProcessMessageRepository messages;
    @Autowired ProcessInstanceRepository instances;
    @Autowired ActivityHistoryRepository history;
    @Autowired IncidentRepository incidents;
    @Autowired JobRepository jobs;
    @Autowired ProjectRepository projects;
    @Autowired DatabaseTestHelper database;

    @BeforeEach
    void setUp() {
        database.cleanup();
        engine.clearMemory();
    }

    @AfterEach
    void restoreProject() {
        project(ProjectEntity.Status.ACTIVE);
    }

    // ---- messages ----

    @Test
    void aSentMessageStartsAProcessWhoseAnswerResumesTheSender() throws Exception {
        deploy("order-warehouse");
        deploy("order-shop");
        ProcessInstance shop = engine.startProcess(PROJECT, "order_shop", "alice", Map.of("order_id", "O-1", "items", 3));

        assertThat(shop.isCompleted()).isFalse();
        assertThat(instancesOf("order_warehouse")).as("delivery is never part of the sender's command").isEmpty();
        assertThat(dispatcher.deliverDue(Instant.now(), 50)).isEqualTo(1);

        ProcessInstance warehouse = engine.getProcessInstanceById(instancesOf("order_warehouse").getFirst());
        assertThat(warehouse.isCompleted()).isTrue();
        assertThat(warehouse.getStartedBy()).isEqualTo("alice");
        assertThat(warehouse.getVariables()).containsEntry("reference", "O-1").containsEntry("correlationKey", "O-1");
        assertThat(((Number) warehouse.getVariable("quantity")).intValue()).isEqualTo(6);
        assertThat(detail(warehouse.getId(), "PROCESS_STARTED")).contains("\"trigger\":\"message\"", "order.placed");

        assertThat(dispatcher.deliverDue(Instant.now(), 50)).isEqualTo(1);
        ProcessInstance done = engine.getProcessInstanceById(shop.getId());
        assertThat(done.isCompleted()).isTrue();
        assertThat(((Number) done.getVariable("shipped_quantity")).intValue()).isEqualTo(6);
        assertThat(messages.findAll()).hasSize(2).allSatisfy(message -> {
            assertThat(message.getStatus()).isEqualTo(ProcessMessageEntity.Status.DELIVERED);
            assertThat(message.getVariablesJson()).isNull();
        });
        assertThat(detail(shop.getId(), "MESSAGE_DELIVERED")).contains(warehouse.getId());
        assertThat(dispatcher.deliverDue(Instant.now().plus(1, ChronoUnit.DAYS), 50)).isZero();
    }

    @Test
    void bpmnDiagramsExchangeMessagesAndStartOnASchedule() throws Exception {
        deploySource(Files.readString(Path.of("src/test/resources/bpmn/order-warehouse-messages.bpmn")));
        deploySource(Files.readString(Path.of("src/test/resources/bpmn/order-shop-messages.bpmn")));
        ProcessInstance shop = engine.startProcess(PROJECT, "order-shop-bpmn", "alice",
                Map.of("correlationKey", "O-9", "quantity", 4));
        assertThat(dispatcher.deliverDue(Instant.now(), 50)).isEqualTo(1);
        ProcessInstance warehouse = engine.getProcessInstanceById(instancesOf("order-warehouse-bpmn").getFirst());
        assertThat(warehouse.isCompleted()).as("its end event sends the answer").isTrue();
        assertThat(((Number) warehouse.getVariable("quantity")).intValue()).isEqualTo(4);
        dispatcher.deliverDue(Instant.now(), 50);
        assertThat(engine.getProcessInstanceById(shop.getId()).isCompleted()).isTrue();

        deploySource(Files.readString(Path.of("src/test/resources/bpmn/scheduled-start.bpmn")));
        assertThat(triggers.list(PROJECT)).filteredOn(row -> row.getProcessKey().equals("scheduled-bpmn")).hasSize(3);
        assertThat(poller.startDue(Instant.parse("2027-01-04T06:00:30Z"))).isPositive();
        ProcessInstance planned = engine.getProcessInstanceById(instancesOf("scheduled-bpmn").getFirst());
        // No due_date was given: the wait stops with an incident instead of firing at a wrong time.
        assertThat(incidents.findAll()).filteredOn(row -> row.getProcessInstanceId().equals(planned.getId()))
                .singleElement().satisfies(row -> assertThat(row.getType()).hasToString("INVALID_TIMER"));
    }

    @Test
    void aMessageWithoutAReceiverWaitsAndReachesOneThatComesLater() throws Exception {
        deploy("order-shop");
        ProcessInstance shop = engine.startProcess(PROJECT, "order_shop", "alice", Map.of("order_id", "O-2", "items", 1));
        Instant now = Instant.now();
        assertThat(dispatcher.deliverDue(now, 50)).isEqualTo(1);
        assertThat(dispatcher.deliverDue(now, 50)).as("the next attempt is a minute later").isZero();
        assertThat(messages.findAll()).singleElement().satisfies(message -> {
            assertThat(message.getStatus()).isEqualTo(ProcessMessageEntity.Status.PENDING);
            assertThat(message.getAttempts()).isEqualTo(1);
        });

        deploy("order-warehouse");
        assertThat(dispatcher.deliverDue(now.plusSeconds(61), 50)).isEqualTo(1);
        assertThat(instancesOf("order_warehouse")).hasSize(1);
        assertThat(engine.getProcessInstanceById(shop.getId()).isCompleted()).isFalse();
    }

    @Test
    void anUndeliveredMessageExpiresAndSaysSoInTheSendersHistory() throws Exception {
        deploy("order-shop");
        ProcessInstance shop = engine.startProcess(PROJECT, "order_shop", "alice", Map.of("order_id", "O-3", "items", 1));
        dispatcher.deliverDue(Instant.now().plus(Duration.ofHours(3)), 50);
        assertThat(messages.findAll()).singleElement().satisfies(message -> {
            assertThat(message.getStatus()).isEqualTo(ProcessMessageEntity.Status.EXPIRED);
            assertThat(message.getVariablesJson()).isNull();
        });
        assertThat(detail(shop.getId(), "MESSAGE_EXPIRED")).contains("order.placed");
        deploy("order-warehouse");
        dispatcher.deliverDue(Instant.now().plus(Duration.ofHours(4)), 50);
        assertThat(instancesOf("order_warehouse")).isEmpty();
    }

    @Test
    void aMessageThatCannotBeComputedStopsAsAnIncidentThatCanBeRetried() throws Exception {
        deploy("order-shop");
        ProcessInstance shop = engine.startProcess(PROJECT, "order_shop", "alice", Map.of("order_id", "", "items", 1));
        assertThat(messages.count()).isZero();
        var incident = incidents.findAll().getFirst();
        assertThat(incident.getType()).isEqualTo("MESSAGE_NOT_SENT");
        assertThat(incident.getMessage()).contains("correlation_key is empty");
        engine.retryIncident(shop.getId(), incident.getId());
        assertThat(messages.count()).as("still empty, so still stopped").isZero();
    }

    @Test
    void aSuspendedReceiverGetsTheMessageOnceResumed() throws Exception {
        deploy("order-shop");
        ProcessInstance shop = engine.startProcess(PROJECT, "order_shop", "alice", Map.of("order_id", "O-4", "items", 1));
        deploy("order-warehouse");
        Instant now = Instant.now();
        dispatcher.deliverDue(now, 50);
        engine.suspendProcessInstance(shop.getId(), true);
        dispatcher.deliverDue(Instant.now(), 50);
        assertThat(messages.findAll()).filteredOn(message -> message.getMessageName().equals("order.shipped"))
                .singleElement().satisfies(message -> {
                    assertThat(message.getStatus()).isEqualTo(ProcessMessageEntity.Status.PENDING);
                    assertThat(message.getLastError()).isNotBlank();
                });
        engine.suspendProcessInstance(shop.getId(), false);
        dispatcher.deliverDue(now.plusSeconds(120), 50);
        assertThat(engine.getProcessInstanceById(shop.getId()).isCompleted()).isTrue();
    }

    @Test
    void twoWaitsOnTheSameKeyAreServedOldestFirst() throws Exception {
        deploy("order-shop");
        String first = engine.startProcess(PROJECT, "order_shop", "a", Map.of("order_id", "O-5", "items", 1)).getId();
        Thread.sleep(5);
        String second = engine.startProcess(PROJECT, "order_shop", "a", Map.of("order_id", "O-5", "items", 1)).getId();
        events.correlateMessage(PROJECT, "order.shipped", "O-5", Map.of());
        assertThat(engine.getProcessInstanceById(first).isCompleted()).isTrue();
        assertThat(engine.getProcessInstanceById(second).isCompleted()).isFalse();
        events.correlateMessage(PROJECT, "order.shipped", "O-5", null);
        assertThat(engine.getProcessInstanceById(second).isCompleted()).isTrue();
    }

    @Test
    void processesThatStartEachOtherAreStopped() {
        deploySource(relay("ping", "a", "b"));
        deploySource(relay("pong", "b", "a"));
        events.correlateMessage(PROJECT, "a", null, Map.of());
        Instant now = Instant.now();
        for (int round = 0; round < 60; round++) dispatcher.deliverDue(now.plusSeconds(round), 50);
        assertThat(instances.count()).isEqualTo(20);
        assertThat(messages.findAll()).filteredOn(m -> m.getStatus() == ProcessMessageEntity.Status.PENDING)
                .singleElement().satisfies(m -> assertThat(m.getLastError()).contains("already started each other"));
    }

    @Test
    void anExternalMessageStartsNothingInAnArchivedProject() throws Exception {
        deploy("order-warehouse");
        project(ProjectEntity.Status.ARCHIVED);
        events.correlateMessage(PROJECT, "order.placed", "O-6", Map.of("quantity", 1));
        assertThat(instances.count()).isZero();
        project(ProjectEntity.Status.ACTIVE);
        events.correlateMessage(PROJECT, "order.placed", "O-6", Map.of("quantity", 1));
        assertThat(instancesOf("order_warehouse")).hasSize(1);
        events.correlateMessage(PROJECT, "order.other", "O-6", Map.of());
        assertThat(instances.count()).isEqualTo(1);
    }

    // ---- schedules ----

    @Test
    void aScheduleStartsInstancesUntilItsCountIsReached() throws Exception {
        deploySource(scheduled("every: PT1H, times: 2, variables: {origin: hourly, level: 3}"));
        Instant now = Instant.now();
        assertThat(poller.startDue(now)).isZero();
        assertThat(poller.startDue(now.plus(Duration.ofMinutes(61)))).isEqualTo(1);
        ProcessInstance started = engine.getProcessInstanceById(instancesOf("scheduled").getFirst());
        assertThat(started.getStartedBy()).isEqualTo("system");
        assertThat(started.getVariables()).containsEntry("origin", "hourly");
        assertThat(detail(started.getId(), "PROCESS_STARTED")).contains("\"trigger\":\"timer\"", "scheduledFor");
        assertThat(triggerRows.findAll().getFirst().getLastInstanceId()).isEqualTo(started.getId());
        // Several occurrences missed: one start, and the schedule has then reached its count.
        assertThat(poller.startDue(now.plus(Duration.ofHours(7)))).isEqualTo(1);
        assertThat(poller.startDue(now.plus(Duration.ofDays(7)))).isZero();
        assertThat(triggerRows.findAll().getFirst().getNextFireAt()).isNull();
    }

    @Test
    void aNewVersionKeepsAnUnchangedScheduleAndReplacesAChangedOne() {
        deploySource(scheduled("every: PT1H"));
        StartTriggerEntity before = triggerRows.findAll().getFirst();
        deploySource(scheduled("every: PT1H, variables: {origin: v2}"));
        StartTriggerEntity kept = triggerRows.findAll().getFirst();
        assertThat(kept.getId()).isEqualTo(before.getId());
        assertThat(kept.getNextFireAt()).isEqualTo(before.getNextFireAt());
        assertThat(kept.getDeploymentId()).isNotEqualTo(before.getDeploymentId());
        poller.startDue(Instant.now().plus(Duration.ofHours(2)));
        assertThat(engine.getProcessInstanceById(instancesOf("scheduled").getFirst()).getVariable("origin"))
                .isEqualTo("v2");

        deploySource(scheduled("every: PT2H"));
        assertThat(triggerRows.findAll()).singleElement()
                .satisfies(row -> assertThat(row.getId()).isNotEqualTo(before.getId()));
        deploySource(scheduled("every: PT2H").replaceAll("      triggers: .*\n", ""));
        assertThat(triggerRows.count()).isZero();
    }

    @Test
    void aFailedStartIsRetriedThenSkippedAndLeavesNoInstance() {
        // The first gateway reads a variable nobody sets, so every start is refused.
        deploySource(scheduled("every: PT1H").replace("{id: done, type: end}", "{id: done, type: end}\n"
                + "    - {id: route, type: condition, rules: [{if: '${missing > 1}', then: done}, {else: done, then: done}]}")
                .replace("next: done\n    - {id: done", "next: route\n    - {id: done"));
        Instant due = triggerRows.findAll().getFirst().getScheduledFor();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(poller.startDue(due.plusSeconds(60L * attempt))).isZero();
            StartTriggerEntity row = triggerRows.findAll().getFirst();
            assertThat(row.getScheduledFor()).isEqualTo(due);
            assertThat(row.getAttempts()).isEqualTo(attempt + 1);
            assertThat(row.getLastError()).contains("missing");
        }
        poller.startDue(due.plusSeconds(120));
        StartTriggerEntity skipped = triggerRows.findAll().getFirst();
        assertThat(skipped.getAttempts()).isZero();
        assertThat(skipped.getScheduledFor()).isEqualTo(due.plus(Duration.ofHours(1)));
        assertThat(instances.count()).isZero();
        assertThat(history.findAll()).filteredOn(row -> row.getEventType().equals("PROCESS_START_FAILED")).hasSize(3);
    }

    @Test
    void aPausedScheduleStartsNothingAndGoesOnWithTheNextOccurrence() {
        deploySource(scheduled("every: PT1H"));
        StartTriggerEntity row = triggerRows.findAll().getFirst();
        Instant due = row.getScheduledFor();
        triggers.setPaused(PROJECT, row.getId(), true, Instant.now());
        Instant later = due.plus(Duration.ofMinutes(150));
        assertThat(poller.startDue(later)).isZero();
        triggers.setPaused(PROJECT, row.getId(), false, later);
        assertThat(poller.startDue(later)).isZero();
        assertThat(triggerRows.findAll().getFirst().getNextFireAt()).isEqualTo(due.plus(Duration.ofHours(3)));
        assertThatThrownBy(() -> triggers.setPaused("other", row.getId(), true, later)).hasMessageContaining("not found");
    }

    @Test
    void anArchivedProjectStartsNothing() {
        deploySource(scheduled("every: PT1H"));
        project(ProjectEntity.Status.ARCHIVED);
        assertThat(poller.startDue(Instant.now().plus(Duration.ofHours(2)))).isZero();
    }

    @Test
    void aPastStartDateIsAWarningAndNeverStarts() {
        var deployed = deploySource(scheduled("at: '2020-01-01'"));
        assertThat(deployed.getCompatibilityReport()).contains(StartTriggerService.PAST_START_DATE);
        assertThat(poller.startDue(Instant.now().plus(Duration.ofDays(1)))).isZero();
    }

    // ---- dated timers ----

    @Test
    void aTimerWaitsForADateFromTheInstance() throws Exception {
        deploy("invoice-reminder");
        ProcessInstance waiting = engine.startProcess(PROJECT, "invoice_reminder", "alice",
                Map.of("due_date", "2040-06-01T08:00", "correlationKey", "I-1"));
        assertThat(jobs.findAll()).singleElement().extracting(JobEntity::getExecutionTimestamp)
                .isEqualTo(Instant.parse("2040-06-01T06:00:00Z"));
        engine.resumeFromEvent(waiting.getId(), "untilDue", Map.of());
        assertThat(jobs.findAll()).anySatisfy(job -> {
            assertThat(job.getEventId()).isEqualTo("firstOf_e1");
            assertThat(job.getExecutionTimestamp()).isAfter(Instant.now())
                    .isBefore(Instant.now().plus(Duration.ofDays(4)));
        });
    }

    @Test
    void aTimerWithoutADateStopsAsAnIncident() throws Exception {
        deploy("invoice-reminder");
        ProcessInstance stopped = engine.startProcess(PROJECT, "invoice_reminder", "alice",
                Map.of("due_date", "soon", "correlationKey", "I-2"));
        assertThat(engine.getProcessInstanceById(stopped.getId()).getStatus()).isEqualTo(ProcessStatus.RUNNING);
        assertThat(jobs.count()).isZero();
        assertThat(incidents.findAll()).singleElement().satisfies(incident -> {
            assertThat(incident.getType()).isEqualTo("INVALID_TIMER");
            assertThat(incident.getMessage()).contains("does not give a date");
        });
    }

    // ---- helpers ----

    private void deploy(String fixture) throws Exception {
        deploySource(Files.readString(Path.of("src/test/resources/apl/" + fixture + ".apl.yaml")));
    }

    private com.abada.engine.persistence.entity.ProcessDefinitionEntity deploySource(String source) {
        return engine.deploy(PROJECT, new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)));
    }

    private static String scheduled(String trigger) {
        return "version: abada.io/v1\nmetadata: {name: Scheduled}\nflow:\n  entry: start\n  nodes:\n"
                + "    - id: start\n      type: webhook\n      triggers: [{" + trigger + "}]\n      next: done\n"
                + "    - {id: done, type: end}\n";
    }

    private static String relay(String name, String receives, String sends) {
        return "version: abada.io/v1\nmetadata: {name: " + name + "}\nflow:\n  entry: start\n  nodes:\n"
                + "    - {id: start, type: webhook, triggers: [{message: " + receives + "}], next: send}\n"
                + "    - {id: send, type: message-send, message: " + sends + ", next: done}\n"
                + "    - {id: done, type: end}\n";
    }

    private List<String> instancesOf(String processKey) {
        return instances.findAll().stream().filter(row -> processKey.equals(row.getProcessDefinitionId()))
                .map(row -> row.getId()).toList();
    }

    private String detail(String instanceId, String eventType) {
        return history.findAll().stream().filter(row -> instanceId.equals(row.getProcessInstanceId())
                && eventType.equals(row.getEventType())).map(ActivityHistoryEntity::getDetailsJson)
                .findFirst().orElseThrow(() -> new AssertionError("no " + eventType));
    }

    private void project(ProjectEntity.Status status) {
        ProjectEntity project = projects.findById(PROJECT).orElseThrow();
        project.setStatus(status);
        projects.save(project);
    }
}
