package com.abada.engine.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/** A message a {@code message-send} step sent, until it is delivered or expires (V52). */
@Entity
@Table(name = "process_messages")
public class ProcessMessageEntity {
    public enum Status { PENDING, DELIVERED, EXPIRED }

    @Id
    private String id = UUID.randomUUID().toString();

    @Column(name = "project_id")
    private String projectId;

    @Column(name = "message_name")
    private String messageName;

    @Column(name = "correlation_key")
    private String correlationKey;

    @Column(name = "variables_json", columnDefinition = "TEXT")
    private String variablesJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private Status status;

    @Column(name = "sender_instance_id")
    private String senderInstanceId;

    @Column(name = "sender_activity_id")
    private String senderActivityId;

    @Column(name = "started_by")
    private String startedBy;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "attempts")
    private int attempts;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "settled_at")
    private Instant settledAt;

    @Version
    @Column(name = "entity_version", nullable = false)
    private long entityVersion;

    public String getId() { return id; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String value) { this.projectId = value; }
    public String getMessageName() { return messageName; }
    public void setMessageName(String value) { this.messageName = value; }
    public String getCorrelationKey() { return correlationKey; }
    public void setCorrelationKey(String value) { this.correlationKey = value; }
    public String getVariablesJson() { return variablesJson; }
    public void setVariablesJson(String value) { this.variablesJson = value; }
    public Status getStatus() { return status; }
    public void setStatus(Status value) { this.status = value; }
    public String getSenderInstanceId() { return senderInstanceId; }
    public void setSenderInstanceId(String value) { this.senderInstanceId = value; }
    public String getSenderActivityId() { return senderActivityId; }
    public void setSenderActivityId(String value) { this.senderActivityId = value; }
    public String getStartedBy() { return startedBy; }
    public void setStartedBy(String value) { this.startedBy = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { this.createdAt = value; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant value) { this.expiresAt = value; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public void setNextAttemptAt(Instant value) { this.nextAttemptAt = value; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int value) { this.attempts = value; }
    public String getLastError() { return lastError; }
    public void setLastError(String value) { this.lastError = value; }
    public Instant getSettledAt() { return settledAt; }
    public void setSettledAt(Instant value) { this.settledAt = value; }
}
