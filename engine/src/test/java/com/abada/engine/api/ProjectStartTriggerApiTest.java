package com.abada.engine.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.dto.MessageEventRequest;
import com.abada.engine.dto.StartTriggerDTO;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.persistence.repository.ProcessInstanceRepository;
import com.abada.engine.project.ProjectService;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** Listing and pausing automatic starts, and starting a process by an external message, with project roles. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class ProjectStartTriggerApiTest {
    @Autowired ProjectStartTriggerController triggers;
    @Autowired ProjectEventController events;
    @Autowired AbadaEngine engine;
    @Autowired ProjectService projects;
    @Autowired PrincipalRepository principals;
    @Autowired ProcessInstanceRepository instances;
    @Autowired DatabaseTestHelper database;

    private String project;
    private PrincipalEntity viewer;

    @BeforeEach
    void setUp() throws Exception {
        database.cleanup();
        engine.clearMemory();
        PrincipalEntity owner = principal("owner");
        viewer = principal("viewer");
        actAs(owner);
        project = projects.create("shop", "Shop", "").getId();
        projects.putMember(project, viewer.getId(), null, Set.of(Role.VIEWER), Set.of(), Set.of());
        for (String fixture : List.of("invoice-reminder", "order-warehouse")) {
            engine.deploy(project, Files.newInputStream(Path.of("src/test/resources/apl/" + fixture + ".apl.yaml")));
        }
    }

    @AfterEach
    void clearIdentity() { IdentityContext.clear(); }

    @Test
    void listsWhatStartsEachProcessAndPausesIt() {
        List<StartTriggerDTO> listed = triggers.list(project).getBody();
        assertThat(listed).extracting(StartTriggerDTO::processKey)
                .containsExactly("invoice_reminder", "invoice_reminder", "order_warehouse");
        StartTriggerDTO weekdays = listed.getFirst();
        assertThat(weekdays.cron()).isEqualTo("0 8 * * MON-FRI");
        assertThat(weekdays.timezone()).isEqualTo("Europe/Paris");
        assertThat(weekdays.nextStartAt()).isAfter(Instant.now());
        assertThat(listed.get(1).remainingStarts()).isEqualTo(3);
        assertThat(listed.get(2).messageName()).isEqualTo("order.placed");

        StartTriggerDTO paused = triggers.pause(project, listed.get(2).id()).getBody();
        assertThat(paused.paused()).isTrue();
        send("O-1", null);
        assertThat(instances.count()).isZero();
        assertThat(triggers.resume(project, paused.id()).getBody().paused()).isFalse();
        send("O-1", null);
        assertThat(instances.findAll()).singleElement()
                .satisfies(row -> assertThat(row.getStartedBy()).isEqualTo("owner"));
    }

    @Test
    void aRepeatedKeyStartsOneInstance() {
        send("O-2", "key-1");
        send("O-2", "key-1");
        assertThat(instances.count()).isEqualTo(1);
        assertThatThrownBy(() -> send("O-3", "key-1")).hasMessageContaining("different request");
    }

    @Test
    void aViewerReadsButDoesNotPauseOrSend() {
        String id = triggers.list(project).getBody().getFirst().id();
        actAs(viewer);
        assertThat(triggers.list(project).getBody()).hasSize(3);
        assertThatThrownBy(() -> triggers.pause(project, id)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> triggers.resume(project, id)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> send("O-4", null)).isInstanceOf(ApiException.class);
        actAs(principal("outsider"));
        assertThatThrownBy(() -> triggers.list(project)).isInstanceOf(ApiException.class);
    }

    private void send(String key, String idempotencyKey) {
        events.message(project, new MessageEventRequest("order.placed", key, Map.of("quantity", 1)), idempotencyKey);
    }

    private void actAs(PrincipalEntity principal) {
        IdentityContext.set(new Identity(principal.getId(), principal.getUsername(), List.of()));
    }

    private PrincipalEntity principal(String name) {
        PrincipalEntity principal = new PrincipalEntity();
        principal.setIssuer("test");
        principal.setSubjectId(name + "-subject");
        principal.setUsername(name);
        principal.setPrincipalType(PrincipalEntity.Type.HUMAN);
        principal.setFirstSeenAt(Instant.now());
        principal.setLastSeenAt(Instant.now());
        return principals.save(principal);
    }
}
