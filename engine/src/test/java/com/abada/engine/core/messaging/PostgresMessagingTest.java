package com.abada.engine.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.persistence.entity.ProcessMessageEntity;
import com.abada.engine.persistence.repository.ProcessInstanceRepository;
import com.abada.engine.persistence.repository.ProcessMessageRepository;
import com.abada.engine.persistence.repository.StartTriggerRepository;
import com.abada.engine.project.ProjectConstants;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** On PostgreSQL: immediate delivery, two engines on one database, and work left by a stopped engine. */
@Testcontainers
class PostgresMessagingTest {
    private static final String PROJECT = ProjectConstants.DEFAULT_PROJECT_ID;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("abada_messages").withUsername("abada").withPassword("abada");

    @Test
    void processesTalkRightAfterTheirCommandsCommit() throws Exception {
        try (ConfigurableApplicationContext context = start(true)) {
            context.getBean(DatabaseTestHelper.class).cleanup();
            AbadaEngine engine = context.getBean(AbadaEngine.class);
            deploy(engine, "order-warehouse");
            deploy(engine, "order-shop");
            List<String> shops = new ArrayList<>();
            for (int order = 0; order < 20; order++) {
                shops.add(engine.startProcess(PROJECT, "order_shop", "alice",
                        Map.of("order_id", "P-" + order, "items", order)).getId());
            }
            Instant limit = Instant.now().plusSeconds(20);
            while (Instant.now().isBefore(limit)
                    && !shops.stream().allMatch(id -> engine.getProcessInstanceById(id).isCompleted())) {
                Thread.sleep(50);
            }
            assertThat(shops).allSatisfy(id -> assertThat(engine.getProcessInstanceById(id).isCompleted()).isTrue());
            assertThat(context.getBean(ProcessInstanceRepository.class).count()).isEqualTo(40);
            assertThat(context.getBean(ProcessMessageRepository.class).findAll()).hasSize(40)
                    .allSatisfy(row -> assertThat(row.getStatus()).isEqualTo(ProcessMessageEntity.Status.DELIVERED));
        }
    }

    @Test
    void twoEnginesStartAndDeliverEachThingOnceEvenAfterAStop() throws Exception {
        Instant due;
        try (ConfigurableApplicationContext context = start(false)) {
            context.getBean(DatabaseTestHelper.class).cleanup();
            AbadaEngine engine = context.getBean(AbadaEngine.class);
            deploy(engine, "order-warehouse");
            deploy(engine, "order-shop");
            deploy(engine, "invoice-reminder");
            for (int order = 0; order < 10; order++) {
                engine.startProcess(PROJECT, "order_shop", "alice", Map.of("order_id", "R-" + order, "items", 1));
            }
            due = Instant.now().plus(Duration.ofDays(8));
        }
        // The first engine stopped with every message pending and both schedules planned.
        try (ConfigurableApplicationContext one = start(false); ConfigurableApplicationContext two = start(false)) {
            race(() -> one.getBean(AutomaticWorkPoller.class).startDue(due),
                    () -> two.getBean(AutomaticWorkPoller.class).startDue(due));
            ProcessInstanceRepository instances = one.getBean(ProcessInstanceRepository.class);
            assertThat(count(instances, "invoice_reminder")).as("one start per due schedule").isEqualTo(2);
            assertThat(one.getBean(StartTriggerRepository.class).findAll())
                    .filteredOn(row -> row.getNextFireAt() != null)
                    .allSatisfy(row -> assertThat(row.getNextFireAt()).isAfter(due));

            for (int round = 0; round < 3; round++) {
                Instant now = Instant.now().plus(Duration.ofMinutes(20L * round));
                race(() -> one.getBean(MessageDispatcher.class).deliverDue(now, 50),
                        () -> two.getBean(MessageDispatcher.class).deliverDue(now, 50));
            }
            assertThat(count(instances, "order_warehouse")).isEqualTo(10);
            assertThat(instances.findAll()).filteredOn(row -> !row.getProcessDefinitionId().equals("invoice_reminder"))
                    .allSatisfy(row -> assertThat(row.getEndDate()).isNotNull());
        }
    }

    private static long count(ProcessInstanceRepository instances, String processKey) {
        return instances.findAll().stream().filter(row -> processKey.equals(row.getProcessDefinitionId())).count();
    }

    private static void race(Runnable first, Runnable second) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<?>> runs = new ArrayList<>();
            for (Runnable run : List.of(first, second)) {
                runs.add(pool.submit(() -> {
                    go.await();
                    run.run();
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> run : runs) run.get();
        }
    }

    private static void deploy(AbadaEngine engine, String fixture) throws Exception {
        try (InputStream source = PostgresMessagingTest.class.getClassLoader()
                .getResourceAsStream("apl/" + fixture + ".apl.yaml")) {
            engine.deploy(PROJECT, source);
        }
    }

    private ConfigurableApplicationContext start(boolean immediately) {
        return new SpringApplicationBuilder(AbadaEngineApplication.class)
                .web(WebApplicationType.SERVLET)
                .initializers(context -> TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                        "server.port=0",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.datasource.driver-class-name=org.postgresql.Driver",
                        "spring.datasource.hikari.maximum-pool-size=5",
                        "spring.datasource.hikari.minimum-idle=1",
                        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                        "spring.jpa.hibernate.ddl-auto=validate",
                        "spring.flyway.enabled=true",
                        "abada.messages.deliver-immediately=" + immediately,
                        "abada.outbox.dispatcher.enabled=false",
                        "abada.security.mode=disabled",
                        "otel.sdk.disabled=true",
                        "management.tracing.enabled=false",
                        "management.otlp.metrics.export.enabled=false"))
                .run("--spring.profiles.active=test");
    }
}
