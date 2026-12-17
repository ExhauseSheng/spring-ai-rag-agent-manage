package com.example.ragagent.manage.admin.retrieval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时恢复 v2 就绪状态（P1.1-S11 RV-002）。
 *
 * <p>问题：{@code ready} 只在 rebuild() 跑完时置 true；进程重启后若不 rebuild，
 * hybrid 双写与检索会静默失效（v2 集合其实还在 Milvus 里）。本组件在
 * {@link ApplicationReadyEvent} 时调用 {@link MilvusV2IndexService#markReadyIfCollectionExists()}，
 * 把「集合已存在」恢复为 ready=true。</p>
 *
 * <p><b>绝不阻断启动</b>：Milvus 不可用/超时只 WARN 并保持 ready=false，
 * hybrid 检索按既有降级路径回退纯向量。</p>
 */
@Component
public class V2IndexStartupReadyMarker {

    private static final Logger log = LoggerFactory.getLogger(V2IndexStartupReadyMarker.class);

    private final MilvusV2IndexService indexService;
    private final RetrievalProperties props;

    public V2IndexStartupReadyMarker(MilvusV2IndexService indexService, RetrievalProperties props) {
        this.indexService = indexService;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void markReadyOnStartup() {
        try {
            indexService.markReadyIfCollectionExists();
        } catch (Exception e) {
            // markReadyIfCollectionExists 内部已吞异常；这里再兜一层，确保启动不被阻断
            log.warn("v2 启动就绪检查异常（不阻断启动，hybrid 将降级纯向量）reason={}", e.getMessage());
        }
        log.info("v2 索引启动就绪检查完成 ready={} collection={}",
                indexService.isReady(), props.getCollectionName());
    }
}