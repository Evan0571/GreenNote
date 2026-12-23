package com.evan.greennote.count.biz.domain.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface LikeProjectionMapper {
    @Data
    class State {
        private long creatorId;
        private long version;
        private int status;
        private int countedStatus;
    }

    @Select("""
            SELECT note_creator_id AS creatorId, like_version AS version, status,
                   counted_status AS countedStatus
            FROM t_note_like
            WHERE user_id = #{userId} AND note_id = #{noteId} AND count_pending = 1
            FOR UPDATE
            """)
    State lockPending(@Param("userId") long userId, @Param("noteId") long noteId);

    @Update("""
            UPDATE t_note_like SET counted_status = status
            WHERE user_id = #{userId} AND note_id = #{noteId}
            """)
    int recordContribution(@Param("userId") long userId, @Param("noteId") long noteId);

    @Update("""
            UPDATE t_note_like SET count_pending = 0
            WHERE user_id = #{userId} AND note_id = #{noteId}
              AND like_version = #{version} AND counted_status = status AND count_pending = 1
            """)
    int finish(@Param("userId") long userId, @Param("noteId") long noteId, @Param("version") long version);
}
