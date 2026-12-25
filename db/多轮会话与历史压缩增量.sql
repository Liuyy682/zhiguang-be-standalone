-- 适用于已建第五阶段 agent_run 且尚未添加会话列的 MySQL 8 库，执行一次。旧运行保留空会话。
CREATE TABLE IF NOT EXISTS agent_conversation (
    conversation_id CHAR(36) NOT NULL PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    title VARCHAR(128) NULL,
    active_run_id CHAR(36) NULL,
    next_seq BIGINT UNSIGNED NOT NULL DEFAULT 0,
    topic_boundary_seq BIGINT UNSIGNED NOT NULL DEFAULT 0,
    active_summary_id BIGINT UNSIGNED NULL,
    summary_status VARCHAR(16) NOT NULL DEFAULT 'IDLE',
    summary_lease_owner VARCHAR(64) NULL,
    summary_lease_until DATETIME(3) NULL,
    summary_fence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    summary_attempts INT UNSIGNED NOT NULL DEFAULT 0,
    summary_available_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    summary_error VARCHAR(255) NULL,
    last_message_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_agent_conversation_user_conv (user_id, conversation_id),
    KEY ix_agent_conversation_user_last_msg (user_id, last_message_at, conversation_id),
    KEY ix_agent_conversation_summary_queue (summary_status, summary_available_at, last_message_at),
    KEY ix_agent_conversation_summary_lease (summary_status, summary_lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE agent_run
    ADD conversation_id CHAR(36) NULL AFTER run_id,
    ADD new_topic TINYINT(1) NOT NULL DEFAULT 0 AFTER conversation_id,
    ADD UNIQUE KEY uk_agent_run_user_conv_run (user_id, conversation_id, run_id),
    ADD KEY ix_agent_run_conversation (user_id, conversation_id, created_at),
    ADD CONSTRAINT fk_agent_run_conversation FOREIGN KEY (user_id, conversation_id) REFERENCES agent_conversation(user_id, conversation_id);

CREATE TABLE IF NOT EXISTS agent_message (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    conversation_id CHAR(36) NOT NULL,
    run_id CHAR(36) NOT NULL,
    seq BIGINT UNSIGNED NOT NULL,
    role VARCHAR(16) NOT NULL,
    content MEDIUMTEXT NOT NULL,
    referenced_resources_json JSON NULL,
    metadata_json JSON NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_agent_message_conv_seq (conversation_id, seq),
    KEY ix_agent_message_user_conv_seq (user_id, conversation_id, seq),
    KEY ix_agent_message_run (user_id, run_id, seq),
    CONSTRAINT fk_agent_message_conversation FOREIGN KEY (user_id, conversation_id) REFERENCES agent_conversation(user_id, conversation_id),
    CONSTRAINT fk_agent_message_run_conv FOREIGN KEY (user_id, conversation_id, run_id) REFERENCES agent_run(user_id, conversation_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_summary (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    conversation_id CHAR(36) NOT NULL,
    version INT UNSIGNED NOT NULL,
    covered_from_seq BIGINT UNSIGNED NOT NULL,
    covered_until_seq BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL,
    summary_json JSON NOT NULL,
    referenced_resources_json JSON NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_agent_summary_conv_version (conversation_id, version),
    KEY ix_agent_summary_user_conv_status (user_id, conversation_id, status, covered_until_seq),
    CONSTRAINT fk_agent_summary_conversation FOREIGN KEY (user_id, conversation_id) REFERENCES agent_conversation(user_id, conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
