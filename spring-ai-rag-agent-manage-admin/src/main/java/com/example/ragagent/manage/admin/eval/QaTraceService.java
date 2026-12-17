package com.example.ragagent.manage.admin.eval;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.ragagent.manage.admin.eval.dto.QaTracePage;
import com.example.ragagent.manage.admin.eval.dto.QaTraceView;
import com.example.ragagent.manage.admin.eval.entity.QaTrace;

import tools.jackson.databind.ObjectMapper;

/**
 * 检索 trace 埋点与查询（G11a；V8 qa_trace）。
 *
 * <p><b>尽力而为</b>：写入异步（{@link QaTraceWriter} 独立 bean → traceExecutor 单线程 FIFO）、
 * 全程 try-catch，失败只 warn，绝不影响召回/问答接口返回，绝不 500。</p>
 *
 * <p><b>不要在类内直接写库</b>：{@code @Async} 对同类的 this 调用无效（会退化为同步
 * 执行，实测每次召回 +8ms 且 DB 慢会拖慢检索），异步边界必须跨 bean。</p>
 *
 * <p>ID 在调用线程内先用 {@link IdWorker} 生成并返回，便于问答路径在 usage 落库后
 * 异步回填 {@code usage_id}（trace 行本身仍异步插入，顺序无强依赖）。</p>
 */
@Service
public class QaTraceService {

    private static final Logger log = LoggerFactory.getLogger(QaTraceService.class);

    private final QaTraceMapper mapper;
    private final QaTraceWriter writer;
    private final ObjectMapper objectMapper;

    public QaTraceService(QaTraceMapper mapper, QaTraceWriter writer, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.writer = writer;
        this.objectMapper = objectMapper;
    }

    /** trace 写入入参（由 RecallService 组装）。 */
    public record TraceEntry(Long kbId, Long userId, String sessionId, String question,
                             String effectiveQuery, String retrievalMode, boolean rerankApplied,
                             List<Map<String, Object>> hits, int recallMs, int rerankMs) {
    }

    /**
     * 记录一条 trace（异步、独立、失败不影响主流程），返回提前生成的 traceId。
     */
    public Long record(TraceEntry entry) {
        Long id = IdWorker.getId();
        try {
            QaTrace row = new QaTrace();
            row.setId(id);
            row.setKbId(entry.kbId());
            row.setUserId(entry.userId());
            row.setSessionId(entry.sessionId());
            row.setQuestion(truncate(entry.question(), 1000));
            row.setEffectiveQuery(truncate(entry.effectiveQuery(), 1000));
            row.setRetrievalMode(entry.retrievalMode());
            row.setRerankApplied(entry.rerankApplied() ? 1 : 0);
            row.setHitCount(entry.hits() == null ? 0 : entry.hits().size());
            row.setTop1Score(top1Score(entry.hits()));
            row.setHitsJson(toJson(entry.hits()));
            row.setRecallMs(Math.max(0, entry.recallMs()));
            row.setRerankMs(Math.max(0, entry.rerankMs()));
            // 跨 bean 调用 → 真正走 @Async(traceExecutor)；同 bean 的 this 调用会退化为同步
            writer.insert(row);
        } catch (Exception e) {
            log.warn("qa_trace 构建失败（不影响检索）reason={}", e.getMessage());
        }
        return id;
    }

    /**
     * 问答路径回填 usage_id（尽力而为；recall-test 无 usage，不调用）。
     *
     * <p><b>必须跨 bean 委托 writer</b>（P1.1-S15 F1）：与 insert 共用 traceExecutor 单线程
     * FIFO，保证 update 排在 insert 之后；切勿在类内 this 调用（@Async 失效）或直接
     * {@code mapper.updateById} 整行更新（会覆盖并发列）。</p>
     */
    public void attachUsage(Long traceId, Long usageId) {
        if (traceId == null || usageId == null) {
            return;
        }
        try {
            writer.attachUsage(traceId, usageId);
        } catch (Exception e) {
            // 提交被拒（traceExecutor 队列满 AbortPolicy）等也要 WARN，不能静默
            log.warn("qa_trace 回填 usage_id 提交失败（不影响问答）traceId={} reason={}",
                    traceId, e.getMessage());
        }
    }

    /** 分页查询（ADMIN）：total/size/current 均为 int。 */
    public QaTracePage page(int page, int size, Long kbId, String mode) {
        int current = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 100);
        LambdaQueryWrapper<QaTrace> qw = new LambdaQueryWrapper<>();
        if (kbId != null) {
            qw.eq(QaTrace::getKbId, kbId);
        }
        if (mode != null && !mode.isBlank()) {
            qw.eq(QaTrace::getRetrievalMode, mode.trim().toUpperCase(java.util.Locale.ROOT));
        }
        qw.orderByDesc(QaTrace::getCreatedAt).orderByDesc(QaTrace::getId);
        Page<QaTrace> mpPage = new Page<>(current, pageSize);
        mapper.selectPage(mpPage, qw);
        int total = (int) Math.min(mpPage.getTotal(), Integer.MAX_VALUE);
        return new QaTracePage(total, pageSize, current,
                mpPage.getRecords().stream().map(QaTraceView::summary).toList());
    }

    /** 详情（含 hits 列表，解析 hits_json）。 */
    public QaTraceView detail(Long id) {
        QaTrace row = mapper.selectById(id);
        if (row == null) {
            throw new com.example.ragagent.manage.admin.common.BizException(404, "trace 不存在");
        }
        return QaTraceView.detail(row, readJson(row.getHitsJson()));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return (List<Map<String, Object>>) objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.warn("qa_trace hits_json 序列化失败 reason={}", e.getMessage());
            return null;
        }
    }

    private static Double top1Score(List<Map<String, Object>> hits) {
        if (hits == null || hits.isEmpty()) {
            return null;
        }
        Object score = hits.get(0).get("score");
        return score instanceof Number n ? n.doubleValue() : null;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }
}