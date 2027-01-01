ALTER TABLE device_command ADD COLUMN transport VARCHAR(12) NOT NULL DEFAULT 'MANUAL';
ALTER TABLE outbox ADD COLUMN claimed_at TIMESTAMP(6) NULL;

CREATE TABLE robot_link (
    robot_id VARCHAR(32) PRIMARY KEY,
    gateway_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    state_seq BIGINT NOT NULL,
    verified_at TIMESTAMP(6) NOT NULL,
    matched BOOLEAN NOT NULL,
    FOREIGN KEY (robot_id) REFERENCES robot(robot_id)
) ENGINE=InnoDB;

CREATE TABLE inbox (
    robot_id VARCHAR(32) NOT NULL,
    event_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    command_id CHAR(36) NOT NULL UNIQUE,
    received_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY(robot_id, event_id),
    FOREIGN KEY (command_id) REFERENCES device_command(command_id)
) ENGINE=InnoDB;
