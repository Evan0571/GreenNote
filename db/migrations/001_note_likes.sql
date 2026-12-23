-- MySQL 8. Pause like writers and drain the previous consumers before running this once.
-- See docs/like-migration.md for preflight checks, deployment order and rollback.
-- Reuse equivalent unique indexes regardless of name or column order.
SET @add_key = IF(EXISTS(
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 't_note_like' AND non_unique = 0
    GROUP BY index_name HAVING GROUP_CONCAT(column_name ORDER BY column_name) = 'note_id,user_id'
), 'SELECT 1', 'ALTER TABLE t_note_like ADD UNIQUE KEY uq_gn_like_pair (user_id, note_id)');
PREPARE gn_key FROM @add_key;
EXECUTE gn_key;
DEALLOCATE PREPARE gn_key;

SET @add_key = IF(EXISTS(
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 't_note_count' AND non_unique = 0
    GROUP BY index_name HAVING GROUP_CONCAT(column_name) = 'note_id'
), 'SELECT 1', 'ALTER TABLE t_note_count ADD UNIQUE KEY uq_gn_note_count (note_id)');
PREPARE gn_key FROM @add_key;
EXECUTE gn_key;
DEALLOCATE PREPARE gn_key;

SET @add_key = IF(EXISTS(
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 't_user_count' AND non_unique = 0
    GROUP BY index_name HAVING GROUP_CONCAT(column_name) = 'user_id'
), 'SELECT 1', 'ALTER TABLE t_user_count ADD UNIQUE KEY uq_gn_user_count (user_id)');
PREPARE gn_key FROM @add_key;
EXECUTE gn_key;
DEALLOCATE PREPARE gn_key;

ALTER TABLE t_note_like
    ADD COLUMN note_creator_id BIGINT NULL,
    ADD COLUMN like_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN counted_status TINYINT NOT NULL DEFAULT 0,
    ADD COLUMN count_pending TINYINT NOT NULL DEFAULT 0,
    ADD INDEX idx_gn_pending_likes (count_pending, id);

-- Existing totals already include these relations. Do not enqueue them again.
UPDATE t_note_like SET counted_status = 1 WHERE status = 1;
