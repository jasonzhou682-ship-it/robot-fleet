ALTER TABLE robot_link
    ADD COLUMN missing_command CHAR(36),
    ADD COLUMN reported_position VARCHAR(32),
    ADD COLUMN reported_loaded BOOLEAN;

ALTER TABLE fleet_history
    ADD COLUMN operator_name VARCHAR(40),
    ADD COLUMN reason VARCHAR(240),
    ADD COLUMN session_id CHAR(36),
    ADD COLUMN state_seq BIGINT,
    ADD COLUMN reported_position VARCHAR(32),
    ADD COLUMN reported_loaded BOOLEAN,
    ADD COLUMN task_version BIGINT;
