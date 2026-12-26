package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P1.1 G3 单测：改写成功替换、超时/非 200/空返回回退原 query、enabled=false 零调用、
 * 缓存命中第二次零调用、规则短路（编号/过短/无指代词）零调用。
 */
class QueryRewriteServiceTest {

    private QueryRewriteClient client;
    private RetrievalProperties props;
    private QueryRewriteService service;

    @BeforeEach
    void setUp() {
        client = mock(QueryRewriteClient.class);
        props = new RetrievalProperties();
        // 产品默认 enabled=false（experimental）；本类用例显式开启验证改写行为
        props.getQueryRewrite().setEnabled(true);
        service = new QueryRewriteService(props, client);
    }

    private static final String QUESTION = "请问这个功能应该怎么弄呢？";

    @Test
    void successfulRewriteReplacesQuery() throws Exception {
        when(client.rewrite(QUESTION)).thenReturn("\"配置 数据库 连接\"\n说明文字");

        String out = service.rewrite(QUESTION);

        // 取首行、去引号；编号/指代被改写
        assertThat(out).isEqualTo("配置 数据库 连接");
        verify(client, times(1)).rewrite(QUESTION);
    }

    @Test
    void timeoutFallsBackToOriginal() throws Exception {
        when(client.rewrite(anyString()))
                .thenThrow(new java.net.http.HttpTimeoutException("timeout"));

        assertThat(service.rewrite(QUESTION)).isEqualTo(QUESTION);
    }

    @Test
    void non200FallsBackToOriginal() throws Exception {
        when(client.rewrite(anyString()))
                .thenThrow(new IllegalStateException("ollama rewrite HTTP 500"));

        assertThat(service.rewrite(QUESTION)).isEqualTo(QUESTION);
    }

    @Test
    void emptyResponseFallsBackToOriginal() throws Exception {
        when(client.rewrite(anyString())).thenReturn("   \n  ");

        assertThat(service.rewrite(QUESTION)).isEqualTo(QUESTION);
    }

    @Test
    void disabledMakesNoHttpCall() throws Exception {
        props.getQueryRewrite().setEnabled(false);

        assertThat(service.rewrite(QUESTION)).isEqualTo(QUESTION);
        verify(client, never()).rewrite(anyString());
    }

    @Test
    void cacheHitSecondCallMakesNoHttpCall() throws Exception {
        when(client.rewrite(QUESTION)).thenReturn("配置 数据库 连接");

        assertThat(service.rewrite(QUESTION)).isEqualTo("配置 数据库 连接");
        assertThat(service.rewrite(QUESTION)).isEqualTo("配置 数据库 连接");

        verify(client, times(1)).rewrite(QUESTION);
        assertThat(service.cacheSize()).isEqualTo(1);
    }

    @Test
    void ruleShortCircuitSkipsHttpForCodeQueries() throws Exception {
        // 含编号 ZX-9981：直接原样返回，不调模型
        assertThat(service.rewrite("ZX-9981 的安装步骤")).isEqualTo("ZX-9981 的安装步骤");
        // 纯大写编号
        assertThat(service.rewrite("SERVER8088")).isEqualTo("SERVER8088");
        // 过短
        assertThat(service.rewrite("报销")).isEqualTo("报销");
        // 无指代词
        assertThat(service.rewrite("知识库系统的安装步骤是什么")).isEqualTo("知识库系统的安装步骤是什么");

        verify(client, never()).rewrite(anyString());
    }

    @Test
    void disabledAndShortCircuitDoNotPopulateCache() throws Exception {
        props.getQueryRewrite().setEnabled(false);
        service.rewrite(QUESTION);
        assertThat(service.cacheSize()).isZero();
    }

    @Test
    void lruEvictsBeyondCapacity() throws Exception {
        // T-3（测试真实性）：必须按「访问序」逐出最久未使用项，而不是按「插入序」逐出最早的。
        // 容量 2 → 放 q1/q2 → 访问 q1（q1 变 MRU）→ 放 q3 应逐出 q2（q1 仍命中）。
        // 若实现退化为插入序（普通 LinkedHashMap），被逐出的会是 q1 → 下面 q1 命中断言 RED。
        props.getQueryRewrite().setCacheSize(2);
        QueryRewriteService small = new QueryRewriteService(props, client);
        when(client.rewrite(anyString())).thenReturn("改写结果");

        String q1 = "请问这个功能应该怎么弄呢甲？";
        String q2 = "请问这个功能应该怎么弄呢乙？";
        String q3 = "请问这个功能应该怎么弄呢丙？";

        small.rewrite(q1); // 调用 1 → 入缓存 q1
        small.rewrite(q2); // 调用 2 → 入缓存 q2
        assertThat(small.cacheSize()).isEqualTo(2);
        assertThat(small.rewrite(q1)).isEqualTo("改写结果"); // 命中 q1（提升为 MRU），零调用
        verify(client, times(2)).rewrite(anyString());

        small.rewrite(q3); // 调用 3 → 入缓存 q3，逐出 LRU=q2
        assertThat(small.cacheSize()).isEqualTo(2);

        // q1 仍在（访问过），再查零新增调用
        assertThat(small.rewrite(q1)).isEqualTo("改写结果");
        verify(client, times(3)).rewrite(anyString());
        // q2 已被逐出：再查必须重新调用（插入序实现会把 q1 逐出 → 上面 times(3) 就 RED）
        assertThat(small.rewrite(q2)).isEqualTo("改写结果");
        verify(client, times(4)).rewrite(anyString());
    }

    @Test
    void perKbEnabledOverridesGlobalOff() throws Exception {
        props.getQueryRewrite().setEnabled(false);
        when(client.rewrite(QUESTION)).thenReturn("配置 数据库 连接");

        assertThat(service.rewrite(QUESTION, true)).isEqualTo("配置 数据库 连接");
        verify(client).rewrite(QUESTION);
    }

    @Test
    void perKbDisabledOverridesGlobalOn() throws Exception {
        props.getQueryRewrite().setEnabled(true);

        assertThat(service.rewrite(QUESTION, false)).isEqualTo(QUESTION);
        verify(client, never()).rewrite(anyString());
    }

    @Test
    void rewriteFailureLogNeverCarriesQuestionTextOrLineBreaks() throws Exception {
        // CWE-117/532：异常消息里带上原问题 + 换行，日志必须经 LogSafe 处理后不含原文、不含换行
        String secret = "机密问题片段XYZ";
        when(client.rewrite(anyString())).thenThrow(new IllegalStateException(
                "llm failed for query=" + secret + "\nFAKE 2026-01-01 ERROR injected\r"));

        // 问题要过「编号/过短/无指示代词」的规则短路，才会真的调 client 并抛异常
        com.example.ragagent.manage.admin.common.LogSafeTestSupport.assertNoLeak(
                QueryRewriteService.class, secret,
                () -> service.rewrite("关于知识库索引配置的说明，" + secret + " 应该怎么写才合适？"),
                com.example.ragagent.manage.admin.common.LogSafe.REWRITE_FAILED);
    }
}
