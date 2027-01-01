-- 架构 §5.2 的固定模拟电量，不代表设备实测值。旧分配不反推策略。
ALTER TABLE robot ADD COLUMN battery INT NOT NULL DEFAULT 0 CHECK (battery BETWEEN 0 AND 100);
UPDATE robot SET battery=40 WHERE robot_id='R001';
UPDATE robot SET battery=80 WHERE robot_id='R002';
ALTER TABLE task_event ADD COLUMN strategy VARCHAR(24);
