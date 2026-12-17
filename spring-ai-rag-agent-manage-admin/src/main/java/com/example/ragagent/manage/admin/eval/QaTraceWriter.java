package com.example.ragagent.manage.admin.eval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.eval.entity.QaTrace;

/**
 * trace 异步落库（G11a）。
 *
 * <p><b>为什么要独立成 bean</b>：{@code @Async} 依赖 Spring 代理，同一个类内部
 * {@code this.insertAsync(...)} 自调用会绕过代理、退化成<b>在调用线程同步执行</b>
 * （实测每次召回多吃一次 DB 写，A 臂 P50 +8ms，且 DB 慢会直接拖慢检索）。
 * 因此把异步边界放到独立 bean：{@link QaTraceService} 只负责组装行、通过注入的
 * writer 提交，跨 bean 调用才会真正走 {@code parseExecutor} 线程池。</p>
 *
 * <p>失败只 WARN，绝不影响召回/问答接口返回。</p>
 */
@Component
public class QaTraceWriter {

    private static final Logger log = LoggerFactory.getLogger(QaTraceWriter.class);

    private final QaTraceMapper mapper;

    public QaTraceWriter(QaTraceMapper mapper) {
        this.mapper = mapper;
    }

    /** 异步插入（走 parseExecutor 线程池）；失败只 warn。 */
    @Async("parseExecutor")
    public void insert(QaTrace row) {
        try {
            mapper.insert(row);
        } catch (Exception e) {
            log.warn("qa_trace 写入失败（不影响检索）traceId={} reason={}", row.getId(), e.getMessage());
        }
    }
}