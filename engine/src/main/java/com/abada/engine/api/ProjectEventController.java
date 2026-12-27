package com.abada.engine.api;

import com.abada.engine.core.EventManager;
import com.abada.engine.core.IdempotencyService;
import com.abada.engine.dto.MessageEventRequest;
import com.abada.engine.dto.SignalEventRequest;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.project.ProjectAccessService;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/projects/{projectId}/events")
public class ProjectEventController {
    private final EventManager events;
    private final ProjectAccessService access;
    private final IdempotencyService idempotency;

    public ProjectEventController(EventManager events, ProjectAccessService access,
            IdempotencyService idempotency) {
        this.idempotency = idempotency;
        this.events = events;
        this.access = access;
    }

    @PostMapping("/messages")
    public ResponseEntity<Void> message(@PathVariable String projectId,
            @RequestBody MessageEventRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        // Existing instances may consume events after their project is archived; it starts no new ones.
        access.require(projectId, Role.OPERATOR, Role.OWNER);
        // The project is part of the fingerprint: a key reused for another project is refused.
        idempotency.execute(idempotencyKey, "project.event.message", Map.of("projectId", projectId, "message", request),
                () -> {
                    events.correlateMessage(projectId, request.messageName(), request.correlationKey(),
                            request.variables());
                    return Map.of("status", "Accepted");
                });
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/signals")
    public ResponseEntity<Void> signal(@PathVariable String projectId,
            @RequestBody SignalEventRequest request) {
        access.require(projectId, Role.OPERATOR, Role.OWNER);
        events.broadcastSignal(projectId, request.signalName(), request.variables());
        return ResponseEntity.accepted().build();
    }
}
