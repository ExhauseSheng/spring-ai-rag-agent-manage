package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.knowledge.KbQaConfigMapper;
import com.example.ragagent.manage.admin.knowledge.entity.KbQaConfig;

/** S45：KB 级检索策略解析（KB 非 NULL 覆盖 > 全局；NULL 逐字段回落；纯 Mockito，不起 Spring）。 */
class RetrievalPolicyResolverTest {

    private static final Long KB_ID = 7L;

    private KbQaConfigMapper mapper;
    private RetrievalProperties props;
    private RetrievalPolicyResolver resolver;

    @BeforeEach
    void setUp() {
        mapper = mock(KbQaConfigMapper.class);
        props = new RetrievalProperties(); // 全局默认 vector + rerank off
        resolver = new RetrievalPolicyResolver(mapper, props);
    }

    private KbQaConfig row(String mode, Integer rerank) {
        return row(mode, rerank, null);
    }

    private KbQaConfig row(String mode, Integer rerank, Integer queryRewrite) {
        KbQaConfig row = new KbQaConfig();
        row.setKbId(KB_ID);
        row.setRetrievalMode(mode);
        row.setRerankEnabled(rerank);
        row.setQueryRewriteEnabled(queryRewrite);
        return row;
    }

    @Test
    void nullRowFallsBackToGlobalDefaults() {
        // S44：resolve(Long) 已删除，kbId 概念随重载合并消失；null row = 全局默认
        RetrievalPolicyResolver.Policy p = resolver.resolve((KbQaConfig) null);

        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.VECTOR);
        assertThat(p.rerankEnabled()).isFalse();
        assertThat(p.queryRewriteEnabled()).isFalse();
    }

    @Test
    void kbValuesOverrideGlobal() {
        props.setMode(RetrievalProperties.Mode.VECTOR);
        RetrievalPolicyResolver.Policy p = resolver.resolve(row("hybrid", 0));

        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.HYBRID);
        assertThat(p.rerankEnabled()).isFalse();
        assertThat(p.queryRewriteEnabled()).isFalse();
    }

    @Test
    void eachFieldFallsBackIndependently() {
        props.setMode(RetrievalProperties.Mode.HYBRID);
        props.getRerank().setEnabled(false);
        RetrievalPolicyResolver.Policy p = resolver.resolve(row(null, 1));

        // mode 回落全局 hybrid；rerank 用 KB 显式 1
        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.HYBRID);
        assertThat(p.rerankEnabled()).isTrue();
        assertThat(p.queryRewriteEnabled()).isFalse();
    }

    @Test
    void invalidStoredModeFallsBackToGlobalWithoutThrowing() {
        props.setMode(RetrievalProperties.Mode.VECTOR);
        RetrievalPolicyResolver.Policy p = resolver.resolve(row("bogus", 1));

        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.VECTOR);
        assertThat(p.rerankEnabled()).isTrue();
        assertThat(p.queryRewriteEnabled()).isFalse();
    }

    @Test
    void queryRewriteNullFollowsGlobal() {
        props.getQueryRewrite().setEnabled(true);
        RetrievalPolicyResolver.Policy p = resolver.resolve(row(null, null, null));
        assertThat(p.queryRewriteEnabled()).isTrue();
    }

    @Test
    void queryRewriteOnOverridesGlobalOff() {
        props.getQueryRewrite().setEnabled(false);
        RetrievalPolicyResolver.Policy p = resolver.resolve(row(null, null, 1));
        assertThat(p.queryRewriteEnabled()).isTrue();
    }

    @Test
    void queryRewriteOffOverridesGlobalOn() {
        props.getQueryRewrite().setEnabled(true);
        RetrievalPolicyResolver.Policy p = resolver.resolve(row(null, null, 0));
        assertThat(p.queryRewriteEnabled()).isFalse();
    }
}