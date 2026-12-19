package com.example.ragagent.manage.admin.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.eval.dto.FeedbackPage;
import com.example.ragagent.manage.admin.eval.dto.FeedbackRequest;
import com.example.ragagent.manage.admin.eval.dto.FeedbackView;
import com.example.ragagent.manage.admin.eval.entity.QaFeedback;
import com.example.ragagent.manage.admin.eval.entity.QaTrace;

/** G8c/S22 单测：无 trace 幂等（3 次 1 行）、key 校验、越权、trace canonical key、分页 int。 */
class QaFeedbackServiceTest {

    private static final String SESSION = "chat-1-2";
    private static final String CLIENT_KEY = "m:chat-1-2#abcdef0123456789";

    private QaFeedbackMapper feedbackMapper;
    private QaTraceMapper traceMapper;
    private QaFeedbackService service;

    @BeforeEach
    void setUp() {
        feedbackMapper = mock(QaFeedbackMapper.class);
        traceMapper = mock(QaTraceMapper.class);
        service = new QaFeedbackService(feedbackMapper, traceMapper);
    }

    private static QaTrace trace(Long id, Long uid, String sessionId) {
        QaTrace trace = new QaTrace();
        trace.setId(id);
        trace.setUserId(uid);
        trace.setSessionId(sessionId);
        trace.setQuestion("安装步骤是什么？");
        trace.setRetrievalMode("VECTOR");
        trace.setHitCount(3);
        trace.setRerankApplied(0);
        return trace;
    }

    private static FeedbackRequest request(Long traceId, String sessionId, String clientKey,
                                           String rating, String reason) {
        return new FeedbackRequest(traceId, sessionId, clientKey, rating, reason, null);
    }

    @Test
    void noTraceIsIdempotentAcrossThreeSubmits() {
        // P1 回归：UP→DOWN→UP 必须 1 行、同一 id、最后一次评级
        AtomicReference<QaFeedback> holder = new AtomicReference<>();
        when(feedbackMapper.selectList(any())).thenAnswer(inv ->
                holder.get() == null ? List.of() : List.of(holder.get()));
        when(feedbackMapper.insert(any(QaFeedback.class))).thenAnswer(inv -> {
            QaFeedback row = inv.getArgument(0);
            row.setId(100L);
            holder.set(row);
            return 1;
        });
        when(feedbackMapper.updateById(any(QaFeedback.class))).thenAnswer(inv -> {
            holder.set(inv.getArgument(0));
            return 1;
        });
        when(feedbackMapper.selectById(100L)).thenAnswer(inv -> holder.get());

        FeedbackView first = service.submit(1L, request(null, SESSION, CLIENT_KEY, "UP", "有帮助"));
        FeedbackView second = service.submit(1L, request(null, SESSION, CLIENT_KEY, "DOWN", "信息过时"));
        FeedbackView third = service.submit(1L, request(null, SESSION, CLIENT_KEY, "UP", "有帮助"));

        verify(feedbackMapper, times(1)).insert(any(QaFeedback.class));
        verify(feedbackMapper, times(2)).updateById(any(QaFeedback.class));
        assertThat(first.id()).isEqualTo(100L);
        assertThat(second.id()).isEqualTo(100L);
        assertThat(third.id()).isEqualTo(100L);
        assertThat(third.rating()).isEqualTo("UP");
        assertThat(holder.get().getFeedbackKey()).isEqualTo(CLIENT_KEY);
        assertThat(holder.get().getClientKey()).isEqualTo(CLIENT_KEY);
    }

    @Test
    void traceSubmissionUsesCanonicalTraceKeyAndStoresClientKey() {
        when(traceMapper.selectById(9L)).thenReturn(trace(9L, 1L, SESSION));
        when(feedbackMapper.selectList(any())).thenReturn(List.of());
        when(feedbackMapper.insert(any(QaFeedback.class))).thenAnswer(inv -> {
            QaFeedback row = inv.getArgument(0);
            row.setId(101L);
            return 1;
        });
        when(feedbackMapper.selectById(any())).thenReturn(null);

        service.submit(1L, request(9L, SESSION, CLIENT_KEY, "UP", "有帮助"));

        ArgumentCaptor<QaFeedback> captor = ArgumentCaptor.forClass(QaFeedback.class);
        verify(feedbackMapper).insert(captor.capture());
        assertThat(captor.getValue().getFeedbackKey()).isEqualTo("t:9");
        assertThat(captor.getValue().getClientKey()).isEqualTo(CLIENT_KEY);
    }

    @Test
    void rejectsFeedbackOnSomeoneElsesTrace() {
        when(traceMapper.selectById(9L)).thenReturn(trace(9L, 2L, "chat-2-2"));

        assertThatThrownBy(() -> service.submit(1L,
                request(9L, "chat-2-2", "m:chat-2-2#abcdef0123456789", "UP", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(403));
        verify(feedbackMapper, never()).insert(any(QaFeedback.class));
    }

    @Test
    void clientKeyMustMatchSessionAndCannotBeForgedAcrossUsers() {
        // A 用自己的 session，但拿 B 的 clientKey → 前缀不匹配，400 且不落库
        assertThatThrownBy(() -> service.submit(1L,
                request(null, SESSION, "m:chat-2-2#abcdef0123456789", "UP", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
        verify(feedbackMapper, never()).insert(any(QaFeedback.class));
    }

    @Test
    void rejectsMissingInvalidAndTooLongClientKey() {
        // 无 trace 且无 key
        assertThatThrownBy(() -> service.submit(1L, request(null, SESSION, null, "UP", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
        // 非法字符
        assertThatThrownBy(() -> service.submit(1L,
                request(null, SESSION, "m:chat-1-2#中文hash", "UP", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
        // 超长（129）
        String tooLong = "m:chat-1-2#" + "a".repeat(129);
        assertThatThrownBy(() -> service.submit(1L, request(null, SESSION, tooLong, "UP", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
        verify(feedbackMapper, never()).insert(any(QaFeedback.class));
    }

    @Test
    void acceptsEventIdIndexAndLegacyHexClientKeys() {
        when(feedbackMapper.selectList(any())).thenReturn(List.of());
        when(feedbackMapper.insert(any(QaFeedback.class))).thenAnswer(inv -> {
            QaFeedback row = inv.getArgument(0);
            row.setId(200L);
            return 1;
        });
        when(feedbackMapper.selectById(any())).thenReturn(null);

        service.submit(1L, request(null, SESSION,
                "m:chat-1-2#e:85de8cea-9abc-43d9-ba32-8111fd872862", "UP", null));
        service.submit(1L, request(null, SESSION, "m:chat-1-2#q3", "UP", null));
        service.submit(1L, request(null, SESSION, "m:chat-1-2#abcdef0123456789", "UP", null));

        verify(feedbackMapper, times(3)).insert(any(QaFeedback.class));
    }

    @Test
    void mineReturnsOwnSessionRowsAndRejectsOthers() {
        QaFeedback row = new QaFeedback();
        row.setId(7L);
        row.setSessionId(SESSION);
        row.setUserId(1L);
        row.setFeedbackKey(CLIENT_KEY);
        row.setClientKey(CLIENT_KEY);
        row.setRating("DOWN");
        when(feedbackMapper.selectList(any())).thenReturn(List.of(row));

        assertThat(service.mine(1L, SESSION)).hasSize(1);
        assertThat(service.mine(1L, SESSION).get(0).clientKey()).isEqualTo(CLIENT_KEY);
        assertThatThrownBy(() -> service.mine(1L, "chat-2-2"))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(403));
    }

    @Test
    void pageReturnsIntCountersAndTraceSummary() {
        QaFeedback row = new QaFeedback();
        row.setId(7L);
        row.setTraceId(9L);
        row.setUserId(1L);
        row.setSessionId(SESSION);
        row.setFeedbackKey("t:9");
        row.setRating("DOWN");
        row.setReason("信息过时");
        when(feedbackMapper.selectPage(any(), any())).thenAnswer(inv -> {
            Page<QaFeedback> page = inv.getArgument(0);
            page.setRecords(List.of(row));
            page.setTotal(1);
            return page;
        });
        when(traceMapper.selectBatchIds(any())).thenReturn(List.of(trace(9L, 1L, SESSION)));

        FeedbackPage page = service.page(1, 20, "down");

        assertThat(page.total()).isEqualTo(1);
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.current()).isEqualTo(1);
        assertThat(page.records()).hasSize(1);
        assertThat(page.records().get(0).question()).isEqualTo("安装步骤是什么？");
        assertThat(page.records().get(0).feedbackKey()).isEqualTo("t:9");
    }
}