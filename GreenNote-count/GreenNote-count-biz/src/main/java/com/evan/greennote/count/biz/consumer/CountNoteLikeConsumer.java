package com.evan.greennote.count.biz.consumer;

import com.evan.framework.common.util.JsonUtils;
import com.evan.greennote.count.biz.constants.MQConstants;
import com.evan.greennote.count.biz.constants.RedisKeyConstants;
import com.evan.greennote.count.biz.domain.mapper.LikeProjectionMapper;
import com.evan.greennote.count.biz.domain.mapper.NoteCountDOMapper;
import com.evan.greennote.count.biz.domain.mapper.UserCountDOMapper;
import com.evan.greennote.count.biz.model.dto.CountLikeUnlikeNoteMqDTO;
import lombok.RequiredArgsConstructor;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@RequiredArgsConstructor
@RocketMQMessageListener(consumerGroup = "greennote_group_" + MQConstants.TOPIC_LIKE_OR_UNLIKE,
        topic = MQConstants.TOPIC_LIKE_OR_UNLIKE)
public class CountNoteLikeConsumer implements RocketMQListener<String> {
    private final LikeProjectionMapper projection;
    private final NoteCountDOMapper notes;
    private final UserCountDOMapper users;
    private final TransactionTemplate transactions;
    private final RedisTemplate<String, Object> redisTemplate;

    @Override
    public void onMessage(String body) {
        var event = JsonUtils.parseObject(body, CountLikeUnlikeNoteMqDTO.class);
        if (event == null || event.getUserId() == null || event.getNoteId() == null) {
            throw new IllegalArgumentException("Missing like identity");
        }
        long userId = event.getUserId();
        long noteId = event.getNoteId();
        var applied = transactions.execute(tx -> {
            var row = projection.lockPending(userId, noteId);
            if (row == null || (event.getVersion() != null && event.getVersion() < row.getVersion())) {
                return null;
            }
            if (event.getVersion() != null && event.getVersion() > row.getVersion()) {
                throw new IllegalStateException("Like version is ahead of the committed row");
            }
            // A message requests a refresh. Only the locked state determines the signed delta.
            int delta = row.getStatus() - row.getCountedStatus();
            if (delta != 0) {
                notes.insertOrUpdateLikeTotalByNoteId(delta, noteId);
                users.insertOrUpdateLikeTotalByUserId(delta, row.getCreatorId());
                projection.recordContribution(userId, noteId);
            }
            return row;
        });
        if (applied == null) {
            return;
        }
        // Retrying after a failed eviction will see a zero delta. A newer write stays pending.
        var hashes = redisTemplate.opsForHash();
        hashes.delete(RedisKeyConstants.buildCountNoteKey(noteId), RedisKeyConstants.FIELD_LIKE_TOTAL);
        hashes.delete(RedisKeyConstants.buildCountUserKey(applied.getCreatorId()), RedisKeyConstants.FIELD_LIKE_TOTAL);
        projection.finish(userId, noteId, applied.getVersion());
    }
}
