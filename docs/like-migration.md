# Upgrading the like pipeline

[Setup](local-development.md) · [How counting works](architecture.md#processing-a-like)

The note, count, and data alignment services share one MySQL 8 schema. [Migration 001](../db/migrations/001_note_likes.sql) extends an existing installation. It assumes InnoDB tables with an auto-increment `t_note_like.id`, non-null user and note IDs, and one row per user and note pair. Apply it once, before starting these service versions together.

## Preflight

1. Back up the schema and data. Save `SHOW CREATE TABLE` for `t_note_like`, `t_note_count` and `t_user_count`. MySQL DDL commits independently.
2. Pause like and unlike requests and scheduled recounts. Drain both old consumers of `LikeUnlikeTopic`, their buffers, the downstream `CountNoteLike2DBTopic` and any retries. Resolve outstanding failed messages before stopping the old services.
3. Check for duplicates, invalid states and discrepancies. The following queries should return no rows. Resolve differences against the source data before proceeding.

```sql
SELECT user_id, note_id FROM t_note_like GROUP BY user_id, note_id HAVING COUNT(*) > 1;
SELECT note_id FROM t_note_count GROUP BY note_id HAVING COUNT(*) > 1;
SELECT user_id FROM t_user_count GROUP BY user_id HAVING COUNT(*) > 1;
SELECT id FROM t_note_like WHERE status IS NULL OR status NOT IN (0, 1);

SELECT note_id FROM (
    SELECT note_id, COUNT(*) AS delta FROM t_note_like WHERE status = 1 GROUP BY note_id
    UNION ALL
    SELECT note_id, -CAST(like_total AS SIGNED) FROM t_note_count
) AS per_note GROUP BY note_id HAVING SUM(delta) <> 0;

SELECT creator_id FROM (
    SELECT n.creator_id, COUNT(*) AS delta FROM t_note_like l
    JOIN t_note n ON n.id = l.note_id WHERE l.status = 1 GROUP BY n.creator_id
    UNION ALL
    SELECT user_id, -CAST(like_total AS SIGNED) FROM t_user_count
) AS per_author GROUP BY creator_id HAVING SUM(delta) <> 0;
```

## Deploy

Run the migration against the selected development schema. It adds missing unique indexes and initializes `counted_status` from the existing like state. Historical likes start at version zero with no pending work. New transitions record the creator ID.

```bash
mysql -u "$GN_DB_USERNAME" -p greennote < db/migrations/001_note_likes.sql
```

Start the new count consumer, then the note and data alignment services. Restart all note instances to retire local cache entries. The new Redis prefixes isolate old note details and like bitmaps. Existing keys expire normally.

The HTTP request bodies and `LikeUnlikeTopic` stay the same. New messages add `version`. An unversioned message can only trigger a refresh of a pending database row. Old standalone counter deltas have no version. Keep the previous consumers offline once the new writers start.

Try one like, unlike, and re-like on a test note. After processing, check the row and both totals. The following query should return no rows after traffic stops and the queue drains.

```sql
SELECT user_id, note_id, like_version FROM t_note_like
WHERE count_pending = 1 OR status <> counted_status;
```

## Roll back

Pause writes and recounts again. Wait for the pending query to return no rows, drain the topic, verify both totals and stop the new services. Preserve the backup and any newer data. Run [the rollback script](../db/migrations/001_note_likes.rollback.sql) before restarting the previous service versions. It removes the four new fields and the pending index. It retains unique indexes needed for upserts. Compare to the saved table definitions if restoring the exact index set.

If the migration stopped partway through, inspect the table definitions first. Apply only the remaining steps appropriate to that schema. Never run the column rollback while pending changes still need the stored versions.
