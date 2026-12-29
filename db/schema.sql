-- MySQL 8.0 schema for ZhiGuang authentication service

CREATE TABLE IF NOT EXISTS users (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    phone VARCHAR(32) NULL,
    email VARCHAR(128) NULL,
    password_hash VARCHAR(128) NULL,
    nickname VARCHAR(64) NOT NULL,
    avatar TEXT NULL,
    bio VARCHAR(512) NULL,
    zg_id VARCHAR(64) NULL,
    gender VARCHAR(16) NULL,
    birthday DATE NULL,
    school VARCHAR(128) NULL,
    tags_json JSON NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_phone (phone),
    UNIQUE KEY uk_users_email (email),
    UNIQUE KEY uk_users_zg_id (zg_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS login_logs (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id BIGINT UNSIGNED NULL,
    identifier VARCHAR(128) NOT NULL,
    channel VARCHAR(32) NOT NULL,
    ip VARCHAR(45) NULL,
    user_agent VARCHAR(512) NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY ix_login_logs_user_created_at (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 知文（KnowPost）主表
-- 说明：
-- - id 使用雪花算法在业务层生成（非自增）；
-- - tags、img_urls 使用 JSON 存储，兼容多标签/多图片；
-- - content 存储在 OSS，仅记录 URL 与校验信息；
-- - 一期类型仅 image_text，可扩展；
-- - 状态包含草稿/审核中/已发布，预留 rejected/deleted；
CREATE TABLE IF NOT EXISTS know_posts (
    id BIGINT UNSIGNED NOT NULL,
    tag_id BIGINT UNSIGNED NULL COMMENT '主分类/内容分类ID',
    tags JSON NULL COMMENT '标签名数组，例如 ["java","编程"]',
    title VARCHAR(256) NULL,
    description VARCHAR(50) NULL COMMENT '摘要/描述，最多50字',
    content_url TEXT NULL COMMENT '正文存储于OSS的访问URL或签名URL',
    content_object_key VARCHAR(512) NULL COMMENT 'OSS对象Key',
    content_etag VARCHAR(128) NULL COMMENT 'OSS ETag（用于校验）',
    content_size BIGINT UNSIGNED NULL COMMENT '正文字节大小',
    content_sha256 CHAR(64) NULL COMMENT '正文SHA-256哈希（hex）',
    creator_id BIGINT UNSIGNED NOT NULL,
    is_top TINYINT(1) NOT NULL DEFAULT 0,
    type VARCHAR(32) NOT NULL DEFAULT 'image_text',
    visible VARCHAR(32) NOT NULL DEFAULT 'public',
    img_urls JSON NULL COMMENT '图片URL数组或对象数组',
    video_url TEXT NULL COMMENT '视频URL（一期不使用）',
    status VARCHAR(16) NOT NULL DEFAULT 'draft',
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    publish_time TIMESTAMP NULL DEFAULT NULL,
    PRIMARY KEY (id),
    KEY ix_know_posts_creator_ct (creator_id, create_time),
    KEY ix_know_posts_status_ct (status, create_time),
    KEY ix_know_posts_tag_ct (tag_id, create_time),
    KEY ix_know_posts_top_ct (is_top, create_time),
    KEY ix_know_posts_creator_status_pub (creator_id, status, publish_time),
    CONSTRAINT fk_know_posts_creator FOREIGN KEY (creator_id) REFERENCES users(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 知文顶层评论；时间和 ID 用于稳定的 newest-first 游标分页。
CREATE TABLE IF NOT EXISTS know_post_comments (
    id BIGINT UNSIGNED NOT NULL,
    post_id BIGINT UNSIGNED NOT NULL,
    author_id BIGINT UNSIGNED NOT NULL,
    content VARCHAR(500) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY ix_know_post_comments_post_created_id (post_id, created_at, id),
    CONSTRAINT fk_know_post_comments_post FOREIGN KEY (post_id) REFERENCES know_posts(id),
    CONSTRAINT fk_know_post_comments_author FOREIGN KEY (author_id) REFERENCES users(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS outbox (
    id BIGINT UNSIGNED NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id BIGINT UNSIGNED NULL,
    type VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY ix_outbox_agg (aggregate_type, aggregate_id),
    KEY ix_outbox_ct (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Agent 运行状态及可恢复检查点。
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

CREATE TABLE IF NOT EXISTS agent_run (
    user_id BIGINT UNSIGNED NOT NULL,
    run_id CHAR(36) NOT NULL,
    conversation_id CHAR(36) NULL,
    new_topic TINYINT(1) NOT NULL DEFAULT 0,
    trigger_source VARCHAR(24) NOT NULL DEFAULT 'USER_CHAT',
    status VARCHAR(32) NOT NULL,
    message TEXT NOT NULL,
    checkpoint_json JSON NOT NULL,
    decision_count INT UNSIGNED NOT NULL,
    answer MEDIUMTEXT NULL,
    execution_mode VARCHAR(8) NOT NULL DEFAULT 'SYNC',
    error_message TEXT NULL,
    version BIGINT UNSIGNED NOT NULL DEFAULT 0,
    lease_owner VARCHAR(64) NULL,
    lease_until DATETIME(3) NULL,
    fence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    recovery_count INT UNSIGNED NOT NULL DEFAULT 0,
    resume_mode VARCHAR(16) NOT NULL DEFAULT 'RUN',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (user_id, run_id),
    UNIQUE KEY uk_agent_run_user_conv_run (user_id, conversation_id, run_id),
    KEY ix_agent_run_conversation (user_id, conversation_id, created_at),
    CONSTRAINT fk_agent_run_conversation FOREIGN KEY (user_id, conversation_id) REFERENCES agent_conversation(user_id, conversation_id),
    KEY ix_agent_run_queue (execution_mode, status, created_at),
    KEY ix_agent_run_lease (execution_mode, status, lease_until, recovery_count)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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

CREATE TABLE IF NOT EXISTS agent_task (
    task_id CHAR(36) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    run_id CHAR(36) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    input_json JSON NOT NULL,
    status VARCHAR(16) NOT NULL,
    deadline_at DATETIME(3) NOT NULL,
    lease_owner VARCHAR(64) NULL,
    lease_until DATETIME(3) NULL,
    fence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    attempts INT UNSIGNED NOT NULL DEFAULT 0,
    available_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    result_json JSON NULL,
    error_message TEXT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (task_id),
    KEY ix_agent_task_queue (status, available_at, task_id),
    KEY ix_agent_task_lease (status, lease_until, task_id),
    KEY ix_agent_task_run (user_id, run_id, created_at),
    KEY ix_agent_task_deadline (status, deadline_at, task_id),
    CONSTRAINT fk_agent_task_run FOREIGN KEY (user_id, run_id)
        REFERENCES agent_run(user_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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

CREATE TABLE IF NOT EXISTS agent_guidance (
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

CREATE TABLE IF NOT EXISTS following (
    id BIGINT UNSIGNED NOT NULL,
    from_user_id BIGINT UNSIGNED NOT NULL,
    to_user_id BIGINT UNSIGNED NOT NULL,
    rel_status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_from_to (from_user_id, to_user_id),
    KEY idx_from_created (from_user_id, created_at, to_user_id, rel_status),
    KEY idx_to (to_user_id, from_user_id, rel_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS follower (
    id BIGINT UNSIGNED NOT NULL,
    to_user_id BIGINT UNSIGNED NOT NULL,
    from_user_id BIGINT UNSIGNED NOT NULL,
    rel_status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_to_from (to_user_id, from_user_id),
    KEY idx_to_created (to_user_id, created_at, from_user_id, rel_status),
    KEY idx_from (from_user_id, to_user_id, rel_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_memory_setting (
    user_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    authorization_version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_memory (
    memory_id CHAR(36) NOT NULL PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    scene_key VARCHAR(32) NOT NULL DEFAULT 'GLOBAL',
    memory_key VARCHAR(64) NULL,
    single_value TINYINT(1) NOT NULL DEFAULT 0,
    active_slot_key VARCHAR(128) GENERATED ALWAYS AS (
        IF(status = 'ACTIVE' AND single_value = 1 AND memory_key IS NOT NULL,
           CONCAT(scene_key, '|', memory_key), NULL)
    ) STORED,
    category VARCHAR(32) NOT NULL,
    content VARCHAR(500) NOT NULL,
    normalized_key CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    version INT UNSIGNED NOT NULL DEFAULT 1,
    event_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    supersedes_id CHAR(36) NULL,
    source_type VARCHAR(16) NOT NULL DEFAULT 'AUTO',
    source_conversation_id CHAR(36) NULL,
    source_run_id CHAR(36) NULL,
    source_resources_json JSON NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_agent_memory_active_slot (user_id, active_slot_key),
    KEY ix_agent_memory_user_status (user_id, status, updated_at, memory_id),
    KEY ix_agent_memory_user_key (user_id, scene_key, normalized_key),
    KEY ix_agent_memory_user_slot (user_id, scene_key, memory_key, status),
    KEY ix_agent_memory_supersedes (user_id, supersedes_id),
    KEY ix_agent_memory_source_run (user_id, source_run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_memory_job (
    user_id BIGINT UNSIGNED NOT NULL,
    run_id CHAR(36) NOT NULL,
    conversation_id CHAR(36) NULL,
    authorization_version BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    lease_owner VARCHAR(64) NULL,
    lease_until DATETIME(3) NULL,
    fence BIGINT UNSIGNED NOT NULL DEFAULT 0,
    attempts INT UNSIGNED NOT NULL DEFAULT 0,
    available_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    error_message VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (user_id, run_id),
    KEY ix_agent_memory_job_queue (status, available_at, created_at),
    KEY ix_agent_memory_job_lease (status, lease_until),
    CONSTRAINT fk_agent_memory_job_run FOREIGN KEY (user_id, run_id) REFERENCES agent_run(user_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
