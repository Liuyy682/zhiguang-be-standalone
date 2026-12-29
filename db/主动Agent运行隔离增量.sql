-- 在目标数据库执行。历史运行默认归入普通对话。
SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_run' AND COLUMN_NAME = 'trigger_source'
), 'SELECT 1', 'ALTER TABLE agent_run ADD COLUMN trigger_source VARCHAR(24) NOT NULL DEFAULT ''USER_CHAT'' AFTER new_topic');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
