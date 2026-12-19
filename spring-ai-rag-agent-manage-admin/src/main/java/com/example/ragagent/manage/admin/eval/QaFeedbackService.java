package com.example.ragagent.manage.admin.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.eval.dto.FeedbackPage;
import com.example.ragagent.manage.admin.eval.dto.FeedbackRequest;
import com.example.ragagent.manage.admin.eval.dto.FeedbackView;
import com.example.ragagent.manage.admin.eval.entity.QaFeedback;
import com.example.ragagent.manage.admin.eval.entity.QaTrace;

/**
 * 答案反馈（G8c / P1.1-S22 / S24 / S26）。
 *
 * <p><b>幂等键</b>：V11 起使用 {@code feedback_key}——
 * 有 traceId 时为 {@code t:{traceId}}；无 traceId 时为前端稳定
 * {@code clientKey = m:{sessionId}#{messageKey}}，其中 messageKey 为助手消息事件身份
 * {@code e:{eventId}}（历史/实时一致），拿不到时退回 {@code q{n}}。
 * 同时保存 {@code client_key}，用于刷新后历史消息（无 traceId）定位“同一条助手消息”的原行。</p>
 *
 * <p><b>越权防护</b>：权限永远由 trace 归属 / session 前缀决定，clientKey 只做幂等，
 * 不能用来覆盖他人行（唯一键含 user_id + 查询条件含 user_id）。</p>
 *
 * <p><b>双重查询与旧数据边界（S24/S26）</b>：提交时先按 {@code (user_id, feedback_key)}、
 * 同 trace、再按 {@code (user_id, client_key, trace_id IS NULL)} 查找，避免刷新后换 key
 * 新插行，也避免 clientKey 命中另一条 trace 的行。V10/V11 时代的旧行
 * 若 {@code client_key} 为 NULL 或旧答案 hash 格式，服务端无法从新消息身份反推其 key，
 * 这类旧行不保证预显/复用，首次改判允许新增一行（一次性历史边界；UI 新流程不会触发）。</p>
 *
 * <p><b>已知边界（P2-2）</b>：先以 traceId、不带 clientKey 提交（非 UI/脚本路径），
 * 之后无 trace 再提交同一答案时，服务端无从关联（缺 client_key），会产生 2 行；
 * 当前聊天页总是同时带 traceId 与 clientKey，不会触发。</p>
 */
@Service
public class QaFeedbackService {

    private static final Logger log = LoggerFactory.getLogger(QaFeedbackService.class);

    private static final int MAX_REASON = 64;
    private static final int MAX_COMMENT = 500;
    private static final int MAX_KEY = 128;
    /** clientKey/feedback_key 允许字符白名单。 */
    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9:_\\-#]{1,128}");
    /**
     * clientKey 的稳定部分（S24）：`e:{eventId}`（助手消息事件身份）或 `q{n}`（会话内序号兜底）；
     * 旧版答案 hash（8~64 位小写十六进制）继续接受，避免已有行失去关联。
     */
    private static final String STABLE_ID_PATTERN = "[A-Za-z0-9:_-]{1,64}";

    private final QaFeedbackMapper feedbackMapper;
    private final QaTraceMapper traceMapper;

    public QaFeedbackService(QaFeedbackMapper feedbackMapper, QaTraceMapper traceMapper) {
        this.feedbackMapper = feedbackMapper;
        this.traceMapper = traceMapper;
    }

    /** 提交/更新反馈（登录用户）。 */
    public FeedbackView submit(Long uid, FeedbackRequest request) {
        if (uid == null) {
            throw new BizException(401, "未认证");
        }
        if (request == null) {
            throw new BizException(400, "反馈内容不能为空");
        }
        String rating = normalizeRating(request.rating());
        String reason = trimToNull(request.reason(), MAX_REASON, "原因");
        String comment = trimToNull(request.comment(), MAX_COMMENT, "补充说明");

        String sessionId = request.sessionId() == null || request.sessionId().isBlank()
                ? null : request.sessionId().trim();
        QaTrace trace = null;
        if (request.traceId() != null) {
            trace = traceMapper.selectById(request.traceId());
            if (trace == null) {
                throw new BizException(400, "trace 不存在");
            }
            if (!Objects.equals(trace.getUserId(), uid)) {
                throw new BizException(403, "无权反馈该答案");
            }
            if (sessionId != null && trace.getSessionId() != null
                    && !sessionId.equals(trace.getSessionId())) {
                throw new BizException(403, "无权反馈该会话");
            }
            if (sessionId == null) {
                sessionId = trace.getSessionId();
            }
        } else {
            if (sessionId == null) {
                throw new BizException(400, "缺少会话标识");
            }
            requireOwnSession(uid, sessionId);
        }

        String clientKey = trimToNull(request.clientKey(), MAX_KEY, "clientKey");
        if (clientKey != null) {
            validateClientKey(clientKey, sessionId);
        }
        if (request.traceId() == null && clientKey == null) {
            throw new BizException(400, "缺少幂等键 clientKey");
        }
        String feedbackKey = request.traceId() != null ? "t:" + request.traceId() : clientKey;

        /**
         * 查找顺序（S26）：
         * 1) 有 trace：canonical `t:{traceId}` → 同 trace 的既有行（兼容旧 m:/legacy key）→
         *    **仅 trace_id IS NULL** 的 clientKey 行（用于首次回填）；
         * 2) 无 trace：按 clientKey 查（可命中已有 trace 的行，刷新改判）。
         * 关键：带 trace 时，clientKey 绝不能命中另一条 trace 的行，避免串答/改写他人归属。
         */
        QaFeedback row;
        if (request.traceId() != null) {
            row = findByFeedbackKey(uid, feedbackKey);
            if (row == null) {
                row = findByTraceId(uid, request.traceId());
            }
            if (row == null) {
                row = findByClientKey(uid, clientKey, true);
                if (row != null) {
                    // 回填前 canonical/同 trace 已确认未被占用；并发下由唯一键兜底
                    row.setTraceId(request.traceId());
                    row.setFeedbackKey(feedbackKey);
                }
            }
        } else {
            row = clientKey == null ? null : findByClientKey(uid, clientKey, false);
        }
        boolean update = row != null;
        if (!update) {
            row = new QaFeedback();
            row.setUserId(uid);
            row.setTraceId(request.traceId());
            row.setFeedbackKey(feedbackKey);
        } else if (request.traceId() != null) {
            if (row.getTraceId() == null) {
                row.setTraceId(request.traceId());
            }
            if (feedbackKey != null && !feedbackKey.equals(row.getFeedbackKey())) {
                // 旧 m:/legacy 行在首次按 trace 命中时归一为 canonical key（唯一键冲突走 catch）
                row.setFeedbackKey(feedbackKey);
            }
        }
        row.setSessionId(sessionId);
        // first-wins：canonical 行已有 clientKey 时绝不覆盖（S26）
        if (row.getClientKey() == null && clientKey != null) {
            row.setClientKey(clientKey);
        }
        row.setRating(rating);
        row.setReason(reason);
        row.setComment(comment);

        try {
            if (update) {
                feedbackMapper.updateById(row);
            } else {
                feedbackMapper.insert(row);
                QaFeedback saved = row.getId() == null ? null : feedbackMapper.selectById(row.getId());
                if (saved != null) {
                    row = saved;
                }
            }
        } catch (DuplicateKeyException e) {
            // 并发/唯一键冲突：重新定位 canonical 或同 trace 行后更新，绝不 500、绝不新增
            QaFeedback existing = findByFeedbackKey(uid, feedbackKey);
            if (existing == null && request.traceId() != null) {
                existing = findByTraceId(uid, request.traceId());
            }
            if (existing == null && clientKey != null) {
                existing = findByClientKey(uid, clientKey, request.traceId() != null);
            }
            if (existing == null) {
                throw e;
            }
            if (request.traceId() != null) {
                if (existing.getTraceId() == null) {
                    existing.setTraceId(request.traceId());
                }
                if (feedbackKey != null && !feedbackKey.equals(existing.getFeedbackKey())) {
                    existing.setFeedbackKey(feedbackKey);
                }
            }
            existing.setSessionId(sessionId);
            if (existing.getClientKey() == null && clientKey != null) {
                existing.setClientKey(clientKey);
            }
            existing.setRating(rating);
            existing.setReason(reason);
            existing.setComment(comment);
            feedbackMapper.updateById(existing);
            row = existing;
        }
        log.info("答案反馈已{} userId={} traceId={} key={} rating={} reason={}",
                update ? "更新" : "提交", uid, row.getTraceId(), row.getFeedbackKey(), rating, reason);
        return toView(row, trace);
    }

    /** 当前用户某会话的全部反馈（历史消息刷新后预显评级用）。 */
    public List<FeedbackView> mine(Long uid, String sessionId) {
        if (uid == null) {
            throw new BizException(401, "未认证");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new BizException(400, "缺少会话标识");
        }
        requireOwnSession(uid, sessionId.trim());
        List<QaFeedback> rows = feedbackMapper.selectList(new LambdaQueryWrapper<QaFeedback>()
                .eq(QaFeedback::getUserId, uid)
                .eq(QaFeedback::getSessionId, sessionId.trim())
                .orderByDesc(QaFeedback::getCreatedAt)
                .orderByDesc(QaFeedback::getId));
        List<FeedbackView> out = new ArrayList<>(rows.size());
        for (QaFeedback row : rows) {
            out.add(toView(row, null));
        }
        return out;
    }

    /** ADMIN 分页（按 rating/时间过滤），返回关联 trace 摘要。 */
    public FeedbackPage page(int page, int size, String rating) {
        int current = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 100);
        LambdaQueryWrapper<QaFeedback> qw = new LambdaQueryWrapper<>();
        if (rating != null && !rating.isBlank()) {
            qw.eq(QaFeedback::getRating, normalizeRating(rating));
        }
        qw.orderByDesc(QaFeedback::getCreatedAt).orderByDesc(QaFeedback::getId);
        Page<QaFeedback> mpPage = new Page<>(current, pageSize);
        feedbackMapper.selectPage(mpPage, qw);
        int total = (int) Math.min(mpPage.getTotal(), Integer.MAX_VALUE);

        List<QaFeedback> rows = mpPage.getRecords();
        List<Long> traceIds = rows.stream().map(QaFeedback::getTraceId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, QaTrace> traces = new LinkedHashMap<>();
        if (!traceIds.isEmpty()) {
            for (QaTrace trace : traceMapper.selectBatchIds(traceIds)) {
                traces.put(trace.getId(), trace);
            }
        }
        List<FeedbackView> records = new ArrayList<>(rows.size());
        for (QaFeedback row : rows) {
            records.add(toView(row, row.getTraceId() == null ? null : traces.get(row.getTraceId())));
        }
        return new FeedbackPage(total, pageSize, current, records);
    }

    /**
     * 找已有行：trace 优先按 canonical key；无 trace 或 trace 行不存在时按 client_key
     * （刷新后历史消息没有 traceId，但 clientKey 稳定）。
     */
    private QaFeedback findByFeedbackKey(Long uid, String feedbackKey) {
        if (feedbackKey == null) {
            return null;
        }
        return selectOne(new LambdaQueryWrapper<QaFeedback>()
                .eq(QaFeedback::getUserId, uid)
                .eq(QaFeedback::getFeedbackKey, feedbackKey)
                .orderByDesc(QaFeedback::getId)
                .last("LIMIT 1"));
    }

    /** 同 trace 的既有行（兼容 V11 前 feedback_key 为 m:/legacy 的行）。 */
    private QaFeedback findByTraceId(Long uid, Long traceId) {
        if (traceId == null) {
            return null;
        }
        return selectOne(new LambdaQueryWrapper<QaFeedback>()
                .eq(QaFeedback::getUserId, uid)
                .eq(QaFeedback::getTraceId, traceId)
                .orderByDesc(QaFeedback::getId)
                .last("LIMIT 1"));
    }

    /**
     * 按 clientKey 查。
     *
     * @param onlyWithoutTrace true 时只允许命中 trace_id IS NULL 的行——
     *                         带 trace 的提交绝不能因 clientKey 而改写另一条 trace 的反馈。
     */
    private QaFeedback findByClientKey(Long uid, String clientKey, boolean onlyWithoutTrace) {
        if (clientKey == null) {
            return null;
        }
        LambdaQueryWrapper<QaFeedback> qw = new LambdaQueryWrapper<QaFeedback>()
                .eq(QaFeedback::getUserId, uid)
                .eq(QaFeedback::getClientKey, clientKey);
        if (onlyWithoutTrace) {
            qw.isNull(QaFeedback::getTraceId);
        }
        qw.orderByDesc(QaFeedback::getId).last("LIMIT 1");
        return selectOne(qw);
    }

    private QaFeedback selectOne(LambdaQueryWrapper<QaFeedback> qw) {
        List<QaFeedback> rows = feedbackMapper.selectList(qw);
        return rows == null || rows.isEmpty() ? null : rows.get(0);
    }

    private static void requireOwnSession(Long uid, String sessionId) {
        if (!sessionId.startsWith("chat-" + uid + "-")) {
            throw new BizException(403, "无权反馈该会话");
        }
    }

    private static void validateClientKey(String clientKey, String sessionId) {
        if (!KEY_PATTERN.matcher(clientKey).matches()) {
            throw new BizException(400, "clientKey 格式非法");
        }
        if (sessionId == null) {
            throw new BizException(400, "缺少会话标识");
        }
        String prefix = "m:" + sessionId + "#";
        if (!clientKey.startsWith(prefix)
                || !clientKey.substring(prefix.length()).matches(STABLE_ID_PATTERN)) {
            throw new BizException(400, "clientKey 与会话不匹配");
        }
    }

    private static FeedbackView toView(QaFeedback row, QaTrace trace) {
        return new FeedbackView(row.getId(), row.getTraceId(), row.getSessionId(), row.getUserId(),
                row.getFeedbackKey(), row.getClientKey(),
                row.getRating(), row.getReason(), row.getComment(),
                row.getCreatedAt(), row.getUpdatedAt(),
                trace == null ? null : trace.getQuestion(),
                trace == null ? null : trace.getRetrievalMode(),
                trace == null ? null : trace.getHitCount(),
                trace == null ? null : (trace.getRerankApplied() != null && trace.getRerankApplied() == 1));
    }

    private static String normalizeRating(String value) {
        String rating = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!"UP".equals(rating) && !"DOWN".equals(rating)) {
            throw new BizException(400, "rating 仅支持 UP / DOWN");
        }
        return rating;
    }

    private static String trimToNull(String value, int max, String field) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > max) {
            throw new BizException(400, field + "最长" + max + "字符");
        }
        return trimmed;
    }
}