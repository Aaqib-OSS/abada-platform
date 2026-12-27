-- Messages between processes and automatic starts. Portable SQL (H2 and PostgreSQL). Additive.

-- What starts an instance of a deployed process besides a person: one row per trigger of the current
-- version, replaced when a new version is deployed. scheduled_for is the occurrence of a schedule that
-- comes next, next_fire_at when it is (re)tried; both are null for a message and for an ended schedule.
CREATE TABLE process_start_triggers (
    id               VARCHAR(36)  PRIMARY KEY,
    project_id       VARCHAR(36)  NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    process_key      VARCHAR(255) NOT NULL,
    deployment_id    VARCHAR(36)  NOT NULL,
    trigger_position INTEGER      NOT NULL,
    trigger_type     VARCHAR(16)  NOT NULL,
    message_name     VARCHAR(255),
    fingerprint      TEXT         NOT NULL,
    scheduled_for    TIMESTAMP WITH TIME ZONE,
    next_fire_at     TIMESTAMP WITH TIME ZONE,
    remaining_starts INTEGER,
    paused           BOOLEAN      DEFAULT FALSE NOT NULL,
    attempts         INTEGER      DEFAULT 0 NOT NULL,
    last_started_at  TIMESTAMP WITH TIME ZONE,
    last_instance_id VARCHAR(255),
    last_error       VARCHAR(1024),
    last_error_at    TIMESTAMP WITH TIME ZONE,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    entity_version   BIGINT       DEFAULT 0 NOT NULL,
    CONSTRAINT ck_process_start_triggers_type CHECK (trigger_type IN ('MESSAGE', 'TIMER'))
);
CREATE INDEX idx_process_start_triggers_due ON process_start_triggers (next_fire_at);
CREATE INDEX idx_process_start_triggers_process ON process_start_triggers (project_id, process_key);
CREATE INDEX idx_process_start_triggers_message ON process_start_triggers (project_id, message_name);

-- A message a message-send step sent, stored with the command that sent it and delivered in a later
-- transaction. variables_json is emptied once the message is delivered or has expired.
CREATE TABLE process_messages (
    id                  VARCHAR(36)  PRIMARY KEY,
    project_id          VARCHAR(36)  NOT NULL,
    message_name        VARCHAR(255) NOT NULL,
    correlation_key     VARCHAR(255),
    variables_json      TEXT,
    status              VARCHAR(16)  NOT NULL,
    sender_instance_id  VARCHAR(255) NOT NULL,
    sender_activity_id  VARCHAR(255) NOT NULL,
    started_by          VARCHAR(255) NOT NULL,
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    next_attempt_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    attempts            INTEGER      DEFAULT 0 NOT NULL,
    last_error          VARCHAR(1024),
    settled_at          TIMESTAMP WITH TIME ZONE,
    entity_version      BIGINT       DEFAULT 0 NOT NULL,
    CONSTRAINT fk_process_messages_sender FOREIGN KEY (sender_instance_id)
        REFERENCES process_instances (id) ON DELETE CASCADE,
    CONSTRAINT ck_process_messages_status CHECK (status IN ('PENDING', 'DELIVERED', 'EXPIRED'))
);
CREATE INDEX idx_process_messages_due ON process_messages (status, next_attempt_at);
CREATE INDEX idx_process_messages_waiting ON process_messages (project_id, message_name, correlation_key, status);
CREATE INDEX idx_process_messages_sender ON process_messages (sender_instance_id);

-- How many messages in a row started one process after another before this instance: bounds processes
-- that start each other without end.
ALTER TABLE process_instances ADD COLUMN message_depth INTEGER DEFAULT 0 NOT NULL;
