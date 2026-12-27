package com.abada.engine.api;

import com.abada.engine.core.messaging.StartTriggerService;
import com.abada.engine.dto.StartTriggerDTO;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.persistence.entity.StartTriggerEntity;
import com.abada.engine.project.ProjectAccessService;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What starts the project's processes without a person: messages and schedules. */
@RestController
@RequestMapping("/v1/projects/{projectId}/start-triggers")
public class ProjectStartTriggerController {
    private final StartTriggerService triggers;
    private final ProjectAccessService access;

    public ProjectStartTriggerController(StartTriggerService triggers, ProjectAccessService access) {
        this.triggers = triggers;
        this.access = access;
    }

    @GetMapping
    public ResponseEntity<List<StartTriggerDTO>> list(@PathVariable String projectId) {
        access.require(projectId, Role.VIEWER, Role.MAINTAINER, Role.OPERATOR, Role.REVIEWER, Role.OWNER);
        return ResponseEntity.ok(triggers.list(projectId).stream().map(this::dto).toList());
    }

    @PostMapping("/{triggerId}/pause")
    public ResponseEntity<StartTriggerDTO> pause(@PathVariable String projectId, @PathVariable String triggerId) {
        return setPaused(projectId, triggerId, true);
    }

    @PostMapping("/{triggerId}/resume")
    public ResponseEntity<StartTriggerDTO> resume(@PathVariable String projectId, @PathVariable String triggerId) {
        return setPaused(projectId, triggerId, false);
    }

    private ResponseEntity<StartTriggerDTO> setPaused(String projectId, String triggerId, boolean paused) {
        access.requireActive(projectId, Role.OPERATOR, Role.OWNER);
        return ResponseEntity.ok(dto(triggers.setPaused(projectId, triggerId, paused, Instant.now())));
    }

    private StartTriggerDTO dto(StartTriggerEntity row) {
        return StartTriggerDTO.from(row, triggers.timer(row));
    }
}
