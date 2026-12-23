package com.evan.greennote.note.biz.service;

import com.evan.framework.common.exception.BizException;
import com.evan.framework.common.util.JsonUtils;
import com.evan.greennote.note.biz.constant.MQConstants;
import com.evan.greennote.note.biz.constant.RedisKeyConstants;
import com.evan.greennote.note.biz.domain.mapper.NoteLikeCommandMapper;
import com.evan.greennote.note.biz.enums.LikeUnlikeNoteTypeEnum;
import com.evan.greennote.note.biz.enums.ResponseCodeEnum;
import com.evan.greennote.note.biz.model.dto.LikeUnlikeNoteMqDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class NoteLikeService {
    private final NoteLikeCommandMapper commands;
    private final TransactionTemplate transactions;
    private final RedisTemplate<String, Object> redisTemplate;
    private final RocketMQTemplate rocketMQTemplate;
    private long cursor;

    public void change(long userId, long noteId, long creatorId, LikeUnlikeNoteTypeEnum action) {
        var event = LikeUnlikeNoteMqDTO.builder().userId(userId).noteId(noteId).noteCreatorId(creatorId)
                .type(action.getCode()).createTime(LocalDateTime.now()).build();

        transactions.executeWithoutResult(tx -> {
            if (action == LikeUnlikeNoteTypeEnum.LIKE) {
                commands.ensureRow(userId, noteId, event.getCreateTime());
            }
            if (commands.changeState(event) == 0) {
                throw new BizException(action == LikeUnlikeNoteTypeEnum.LIKE
                        ? ResponseCodeEnum.NOTE_ALREADY_LIKED : ResponseCodeEnum.NOTE_NOT_LIKED);
            }
            event.setVersion(commands.version(userId, noteId));
        });
        publish(event);
    }

    // A committed row stays pending until the count consumer finishes. Walk past stuck rows.
    @Scheduled(fixedDelayString = "${greennote.likes.retry-ms:30000}")
    public void retryPending() {
        var batch = commands.pending(cursor);
        for (var row : batch) {
            publish(row);
            cursor = row.id;
        }
        if (batch.size() < 100) {
            cursor = 0;
        }
    }

    private void publish(LikeUnlikeNoteMqDTO event) {
        Long userId = event.getUserId();
        String key = userId + ":" + event.getNoteId() + ":" + event.getVersion();
        try {
            // An older retry can safely evict newer cached data. It must never set an old bit.
            redisTemplate.delete(List.of(RedisKeyConstants.buildRBitmapUserNoteLikeListKey(userId), RedisKeyConstants.buildLikeFillKey(userId),
                    RedisKeyConstants.buildUserNoteLikeZSetKey(userId)));
            String tag = event.getType().equals(LikeUnlikeNoteTypeEnum.LIKE.getCode())
                    ? MQConstants.TAG_LIKE : MQConstants.TAG_UNLIKE;
            var message = MessageBuilder.withPayload(JsonUtils.toJsonString(event))
                    .setHeader(RocketMQHeaders.KEYS, key).build();
            var result = rocketMQTemplate.syncSendOrderly(MQConstants.TOPIC_LIKE_OR_UNLIKE + ":" + tag,
                    message, userId.toString());
            if (result.getSendStatus() != SendStatus.SEND_OK) {
                log.warn("Like {} remains pending after {}", key, result.getSendStatus());
            }
        } catch (RuntimeException failure) {
            log.warn("Like {} committed. Scheduled delivery will retry", key, failure);
        }
    }
}
