package com.evan.greennote.note.biz.service;

import com.evan.framework.common.exception.BizException;
import com.evan.framework.common.util.JsonUtils;
import com.evan.greennote.note.biz.constant.RedisKeyConstants;
import com.evan.greennote.note.biz.domain.mapper.NoteLikeCommandMapper;
import com.evan.greennote.note.biz.enums.ResponseCodeEnum;
import com.evan.greennote.note.biz.model.dto.LikeUnlikeNoteMqDTO;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.messaging.Message;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.evan.greennote.note.biz.enums.LikeUnlikeNoteTypeEnum.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NoteLikeServiceTest {
    private final RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
    private final RocketMQTemplate broker = mock(RocketMQTemplate.class);
    private final List<Message<?>> attempts = new CopyOnWriteArrayList<>();
    private JdbcTemplate db;
    private NoteLikeService service;
    private boolean brokerDown;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(source);
        db.execute("""
                CREATE TABLE t_note_like (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id BIGINT, note_id BIGINT, status TINYINT,
                    create_time TIMESTAMP, note_creator_id BIGINT, like_version BIGINT DEFAULT 0,
                    count_pending TINYINT DEFAULT 0, UNIQUE(user_id, note_id))
                """);
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(source);
        var factory = bean.getObject();
        factory.getConfiguration().addMapper(NoteLikeCommandMapper.class);
        var commands = new SqlSessionTemplate(factory).getMapper(NoteLikeCommandMapper.class);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        service = new NoteLikeService(commands, tx, redis, broker);
        when(broker.syncSendOrderly(anyString(), any(Message.class), anyString())).thenAnswer(i -> {
            attempts.add(i.getArgument(1));
            if (brokerDown) throw new IllegalStateException("broker unavailable");
            var sent = new SendResult();
            sent.setSendStatus(SendStatus.SEND_OK);
            return sent;
        });
    }

    @Test
    void repeatedRequestsKeepApiErrorsAndRelikeHasANewVersion() {
        var missing = assertThrows(BizException.class, () -> service.change(1, 2, 19, UNLIKE));
        assertEquals(ResponseCodeEnum.NOTE_NOT_LIKED.getErrorCode(), missing.getErrorCode());
        service.change(1, 2, 19, LIKE);
        var duplicate = assertThrows(BizException.class, () -> service.change(1, 2, 19, LIKE));
        assertEquals(ResponseCodeEnum.NOTE_ALREADY_LIKED.getErrorCode(), duplicate.getErrorCode());
        service.change(1, 2, 19, UNLIKE);
        assertThrows(BizException.class, () -> service.change(1, 2, 19, UNLIKE));
        service.change(1, 2, 19, LIKE);
        assertEquals(List.of("1:2:1", "1:2:2", "1:2:3"),
                attempts.stream().map(m -> m.getHeaders().get(RocketMQHeaders.KEYS)).toList());
        assertEquals(1, db.queryForObject("SELECT status FROM t_note_like", Integer.class));
        verify(redis, times(3)).delete(List.of(RedisKeyConstants.buildRBitmapUserNoteLikeListKey(1L), RedisKeyConstants.buildLikeFillKey(1L),
                RedisKeyConstants.buildUserNoteLikeZSetKey(1L)));
    }

    @Test
    void concurrentFirstLikesOnlyCommitOnce() throws Exception {
        var pool = Executors.newFixedThreadPool(6);
        try {
            var calls = new java.util.ArrayList<java.util.concurrent.Callable<Boolean>>();
            for (int i = 0; i < 12; i++) {
                calls.add(() -> {
                    try {
                        service.change(1, 2, 19, LIKE);
                        return true;
                    } catch (BizException duplicate) {
                        assertEquals(ResponseCodeEnum.NOTE_ALREADY_LIKED.getErrorCode(), duplicate.getErrorCode());
                        return false;
                    }
                });
            }
            int successes = 0;
            for (var task : pool.invokeAll(calls)) if (task.get(10, TimeUnit.SECONDS)) successes++;
            assertEquals(1, successes);
            assertEquals(1, attempts.size());
            assertEquals(1, db.queryForObject("SELECT like_version FROM t_note_like", Integer.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retriesUseCommittedIdentityAndStopAfterCompletion() {
        brokerDown = true;
        service.change(1, 2, 19, LIKE);
        assertEquals(1, db.queryForObject("SELECT count_pending FROM t_note_like", Integer.class));
        brokerDown = false;
        service.retryPending();
        assertEquals(2, attempts.size());
        for (var attempt : attempts) {
            assertEquals("1:2:1", attempt.getHeaders().get(RocketMQHeaders.KEYS));
            var event = JsonUtils.parseObject((String) attempt.getPayload(), LikeUnlikeNoteMqDTO.class);
            assertEquals(1L, event.getVersion());
            assertEquals(19L, event.getNoteCreatorId());
            assertEquals(1, event.getType());
        }
        db.update("UPDATE t_note_like SET count_pending = 0");
        service.retryPending();
        assertEquals(2, attempts.size());
    }

    @Test
    void failedTransactionPublishesNothing() {
        db.execute("ALTER TABLE t_note_like ADD CHECK (status = 0)");
        assertThrows(DataAccessException.class, () -> service.change(1, 2, 19, LIKE));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM t_note_like", Integer.class));
        verifyNoInteractions(redis, broker);
    }
}
