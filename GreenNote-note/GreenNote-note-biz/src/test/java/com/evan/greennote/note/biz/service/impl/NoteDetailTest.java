package com.evan.greennote.note.biz.service.impl;

import com.evan.framework.biz.context.holder.LoginUserContextHolder;
import com.evan.framework.common.exception.BizException;
import com.evan.framework.common.util.JsonUtils;
import com.evan.greennote.note.biz.constant.RedisKeyConstants;
import com.evan.greennote.note.biz.domain.dataobject.NoteDO;
import com.evan.greennote.note.biz.domain.mapper.NoteDOMapper;
import com.evan.greennote.note.biz.enums.ResponseCodeEnum;
import com.evan.greennote.note.biz.model.vo.FindNoteDetailReqVO;
import com.evan.greennote.note.biz.model.vo.FindNoteDetailRspVO;
import com.evan.greennote.note.biz.rpc.UserRpcService;
import com.evan.greennote.user.dto.resp.FindUserByIdRspDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NoteDetailTest {
    private static final long NOTE = 101L;
    private static final long AUTHOR = 19L;
    @Mock NoteDOMapper notes;
    @Mock UserRpcService profiles;
    @Mock RedisTemplate<String, String> redis;
    @Mock ValueOperations<String, String> values;
    @Mock ThreadPoolTaskExecutor executor;
    @InjectMocks NoteServiceImpl service;
    private final Map<String, String> cache = new HashMap<>();
    private final NoteDO note = NoteDO.builder().id(NOTE).creatorId(AUTHOR)
            .isContentEmpty(true).visible(0).type(0).build();

    @BeforeEach
    void setUp() {
        service.deleteNoteLocalCache(NOTE);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(i -> cache.get(i.getArgument(0)));
        when(notes.selectByPrimaryKey(NOTE)).thenReturn(note);
        // Execute both CompletableFuture and cache tasks inline to make each cache hit deterministic.
        lenient().doAnswer(i -> { i.<Runnable>getArgument(0).run(); return null; })
                .when(executor).execute(any(Runnable.class));
        lenient().doAnswer(i -> { i.<Runnable>getArgument(0).run(); return null; })
                .when(executor).submit(any(Runnable.class));
        lenient().doAnswer(i -> cache.put(i.getArgument(0), i.getArgument(1)))
                .when(values).set(anyString(), anyString(), anyLong(), eq(TimeUnit.SECONDS));
    }

    @AfterEach
    void clear() {
        service.deleteNoteLocalCache(NOTE);
        LoginUserContextHolder.remove();
    }

    private FindNoteDetailRspVO read(long viewer) {
        LoginUserContextHolder.setUserId(viewer);
        return service.findNoteDetail(new FindNoteDetailReqVO(NOTE)).getData();
    }

    private void stubProfiles() {
        when(profiles.findById(anyLong())).thenAnswer(i -> {
            Long id = i.getArgument(0);
            return FindUserByIdRspDTO.builder().id(id).nickname("name-" + id).avatar("avatar-" + id).build();
        });
    }

    private void assertAuthor(FindNoteDetailRspVO detail) {
        assertEquals(AUTHOR, detail.getCreatorId());
        assertEquals("name-19", detail.getCreatorName());
        assertEquals("avatar-19", detail.getAvatar());
    }

    @Test
    void authorReadsOwnNote() {
        stubProfiles();
        assertAuthor(read(AUTHOR));
    }

    @Test
    void coldRedisAndLocalReadsAllReturnTheAuthor() {
        stubProfiles();
        var cold = read(24);
        var redisHit = read(31);
        cache.clear();
        var localHit = read(32);
        assertAll(() -> assertAuthor(cold), () -> assertAuthor(redisHit), () -> assertAuthor(localHit));
        verify(notes).selectByPrimaryKey(NOTE);
        verify(profiles).findById(AUTHOR);
        verify(values, times(2)).get(RedisKeyConstants.buildNoteDetailKey(NOTE));
    }

    @Test
    void ignoresOldViewerPopulatedEntry() {
        stubProfiles();
        cache.put("note:detail:" + NOTE, JsonUtils.toJsonString(FindNoteDetailRspVO.builder()
                .id(NOTE).visible(0).creatorId(AUTHOR).creatorName("name-24").avatar("avatar-24").build()));
        assertAuthor(read(31));
        verify(notes).selectByPrimaryKey(NOTE);
    }

    @Test
    void privateNoteChecksViewerOnAllThreePaths() {
        note.setVisible(1);
        stubProfiles();
        assertPrivate(24);
        verifyNoInteractions(profiles);
        assertAuthor(read(AUTHOR));
        assertPrivate(31);
        cache.clear();
        assertPrivate(32);
        verify(values, times(3)).get(RedisKeyConstants.buildNoteDetailKey(NOTE));
        verify(profiles).findById(AUTHOR);
    }

    private void assertPrivate(long viewer) {
        var ex = assertThrows(BizException.class, () -> read(viewer));
        assertEquals(ResponseCodeEnum.NOTE_PRIVATE.getErrorCode(), ex.getErrorCode());
    }

    @Test
    void missingMismatchedOrUnavailableProfilesNeverEnterCache() {
        when(profiles.findById(anyLong())).thenReturn(null)
                .thenReturn(FindUserByIdRspDTO.builder().id(24L).build())
                .thenThrow(new IllegalStateException("offline"));
        for (int i = 0; i < 3; i++) {
            var ex = assertThrows(BizException.class, () -> read(24));
            assertEquals(ResponseCodeEnum.SYSTEM_ERROR.getErrorCode(), ex.getErrorCode());
            assertTrue(cache.isEmpty());
        }
        verify(notes, times(3)).selectByPrimaryKey(NOTE);
    }
}
