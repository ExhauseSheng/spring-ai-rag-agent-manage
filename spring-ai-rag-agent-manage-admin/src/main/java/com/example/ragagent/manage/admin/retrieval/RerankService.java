package com.example.ragagent.manage.admin.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuProperties;

/**
 * rerank 编排（G2）：调用 sidecar 重排候选，失败一律**原序降级**（绝不抛到上层 / 绝不 500）。
 *
 * <p><b>降级与熔断</b>：超时 / 非 200 / 解析失败 / 条数不匹配 → 返回原序；
 * 连续失败达到 {@code circuit-failure-threshold}（默认 3）后熔断
 * {@code circuit-open-ms}（默认 60s），期内直接跳过、不再吃超时；成功后清零计数。</p>
 *
 * <p><b>阈值语义</b>：rerank 只重排候选、不做过滤——dense 相似度阈值仍只作用于
 * 检索候选阶段（见 HybridRetrievalService / RecallService 注释）。</p>
 *
 * <p><b>P1.2-S41 显卡门禁</b>：仅当 sidecar 自报 device=cuda 且空闲显存达到阈值才真正调用
 * sidecar；CPU / 显存不足 / 探测未就绪一律原序返回并打限流 WARN，绝不把 32 候选打到
 * CPU 侧（S31 实测 4635 ms &gt; 2000 ms 熔断阈值）。{@code app.gpu.enabled=false} 时
 * 门禁整体旁路，行为与 S41 之前一致。</p>
 */
@Service
public class RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankService.class);

    /** 看门狗 purpose 标签（日志检索用）。 */
    static final String GPU_PURPOSE_RERANK = "rerank";

    /**
     * 重排结果。
     *
     * @param order   候选下标顺序（原序降级时为 0..n-1）
     * @param scores  与 order 对应的 rerank 分（原序降级时为 null）
     * @param applied 是否真正执行了 rerank
     */
    public record RerankResult(List<Integer> order, List<Double> scores, boolean applied) {
    }

    private final RetrievalProperties props;
    private final RerankClient client;
    private final GpuBudgetGuard gpuGuard;
    private final GpuProperties gpuProps;

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong circuitOpenUntil = new AtomicLong(0L);
    private final AtomicLong watchdogCounter = new AtomicLong();
    /** 本次进程是否已通过一次完整准入；失败/熔断/设备不可用时复位，下次请求重新准入。 */
    private volatile boolean gpuAdmitted = false;

    public RerankService(RetrievalProperties props, RerankClient client,
                         GpuBudgetGuard gpuGuard, GpuProperties gpuProps) {
        this.props = props;
        this.client = client;
        this.gpuGuard = gpuGuard;
        this.gpuProps = gpuProps;
    }

    /** 是否启用（供调用方决定是否放大候选）；ON 且显卡门禁放行才算可用。 */
    public boolean isEnabled() {
        return props.getRerank().isEnabled() && gpuAllows();
    }

    /**
     * 熔断是否打开（P1.1-S7）：调用方据此回落浅池（topN）——
     * rerank 不可用时若仍用深池，RRF 排序退化（实测 Recall@5 0.72→0.52）。
     *
     * <p>S41：设备不可用（CPU sidecar / 显存不足 / 探测未就绪）与熔断同语义，
     * 调用方同样应回落浅池，不能跑「无 rerank 的深池」。</p>
     */
    public boolean isCircuitOpen() {
        return circuitOpenUntil.get() > System.currentTimeMillis() || !gpuAllows();
    }

    /**
     * 显卡门禁是否放行（app.gpu.enabled=false 时恒 true —— 一键回滚）。
     *
     * <p>被拒时补一条限流 WARN（同一原因 60s 一次）。调用方 {@link #isCircuitOpen()}
     * 在设备不可用时直接回落浅池、根本不进入 {@code rerank()}，所以告警必须在这里发，
     * 否则「拒绝生效」对运维完全静默。</p>
     */
    private boolean gpuAllows() {
        if (!gpuProps.isEnabled()) {
            return true;
        }
        if (gpuGuard.allows(GpuBudgetGuard.RERANK_REQUIRED_MIB)) {
            return true;
        }
        gpuGuard.warnDenied(GPU_PURPOSE_RERANK, GpuBudgetGuard.RERANK_REQUIRED_MIB);
        return false;
    }

    /** 保留原入口：行为完全等价于使用全局 {@code props.rerank.enabled}。 */
    public RerankResult rerank(String query, List<String> documents) {
        return rerank(query, documents, null);
    }

    /**
     * 带启用覆盖的入口（P1.2-S45）：{@code enabledOverride == null} 时与全局配置分支
     * 逐项一致（原方法委托到这里）；非 null 时按知识库策略决定是否真正调用 sidecar。
     * 熔断/空输入/降级语义保持不变。
     */
    public RerankResult rerank(String query, List<String> documents, Boolean enabledOverride) {
        List<Integer> identity = identityOrder(documents.size());
        if (documents.isEmpty()) {
            return new RerankResult(identity, null, false);
        }
        RetrievalProperties.Rerank cfg = props.getRerank();
        boolean enabled = enabledOverride != null ? enabledOverride : cfg.isEnabled();
        if (!enabled) {
            return new RerankResult(identity, null, false);
        }
        if (!gpuGateAdmits()) {
            return new RerankResult(identity, null, false);
        }
        long now = System.currentTimeMillis();
        long openUntil = circuitOpenUntil.get();
        if (openUntil > now) {
            return new RerankResult(identity, null, false);
        }

        try {
            List<Double> raw = client.score(query, documents);
            if (raw == null || raw.size() != documents.size()) {
                throw new IllegalStateException("rerank score count mismatch");
            }
            consecutiveFailures.set(0);
            List<Integer> order = new ArrayList<>(documents.size());
            for (int i = 0; i < raw.size(); i++) {
                order.add(i);
            }
            order.sort(Comparator.comparingDouble((Integer i) -> raw.get(i)).reversed());
            List<Double> scores = new ArrayList<>(order.size());
            for (int i : order) {
                scores.add(raw.get(i));
            }
            return new RerankResult(order, scores, true);
        } catch (Exception e) {
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= cfg.getCircuitFailureThreshold()) {
                circuitOpenUntil.set(now + cfg.getCircuitOpenMs());
                consecutiveFailures.set(0);
                // S41：熔断后再开闸前必须重新走一次完整准入（半开时先确认显存/设备）
                gpuAdmitted = false;
                log.warn("rerank 连续失败 {} 次，熔断 {}ms（期间跳过 rerank，原序返回）reason={}",
                        failures, cfg.getCircuitOpenMs(), e.getMessage());
            } else {
                log.warn("rerank 失败（原序降级，第 {}/{} 次）reason={}",
                        failures, cfg.getCircuitFailureThreshold(), e.getMessage());
            }
            return new RerankResult(identity, null, false);
        }
    }

    /**
     * S41 显卡门禁：设备/显存只读内存快照（微秒级）；真正探测走首次准入 + 每 N 次抽样。
     *
     * <p>抽样间隔默认 20（见 {@link GpuProperties#getWatchdogSampleEvery()}）：后台刷新
     * 受 30s 缓存去重，探测不占请求线程，也不高频打扰显卡驱动。</p>
     */
    private boolean gpuGateAdmits() {
        if (!gpuProps.isEnabled()) {
            gpuAdmitted = true;
            return true;
        }
        int requiredMib = GpuBudgetGuard.RERANK_REQUIRED_MIB;
        if (!gpuAllows()) {
            gpuAdmitted = false;
            return false;
        }
        long sample = watchdogCounter.incrementAndGet();
        int every = Math.max(1, gpuProps.getWatchdogSampleEvery());
        if (gpuAdmitted && sample % every != 0) {
            return true;
        }
        boolean allowed = gpuGuard.tryAcquire(GPU_PURPOSE_RERANK, requiredMib);
        gpuAdmitted = allowed;
        if (allowed) {
            gpuGuard.requestRefresh();
        }
        return allowed;
    }

    private static List<Integer> identityOrder(int n) {
        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            order.add(i);
        }
        return order;
    }
}