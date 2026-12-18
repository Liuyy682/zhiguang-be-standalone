-- 执行前停止所有旧版本应用进程，避免迁移期间创建没有 deadline_at 的任务。
ALTER TABLE agent_task
    ADD COLUMN deadline_at DATETIME(3) NULL AFTER status;

-- 旧任务按创建时间加 300 秒回填，避免延长已经等待的任务期限。
UPDATE agent_task
SET deadline_at = DATE_ADD(created_at, INTERVAL 300 SECOND), updated_at = updated_at
WHERE deadline_at IS NULL;

-- 为仍在执行的历史任务收紧租约上限，保持 updated_at 原值；历史终态任务不改动。
UPDATE agent_task
SET lease_until = deadline_at, updated_at = updated_at
WHERE status = 'RUNNING' AND lease_until > deadline_at;

ALTER TABLE agent_task
    MODIFY COLUMN deadline_at DATETIME(3) NOT NULL,
    ADD KEY ix_agent_task_deadline (status, deadline_at, task_id);
