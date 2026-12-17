package com.example.ragagent.manage.admin.retrieval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 检索配置组合告警（P1.1-S15 F2）。
 *
 * <p>实测 hybrid（G1）与 rerank（G2）同开是<b>负收益</b>：Recall@5 0.60 &lt; hybrid 单独 0.72
 * （见 {@code docs/eval/joint-g1g2-v2.md}）——rerank 深池重排把 BM25 单侧命中挤出了 top5。
 * 两个开关都是 experimental，允许运维显式同开，但启动时必须留一条 WARN 便于事后归因。</p>
 *
 * <p><b>不拒绝启动、不改默认值</b>（产品默认仍是 mode=vector / rerank=false）。</p>
 */
@Component
public class RetrievalConfigGuard {

    private static final Logger log = LoggerFactory.getLogger(RetrievalConfigGuard.class);

    /** 文案固定（验收按文检索）。 */
    static final String HYBRID_RERANK_WARN =
            "hybrid + rerank 同开实测 Recall@5 0.60 < hybrid 单独 0.72（见 docs/eval/joint-g1g2-v2.md），不建议同开";

    private final RetrievalProperties props;

    public RetrievalConfigGuard(RetrievalProperties props) {
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warnOnHybridWithRerank() {
        boolean hybrid = props.getMode() == RetrievalProperties.Mode.HYBRID;
        boolean rerank = props.getRerank().isEnabled();
        if (hybrid && rerank) {
            log.warn("{}（当前 mode={} rerank.enabled={}）", HYBRID_RERANK_WARN, props.getMode(), rerank);
        }
    }
}