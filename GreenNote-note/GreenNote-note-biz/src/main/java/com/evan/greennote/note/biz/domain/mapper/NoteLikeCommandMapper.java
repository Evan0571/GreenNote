package com.evan.greennote.note.biz.domain.mapper;

import com.evan.greennote.note.biz.model.dto.LikeUnlikeNoteMqDTO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

public interface NoteLikeCommandMapper {
    // The unique (user_id, note_id) key also serializes two concurrent first likes.
    @Insert("""
            INSERT INTO t_note_like (user_id, note_id, status, create_time)
            VALUES (#{userId}, #{noteId}, 0, #{now})
            ON DUPLICATE KEY UPDATE id = id
            """)
    void ensureRow(@Param("userId") long userId, @Param("noteId") long noteId,
                   @Param("now") LocalDateTime now);

    @Update("""
            UPDATE t_note_like SET status = #{type}, create_time = #{createTime},
                note_creator_id = #{noteCreatorId}, like_version = like_version + 1, count_pending = 1
            WHERE user_id = #{userId} AND note_id = #{noteId} AND status <> #{type}
            """)
    int changeState(LikeUnlikeNoteMqDTO event);

    @Select("SELECT like_version FROM t_note_like WHERE user_id = #{userId} AND note_id = #{noteId}")
    long version(@Param("userId") long userId, @Param("noteId") long noteId);

    @Select("""
            SELECT id, user_id AS userId, note_id AS noteId, status AS type, create_time AS createTime,
                   note_creator_id AS noteCreatorId, like_version AS version
            FROM t_note_like WHERE count_pending = 1 AND id > #{cursor}
            ORDER BY id LIMIT 100
            """)
    List<PendingLike> pending(@Param("cursor") long cursor);

    class PendingLike extends LikeUnlikeNoteMqDTO {
        @com.fasterxml.jackson.annotation.JsonIgnore
        public long id;
    }
}
