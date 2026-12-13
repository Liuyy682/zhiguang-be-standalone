-- Agent 异步运行、长工具任务和运行中用户引导。
-- 对已有数据库执行一次；全新数据库请直接使用 schema.sql。

ALTER TABLE agent_run
    ADD COLUMN execution_mode VARCHAR(8) NOT NULL DEFAULT 'SYNC' AFTER answer,
    ADD COLUMN error_message TEXT NULL AFTER execution_mode,
    ADD KEY ix_agent_run_queue (execution_mode, status, created_at);

CREATE TABLE agent_task (
    task_id CHAR(36) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    run_id CHAR(36) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    input_json JSON NOT NULL,
    status VARCHAR(16) NOT NULL,
    result_json JSON NULL,
    error_message TEXT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (task_id),
    KEY ix_agent_task_queue (status, created_at, task_id),
    KEY ix_agent_task_run (user_id, run_id, created_at),
    CONSTRAINT fk_agent_task_run FOREIGN KEY (user_id, run_id)
        REFERENCES agent_run(user_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE agent_guidance (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id BIGINT UNSIGNED NOT NULL,
    run_id CHAR(36) NOT NULL,
    message_id CHAR(36) NOT NULL,
    message TEXT NOT NULL,
    applied_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_guidance_message (user_id, run_id, message_id),
    KEY ix_agent_guidance_pending (user_id, run_id, applied_at, id),
    CONSTRAINT fk_agent_guidance_run FOREIGN KEY (user_id, run_id)
        REFERENCES agent_run(user_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
