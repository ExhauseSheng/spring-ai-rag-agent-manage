package com.example.ragagent.manage.admin.config;

import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 对话模型开关（技术报告 §3.11 三条约束 / 附录 A.2-C4，V10 验证项）。
 *
 * <p><b>双 provider 共存机制</b>：pom 同时保留 deepseek 与 ollama 两个 starter；
 * 由 {@code spring.ai.model.chat=${LLM_PROVIDER}} 官方选择器决定**哪个厂商的
 * ChatModel 自动配置生效**（见 application.yml 注释）——同一时刻只存在一个
 * ChatModel 厂商 Bean，不存在双 Bean 歧义；本 @Primary Bean 再显式二选一返回，
 * 并对"开关与装配不一致"给出可读启动错误（如选 deepseek 却没配 Key）。</p>
 *
 * <p><b>环境语义</b>：LLM_PROVIDER=ollama 时 DeepSeek 自动配置不激活 →
 * 无需 DEEPSEEK_API_KEY（A.2 环境前置）；embedding 始终走 Ollama，不受开关影响。</p>
 *
 * <p>业务代码只依赖 {@link ChatModel}/{@code ChatClient} 抽象与通用 ChatOptions，
 * 不出现任何厂商专有类型（约束 2：为将来换云端模型留缝）。</p>
 */
@Configuration
public class ChatModelConfig {

    private static final Logger log = LoggerFactory.getLogger(ChatModelConfig.class);

    @Bean
    @Primary
    public ChatModel answerChatModel(@Value("${app.llm.provider:deepseek}") String provider,
                                     ObjectProvider<DeepSeekChatModel> deepSeekChatModel,
                                     ObjectProvider<OllamaChatModel> ollamaChatModel) {
        String p = provider == null ? "deepseek" : provider.trim().toLowerCase(Locale.ROOT);
        return switch (p) {
            case "ollama" -> {
                OllamaChatModel model = ollamaChatModel.getIfAvailable();
                if (model == null) {
                    throw new IllegalStateException(
                            "LLM_PROVIDER=ollama 但 Ollama ChatModel 未装配：请确认 spring.ai.model.chat=ollama 与 spring.ai.ollama 配置");
                }
                log.info("对话模型已装配：Ollama（LLM_PROVIDER=ollama，本机 qwen3:8b）");
                yield model;
            }
            case "deepseek" -> {
                DeepSeekChatModel model = deepSeekChatModel.getIfAvailable();
                if (model == null) {
                    throw new IllegalStateException(
                            "LLM_PROVIDER=deepseek 但 DeepSeek ChatModel 未装配：请配置环境变量 DEEPSEEK_API_KEY（默认对话方）"
                                    + "，或改 LLM_PROVIDER=ollama 使用本机模型");
                }
                log.info("对话模型已装配：DeepSeek（默认，deepseek-chat）");
                yield model;
            }
            default -> throw new IllegalStateException(
                    "未知 LLM_PROVIDER=" + provider + "（仅支持 deepseek | ollama）");
        };
    }
}