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

/** What starts an instance of the current version of a process besides a person (V52). */
@Entity
@Table(name = "process_start_triggers")
public class StartTriggerEntity {
    public enum Type { MESSAGE, TIMER }

    @Id
    private String id = UUID.randomUUID().toString();

    @Column(name = "project_id")
    private String projectId;

    @Column(name = "process_key")
    private String processKey;

    @Column(name = "deployment_id")
    private String deploymentId;

    @Column(name = "trigger_position")
    private int position;

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_type")
    private Type type;

    @Column(name = "message_name")
    private String messageName;

    @Column(name = "fingerprint", columnDefinition = "TEXT")
    private String fingerprint;

    @Column(name = "scheduled_for")
    private Instant scheduledFor;

    @Column(name = "next_fire_at")
    private Instant nextFireAt;

    @Column(name = "remaining_starts")
    private Integer remainingStarts;

    @Column(name = "paused")
    private boolean paused;

    @Column(name = "attempts")
    private int attempts;

    @Column(name = "last_started_at")
    private Instant lastStartedAt;

    @Column(name = "last_instance_id")
    private String lastInstanceId;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "last_error_at")
    private Instant lastErrorAt;

    @Column(name = "created_at")
    private Instant createdAt;

    @Version
    @Column(name = "entity_version", nullable = false)
    private long entityVersion;

    public String getId() { return id; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String value) { this.projectId = value; }
    public String getProcessKey() { return processKey; }
    public void setProcessKey(String value) { this.processKey = value; }
    public String getDeploymentId() { return deploymentId; }
    public void setDeploymentId(String value) { this.deploymentId = value; }
    public int getPosition() { return position; }
    public void setPosition(int value) { this.position = value; }
    public Type getType() { return type; }
    public void setType(Type value) { this.type = value; }
    public String getMessageName() { return messageName; }
    public void setMessageName(String value) { this.messageName = value; }
    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String value) { this.fingerprint = value; }
    public Instant getScheduledFor() { return scheduledFor; }
    public void setScheduledFor(Instant value) { this.scheduledFor = value; }
    public Instant getNextFireAt() { return nextFireAt; }
    public void setNextFireAt(Instant value) { this.nextFireAt = value; }
    public Integer getRemainingStarts() { return remainingStarts; }
    public void setRemainingStarts(Integer value) { this.remainingStarts = value; }
    public boolean isPaused() { return paused; }
    public void setPaused(boolean value) { this.paused = value; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int value) { this.attempts = value; }
    public Instant getLastStartedAt() { return lastStartedAt; }
    public void setLastStartedAt(Instant value) { this.lastStartedAt = value; }
    public String getLastInstanceId() { return lastInstanceId; }
    public void setLastInstanceId(String value) { this.lastInstanceId = value; }
    public String getLastError() { return lastError; }
    public void setLastError(String value) { this.lastError = value; }
    public Instant getLastErrorAt() { return lastErrorAt; }
    public void setLastErrorAt(Instant value) { this.lastErrorAt = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { this.createdAt = value; }
}
