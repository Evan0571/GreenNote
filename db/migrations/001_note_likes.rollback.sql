-- Run only with writers paused, all pending counts applied, and the old services stopped.
-- Keep the uniqueness constraints required by the original upserts.
ALTER TABLE t_note_like
    DROP INDEX idx_gn_pending_likes,
    DROP COLUMN count_pending,
    DROP COLUMN counted_status,
    DROP COLUMN like_version,
    DROP COLUMN note_creator_id;
