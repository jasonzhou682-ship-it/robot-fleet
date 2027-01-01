ALTER TABLE robot_link ADD COLUMN offline BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE fleet_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    occurred_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    robot_id VARCHAR(32) NOT NULL,
    task_id CHAR(36),
    command_id CHAR(36),
    event_type VARCHAR(24) NOT NULL,
    attempt INT,
    INDEX history_by_task (task_id, id),
    FOREIGN KEY (robot_id) REFERENCES robot(robot_id),
    FOREIGN KEY (task_id) REFERENCES transport_task(task_id),
    FOREIGN KEY (command_id) REFERENCES device_command(command_id)
) ENGINE=InnoDB;
