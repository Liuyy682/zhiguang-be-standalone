-- 在目标数据库执行，可重复执行。
-- 为 agent_memory 增加场景键、受控槽位、单值生成列唯一约束、事件时间、替换链与来源类型。

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'scene_key'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD COLUMN scene_key VARCHAR(32) NOT NULL DEFAULT ''GLOBAL'' AFTER user_id');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'memory_key'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD COLUMN memory_key VARCHAR(64) NULL AFTER scene_key');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'single_value'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD COLUMN single_value TINYINT(1) NOT NULL DEFAULT 0 AFTER memory_key');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'active_slot_key'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD COLUMN active_slot_key VARCHAR(128) GENERATED ALWAYS AS (IF(status = ''ACTIVE'' AND single_value = 1 AND memory_key IS NOT NULL, CONCAT(scene_key, ''|'', memory_key), NULL)) STORED AFTER single_value');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @need_backfill_event_time = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'event_time'
), 0, 1);
SET @ddl = IF(@need_backfill_event_time = 0,
    'SELECT 1',
    'ALTER TABLE agent_memory ADD COLUMN event_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) AFTER version');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
SET @ddl = IF(@need_backfill_event_time = 1,
    'UPDATE agent_memory SET event_time = updated_at',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'supersedes_id'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD COLUMN supersedes_id CHAR(36) NULL AFTER event_time');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @need_backfill_source_type = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND COLUMN_NAME = 'source_type'
), 0, 1);
SET @ddl = IF(@need_backfill_source_type = 0,
    'SELECT 1',
    'ALTER TABLE agent_memory ADD COLUMN source_type VARCHAR(16) NOT NULL DEFAULT ''AUTO'' AFTER supersedes_id');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
SET @ddl = IF(@need_backfill_source_type = 1,
    'UPDATE agent_memory SET source_type = ''MANUAL'' WHERE source_run_id IS NULL',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND INDEX_NAME = 'uk_agent_memory_active_slot'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD UNIQUE KEY uk_agent_memory_active_slot (user_id, active_slot_key)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND INDEX_NAME = 'ix_agent_memory_user_scene_key'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD KEY ix_agent_memory_user_scene_key (user_id, scene_key, normalized_key)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND INDEX_NAME = 'ix_agent_memory_user_slot'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD KEY ix_agent_memory_user_slot (user_id, scene_key, memory_key, status)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_memory' AND INDEX_NAME = 'ix_agent_memory_supersedes'
), 'SELECT 1', 'ALTER TABLE agent_memory ADD KEY ix_agent_memory_supersedes (user_id, supersedes_id)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
