-- 升级前先停止所有旧版应用实例，避免旧代码继续领取或写入异步 RUNNING。
ALTER TABLE agent_run
    ADD COLUMN lease_owner VARCHAR(64) NULL AFTER version,
    ADD COLUMN lease_until DATETIME(3) NULL AFTER lease_owner,
    ADD COLUMN fence BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER lease_until,
    ADD COLUMN recovery_count INT UNSIGNED NOT NULL DEFAULT 0 AFTER fence,
    ADD COLUMN resume_mode VARCHAR(16) NOT NULL DEFAULT 'RUN' AFTER recovery_count,
    ADD KEY ix_agent_run_lease (execution_mode, status, lease_until, recovery_count);

UPDATE agent_run
SET resume_mode = 'RESUME'
WHERE execution_mode = 'ASYNC' AND status = 'RESUME_PENDING';

-- 旧版没有租约与检查点续跑语义，遗留的异步 RUNNING 无法安全接管，升级时明确失败。
UPDATE agent_run
SET status = 'FAILED',
    error_message = '服务升级时检测到未完成的异步运行，无法安全恢复',
    lease_owner = NULL,
    lease_until = NULL,
    version = version + 1,
    updated_at = CURRENT_TIMESTAMP(3)
WHERE execution_mode = 'ASYNC' AND status = 'RUNNING';
