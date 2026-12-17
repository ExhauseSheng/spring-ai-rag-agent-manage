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
        props.getQueryRewrite().setCacheSize(2);
        QueryRewriteService small = new QueryRewriteService(props, client);
        when(client.rewrite(anyString())).thenReturn("改写结果");

        small.rewrite("请问这个功能应该怎么弄呢甲？");
        small.rewrite("请问这个功能应该怎么弄呢乙？");
        small.rewrite("请问这个功能应该怎么弄呢丙？");

        assertThat(small.cacheSize()).isEqualTo(2);
    }
}