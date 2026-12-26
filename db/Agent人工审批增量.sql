-- Agent HITL 人工审批单表。
-- 对已有数据库执行一次；全新数据库请直接使用 schema.sql。

CREATE TABLE IF NOT EXISTS agent_approval (
    approval_id CHAR(36) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    run_id CHAR(36) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    input_json JSON NOT NULL,
    preview_json JSON NOT NULL,
    status VARCHAR(24) NOT NULL,
    approved_input_json JSON NULL,
    decision_reason VARCHAR(500) NULL,
    result_json JSON NULL,
    error_message VARCHAR(255) NULL,
    expires_at DATETIME(3) NOT NULL,
    decided_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (approval_id),
    KEY ix_agent_approval_run (user_id, run_id, created_at),
    KEY ix_agent_approval_user_status (user_id, status, expires_at, created_at),
    KEY ix_agent_approval_expire (status, expires_at, approval_id),
    CONSTRAINT fk_agent_approval_run FOREIGN KEY (user_id, run_id)
        REFERENCES agent_run(user_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
