package com.example.ragagent.manage.admin.eval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.ragagent.manage.admin.eval.entity.QaTrace;

/**
 * trace 异步落库（G11a / P1.1-S15 F1）。
 *
 * <p><b>为什么要独立成 bean</b>：{@code @Async} 依赖 Spring 代理，同一个类内部
 * {@code this.insertAsync(...)} 自调用会绕过代理、退化成<b>在调用线程同步执行</b>
 * （实测每次召回多吃一次 DB 写，A 臂 P50 +8ms，且 DB 慢会直接拖慢检索）。
 * 因此把异步边界放到独立 bean：{@link QaTraceService} 只负责组装行、通过注入的
 * writer 提交，跨 bean 调用才会真正走线程池。</p>
 *
 * <p><b>单线程 FIFO（F1）</b>：insert 与 attachUsage 都走 {@code traceExecutor}
 * （core=1/max=1/queue=500）——record() 先提交 insert、问答收尾再提交 update，
 * 同队列顺序执行，保证 update 时 trace 行已存在（否则 usage_id 永远回填不到）。</p>
 *
 * <p>失败/拒绝只 WARN，绝不影响召回/问答接口返回。</p>
 */
@Component
public class QaTraceWriter {

    private static final Logger log = LoggerFactory.getLogger(QaTraceWriter.class);

    private final QaTraceMapper mapper;

    public QaTraceWriter(QaTraceMapper mapper) {
        this.mapper = mapper;
    }

    /** 异步插入（走 traceExecutor 单线程）；失败只 warn。 */
    @Async("traceExecutor")
    public void insert(QaTrace row) {
        try {
            mapper.insert(row);
        } catch (Exception e) {
            log.warn("qa_trace 写入失败（不影响检索）traceId={} reason={}", row.getId(), e.getMessage());
        }
    }

    /**
     * 异步回填 usage_id（走同一 traceExecutor，排在 insert 之后）。
     *
     * <p>只 set usage_id 一列（{@link LambdaUpdateWrapper}），禁止 {@code updateById}
     * 整行更新——整行 update 会覆盖并发写入的其它列（P1）。影响 0 行显式 WARN，
     * 不再静默丢。</p>
     */
    @Async("traceExecutor")
    public void attachUsage(Long traceId, Long usageId) {
        try {
            int rows = mapper.update(null, new LambdaUpdateWrapper<QaTrace>()
                    .eq(QaTrace::getId, traceId)
                    .set(QaTrace::getUsageId, usageId));
            if (rows == 0) {
                log.warn("qa_trace 回填 usage_id 影响 0 行 traceId={} usageId={}（trace 行未落库？）",
                        traceId, usageId);
            }
        } catch (Exception e) {
            log.warn("qa_trace 回填 usage_id 失败（不影响问答）traceId={} reason={}",
                    traceId, e.getMessage());
        }
    }
}