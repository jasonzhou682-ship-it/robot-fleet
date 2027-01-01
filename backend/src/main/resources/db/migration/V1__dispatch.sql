CREATE TABLE robot (
    robot_id VARCHAR(32) PRIMARY KEY,
    online BOOLEAN NOT NULL DEFAULT FALSE,
    loaded BOOLEAN NOT NULL DEFAULT FALSE,
    occupied BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;

CREATE TABLE transport_task (
    task_id CHAR(36) PRIMARY KEY,
    request_key CHAR(36) NOT NULL UNIQUE,
    status VARCHAR(16) NOT NULL DEFAULT 'QUEUED',
    completed INT NOT NULL DEFAULT 0,
    current_command CHAR(36),
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX task_queue (status, created_at, task_id),
    CHECK ((status = 'QUEUED' AND completed = 0 AND current_command IS NULL)
        OR (status = 'RUNNING' AND completed BETWEEN 0 AND 3 AND current_command IS NOT NULL)
        OR (status = 'SUCCEEDED' AND completed = 4 AND current_command IS NULL))
) ENGINE=InnoDB;

CREATE TABLE active_assignment (
    assignment_id CHAR(36) PRIMARY KEY,
    task_id CHAR(36) NOT NULL UNIQUE,
    robot_id VARCHAR(32) NOT NULL UNIQUE,
    assigned_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (task_id) REFERENCES transport_task(task_id),
    FOREIGN KEY (robot_id) REFERENCES robot(robot_id)
) ENGINE=InnoDB;

CREATE TABLE device_command (
    command_id CHAR(36) PRIMARY KEY,
    task_id CHAR(36) NOT NULL,
    assignment_id CHAR(36) NOT NULL,
    robot_id VARCHAR(32) NOT NULL,
    action_id CHAR(2) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    UNIQUE (task_id, action_id),
    FOREIGN KEY (task_id) REFERENCES transport_task(task_id),
    FOREIGN KEY (robot_id) REFERENCES robot(robot_id)
) ENGINE=InnoDB;

CREATE TABLE outbox (
    message_id CHAR(36) PRIMARY KEY,
    command_id CHAR(36) NOT NULL UNIQUE,
    payload JSON NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    processed_at TIMESTAMP(6) NULL,
    INDEX due (processed_at, next_retry_at),
    FOREIGN KEY (command_id) REFERENCES device_command(command_id)
) ENGINE=InnoDB;

CREATE TABLE task_event (
    event_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id CHAR(36) NOT NULL,
    task_version BIGINT NOT NULL,
    event_type VARCHAR(16) NOT NULL,
    assignment_id CHAR(36),
    robot_id VARCHAR(32),
    command_id CHAR(36),
    occurred_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (task_id, task_version, event_type),
    FOREIGN KEY (task_id) REFERENCES transport_task(task_id),
    FOREIGN KEY (command_id) REFERENCES device_command(command_id)
) ENGINE=InnoDB;

-- 仅用于本地双车模拟，真实设备上线需完成会话核对。
INSERT INTO robot(robot_id, online) VALUES ('R001', TRUE), ('R002', TRUE);
