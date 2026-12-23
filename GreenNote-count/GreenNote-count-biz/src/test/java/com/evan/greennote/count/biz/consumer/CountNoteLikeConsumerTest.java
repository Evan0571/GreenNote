package com.evan.greennote.count.biz.consumer;

import com.evan.framework.common.util.JsonUtils;
import com.evan.greennote.count.biz.domain.mapper.LikeProjectionMapper;
import com.evan.greennote.count.biz.domain.mapper.NoteCountDOMapper;
import com.evan.greennote.count.biz.domain.mapper.UserCountDOMapper;
import com.evan.greennote.count.biz.model.dto.CountLikeUnlikeNoteMqDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CountNoteLikeConsumerTest {
    private final RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
    private final HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
    private JdbcTemplate db;
    private SqlSessionTemplate session;
    private TransactionTemplate tx;
    private CountNoteLikeConsumer consumer;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(source);
        db.execute("""
                CREATE TABLE t_note_like (
                    user_id BIGINT, note_id BIGINT, note_creator_id BIGINT, status TINYINT,
                    counted_status TINYINT DEFAULT 0, like_version BIGINT, count_pending TINYINT,
                    PRIMARY KEY(user_id, note_id))
                """);
        db.execute("CREATE TABLE t_note_count (note_id BIGINT PRIMARY KEY, like_total BIGINT)");
        db.execute("CREATE TABLE t_user_count (user_id BIGINT PRIMARY KEY, like_total BIGINT)");
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(source);
        bean.setMapperLocations(new ClassPathResource("mapper/NoteCountDOMapper.xml"),
                new ClassPathResource("mapper/UserCountDOMapper.xml"));
        var factory = bean.getObject();
        factory.getConfiguration().addMapper(LikeProjectionMapper.class);
        session = new SqlSessionTemplate(factory);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        when(redis.opsForHash()).thenReturn(hashes);
        consumer = newConsumer();
    }

    private CountNoteLikeConsumer newConsumer() {
        return new CountNoteLikeConsumer(session.getMapper(LikeProjectionMapper.class),
                session.getMapper(NoteCountDOMapper.class), session.getMapper(UserCountDOMapper.class), tx, redis);
    }

    // Simulate the durable request boundary. Redeliveries never change the committed row.
    private String commit(long user, long note, int status, long version) {
        int updated = db.update("""
                UPDATE t_note_like SET status = ?, like_version = ?, count_pending = 1
                WHERE user_id = ? AND note_id = ? AND like_version < ?
                """, status, version, user, note, version);
        if (updated == 0 && value("SELECT COUNT(*) FROM t_note_like WHERE user_id=? AND note_id=?", user, note) == 0) {
            db.update("INSERT INTO t_note_like VALUES (?,?,19,?,0,?,1)", user, note, status, version);
        }
        return JsonUtils.toJsonString(CountLikeUnlikeNoteMqDTO.builder().userId(user).noteId(note)
                .version(version).type(status).noteCreatorId(19L).build());
    }

    private int value(String sql, Object... params) {
        return db.queryForObject(sql, Integer.class, params);
    }

    private void assertTotals(int expected) {
        assertEquals(expected, value("SELECT COALESCE(SUM(like_total),0) FROM t_note_count"));
        assertEquals(expected, value("SELECT COALESCE(SUM(like_total),0) FROM t_user_count WHERE user_id=19"));
        assertEquals(expected, value("SELECT COALESCE(SUM(status),0) FROM t_note_like"));
        assertEquals(0, value("SELECT COUNT(*) FROM t_note_like WHERE count_pending<>0 OR status<>counted_status"));
    }

    @ParameterizedTest(name = "{0} yields {1} likes")
    @CsvSource({"A,1", "AB,0", "ABC,1", "AD,2", "AA,1", "A/A,1", "ABA,0", "AC,1",
            "ABB,0", "AB/A,0", "ABC/BA,1"})
    void handlesRepeatedAndReorderedDeliveries(String history, int total) {
        for (String batch : history.split("/")) {
            var messages = new ArrayList<String>();
            for (char action : batch.toCharArray()) {
                messages.add(switch (action) {
                    case 'A' -> commit(1, 1, 1, 1);
                    case 'B' -> commit(1, 1, 0, 2);
                    case 'C' -> commit(1, 1, 1, 3);
                    case 'D' -> commit(2, 1, 1, 1);
                    default -> throw new IllegalArgumentException(history);
                });
            }
            messages.forEach(consumer::onMessage);
            assertEquals(0, value("SELECT COUNT(*) FROM t_note_like WHERE status <> counted_status"));
            consumer = newConsumer();
        }
        assertTotals(total);
        assertEquals(history.contains("D") ? 1 : 0, value("SELECT COUNT(*) FROM t_note_like WHERE user_id=2 AND status=1"));
    }

    @Test
    void earlierDeliveryCannotOverrideNewerStateOrRepeatBusinessWrites() {
        var like = commit(1, 1, 1, 1);
        consumer.onMessage(like);
        assertTotals(1);
        var unlike = commit(1, 1, 0, 2);
        consumer.onMessage(like);
        assertEquals(1, value("SELECT count_pending FROM t_note_like"));
        consumer.onMessage(unlike);
        assertTotals(0);
        newConsumer().onMessage(like);
        newConsumer().onMessage(unlike);
        assertTotals(0);
        verify(hashes, times(2)).delete("count:note:1", "LikeTotal");
        verify(hashes, times(2)).delete("count:user:19", "LikeTotal");
    }

    @Test
    void countAndMarkerRollBackTogetherWhenSecondWriteFails() {
        var like = commit(1, 1, 1, 1);
        db.execute("ALTER TABLE t_user_count ADD CONSTRAINT fail_write CHECK (like_total = 0)");
        assertThrows(DataAccessException.class, () -> consumer.onMessage(like));
        assertEquals(0, value("SELECT COUNT(*) FROM t_note_count"));
        assertEquals(0, value("SELECT counted_status FROM t_note_like"));
        verifyNoInteractions(hashes);
        db.execute("ALTER TABLE t_user_count DROP CONSTRAINT fail_write");
        newConsumer().onMessage(like);
        assertTotals(1);
    }

    @Test
    void crashBetweenCommitAndEvictionDoesNotReapplyDelta() {
        var like = commit(1, 1, 1, 1);
        when(hashes.delete("count:user:19", "LikeTotal"))
                .thenThrow(new IllegalStateException("Redis offline")).thenReturn(1L);
        assertThrows(IllegalStateException.class, () -> consumer.onMessage(like));
        assertEquals(1, value("SELECT counted_status FROM t_note_like"));
        assertEquals(1, value("SELECT count_pending FROM t_note_like"));
        newConsumer().onMessage(like);
        assertTotals(1);
        verify(hashes, times(2)).delete("count:user:19", "LikeTotal");
    }

    @Test
    void completionCannotClearAChangeMadeDuringEviction() {
        var like = commit(1, 1, 1, 1);
        var next = new ArrayList<String>();
        when(hashes.delete("count:note:1", "LikeTotal")).thenAnswer(i -> {
            if (next.isEmpty()) next.add(commit(1, 1, 0, 2));
            return 1L;
        });
        consumer.onMessage(like);
        assertEquals(1, value("SELECT count_pending FROM t_note_like"));
        consumer.onMessage(next.get(0));
        assertTotals(0);
    }

    @Test
    void concurrentUsersAndDuplicateWorkersShareCountsAcrossNotes() throws Exception {
        var calls = new ArrayList<Callable<Void>>();
        for (int user = 1; user <= 12; user++) {
            String body = commit(user, user % 2 + 1, 1, 1);
            for (int copy = 0; copy < 3; copy++) {
                calls.add(() -> { consumer.onMessage(body); return null; });
            }
        }
        var pool = Executors.newFixedThreadPool(6);
        try {
            for (var task : pool.invokeAll(calls)) task.get();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(6, value("SELECT like_total FROM t_note_count WHERE note_id=1"));
        assertEquals(6, value("SELECT like_total FROM t_note_count WHERE note_id=2"));
        assertTotals(12);
    }

    @Test
    void legacyBodyCanOnlyRefreshTheCommittedState() {
        commit(1, 1, 1, 1);
        consumer.onMessage("{\"userId\":1,\"noteId\":1,\"type\":0,\"noteCreatorId\":999}");
        assertTotals(1);
        assertThrows(IllegalArgumentException.class, () -> consumer.onMessage("{}"));
    }
}
