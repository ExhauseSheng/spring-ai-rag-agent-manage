package com.example.ragagent.manage.admin.config;

import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * 把业务开关 {@code LLM_PROVIDER} 映射成 Spring AI 的官方选择器 {@code spring.ai.model.chat}
 * （P1.2-S47）。
 *
 * <p>Spring AI 各厂商 ChatModel 自动配置用 {@code @ConditionalOnProperty(name="spring.ai.model.chat",
 * havingValue="openai", matchIfMissing=true)} 二选一；而业务侧开关是 {@code app.llm.provider}
 * （qianfan/deepseek/ollama）。本处理器在配置加载后、自动配置评估前把两者对齐：</p>
 *
 * <pre>qianfan → openai（百度千帆 v2 走 OpenAI 兼容协议）
 * deepseek → deepseek
 * ollama   → ollama</pre>
 *
 * <p>业务代码不需要同时维护两个变量：设置 {@code LLM_PROVIDER} 即可完成切换。
 * 未填 provider 时默认 deepseek（与 application.yml 的 ${LLM_PROVIDER:deepseek} 一致）。</p>
 */
public class ChatProviderEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        // 只映射一次：若用户/其它配置已显式给出具体厂商选择器，尊重显式值
        // （application.yml 不再硬写 spring.ai.model.chat，由本类派生）
        String provider = environment.getProperty("app.llm.provider");
        if (provider == null || provider.isBlank()) {
            provider = environment.getProperty("LLM_PROVIDER");
        }
        String selector = toSelector(provider);
        environment.getPropertySources().addFirst(new MapPropertySource(
                "llmProviderSelector", Map.of("spring.ai.model.chat", selector)));
    }

    /** provider → Spring AI 选择器值；未知值原样传下去，由 ChatModelConfig 报可读错误。 */
    static String toSelector(String provider) {
        String p = (provider == null || provider.isBlank())
                ? "deepseek" : provider.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (p) {
            case "qianfan", "openai" -> "openai";
            default -> p;
        };
    }

    @Override
    public int getOrder() {
        // 在配置数据（application.yml / env）加载之后运行
        return Ordered.LOWEST_PRECEDENCE;
    }
}