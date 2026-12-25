package com.example.ragagent.manage.admin.retrieval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.knowledge.KbQaConfigMapper;
import com.example.ragagent.manage.admin.knowledge.entity.KbQaConfig;

/**
 * 检索策略解析（P1.2-S45）：知识库级配置优先，NULL 回落全局。
 *
 * <p>两个字段各自独立回落：{@code retrieval_mode} 为 NULL 用全局 mode，
 * {@code rerank_enabled} 为 NULL 用全局 rerank.enabled。默认全 NULL 时结果与
 * S42 行为逐项等价（硬回归项）。</p>
 *
 * <p>解析是纯函数（除一次按主键查询）；单测 mock {@link KbQaConfigMapper} 即可，
 * 不起 Spring 上下文。</p>
 */
@Component
public class RetrievalPolicyResolver {

    private static final Logger log = LoggerFactory.getLogger(RetrievalPolicyResolver.class);

    /** 生效策略快照（B1：queryRewriteEnabled 为按库三态解析后的实际值）。 */
    public record Policy(RetrievalProperties.Mode mode, boolean rerankEnabled,
                         boolean queryRewriteEnabled) {
    }

    private final KbQaConfigMapper configMapper;
    private final RetrievalProperties props;

    public RetrievalPolicyResolver(KbQaConfigMapper configMapper, RetrievalProperties props) {
        this.configMapper = configMapper;
        this.props = props;
    }

    /** 全局检索配置（供配置页读取体检阈值等，避免重复注入）。 */
    public RetrievalProperties getProps() {
        return props;
    }

    /**
     * 解析某知识库的生效策略：KB 非 NULL 字段 > 全局默认。
     *
     * <p>S44 已完成：主链路由 {@code QaConfigService.effective(kbId)} 一次查行后调用
     * {@link #resolve(KbQaConfig)}，不再对同一主键重复 select。</p>
     */
    public Policy resolve(KbQaConfig row) {
        return from(row, props);
    }

    /** 纯解析（供单测/复用）：row 为 null 或字段为 null → 回落到 props。 */
    public static Policy from(KbQaConfig row, RetrievalProperties props) {
        RetrievalProperties.Mode globalMode = props.getMode();
        boolean globalRerank = props.getRerank().isEnabled();
        boolean globalQueryRewrite = props.getQueryRewrite().isEnabled();
        if (row == null) {
            return new Policy(globalMode, globalRerank, globalQueryRewrite);
        }
        RetrievalProperties.Mode mode = globalMode;
        if (row.getRetrievalMode() != null && !row.getRetrievalMode().isBlank()) {
            try {
                mode = RetrievalProperties.Mode.valueOf(
                        row.getRetrievalMode().trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                // 脏数据不阻断检索：回落全局并留 WARN
                log.warn("知识库检索方式非法 kbId={} value={}（回落全局 {}）",
                        row.getKbId(), row.getRetrievalMode(), globalMode);
            }
        }
        boolean rerank = row.getRerankEnabled() == null
                ? globalRerank : row.getRerankEnabled() == 1;
        boolean queryRewrite = row.getQueryRewriteEnabled() == null
                ? globalQueryRewrite : row.getQueryRewriteEnabled() == 1;
        return new Policy(mode, rerank, queryRewrite);
    }
}