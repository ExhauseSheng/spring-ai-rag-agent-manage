package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
        KbQaConfig row = new KbQaConfig();
        row.setKbId(KB_ID);
        row.setRetrievalMode(mode);
        row.setRerankEnabled(rerank);
        return row;
    }

    @Test
    void nullRowFallsBackToGlobalDefaults() {
        when(mapper.selectById(KB_ID)).thenReturn(null);

        RetrievalPolicyResolver.Policy p = resolver.resolve(KB_ID);

        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.VECTOR);
        assertThat(p.rerankEnabled()).isFalse();
    }

    @Test
    void kbValuesOverrideGlobal() {
        props.setMode(RetrievalProperties.Mode.VECTOR);
        when(mapper.selectById(KB_ID)).thenReturn(row("hybrid", 0));

        RetrievalPolicyResolver.Policy p = resolver.resolve(KB_ID);

        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.HYBRID);
        assertThat(p.rerankEnabled()).isFalse();
    }

    @Test
    void eachFieldFallsBackIndependently() {
        props.setMode(RetrievalProperties.Mode.HYBRID);
        props.getRerank().setEnabled(false);
        when(mapper.selectById(KB_ID)).thenReturn(row(null, 1));

        RetrievalPolicyResolver.Policy p = resolver.resolve(KB_ID);

        // mode 回落全局 hybrid；rerank 用 KB 显式 1
        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.HYBRID);
        assertThat(p.rerankEnabled()).isTrue();
    }

    @Test
    void invalidStoredModeFallsBackToGlobalWithoutThrowing() {
        props.setMode(RetrievalProperties.Mode.VECTOR);
        when(mapper.selectById(KB_ID)).thenReturn(row("bogus", 1));

        RetrievalPolicyResolver.Policy p = resolver.resolve(KB_ID);

        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.VECTOR);
        assertThat(p.rerankEnabled()).isTrue();
    }

    @Test
    void nullKbIdUsesGlobal() {
        RetrievalPolicyResolver.Policy p = resolver.resolve(null);
        assertThat(p.mode()).isEqualTo(RetrievalProperties.Mode.VECTOR);
        assertThat(p.rerankEnabled()).isFalse();
    }
}