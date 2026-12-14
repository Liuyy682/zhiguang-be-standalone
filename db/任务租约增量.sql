-- 部署前先停止所有旧版 Agent Task worker，避免它们继续按无租约语义领取任务。
ALTER TABLE agent_task
    ADD COLUMN lease_owner VARCHAR(64) NULL AFTER status,
    ADD COLUMN lease_until DATETIME(3) NULL AFTER lease_owner,
    ADD COLUMN fence BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER lease_until,
    ADD COLUMN attempts INT UNSIGNED NOT NULL DEFAULT 0 AFTER fence,
    ADD COLUMN available_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) AFTER attempts,
    DROP INDEX ix_agent_task_queue,
    ADD KEY ix_agent_task_queue (status, available_at, task_id),
    ADD KEY ix_agent_task_lease (status, lease_until, task_id);

-- 将升级前遗留的 RUNNING 任务视为一次已尝试但租约已过期的任务，交由新 worker 重新领取。
UPDATE agent_task
SET lease_until = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND),
    attempts = 1
WHERE status = 'RUNNING';
