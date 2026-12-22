package com.example.ragagent.manage.admin.config;

import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 对话模型开关（技术报告 §3.11 三条约束 / 附录 A.2-C4，V10 验证项）。
 *
 * <p><b>多 provider 共存机制</b>：pom 同时保留 qianfan(OpenAI) / deepseek / ollama 三个 starter；
 * 由 {@code spring.ai.model.chat=${LLM_PROVIDER}} 官方选择器决定**哪个厂商的
 * ChatModel 自动配置生效**（见 application.yml 注释）——同一时刻只存在一个
 * ChatModel 厂商 Bean，不存在双 Bean 歧义；本 @Primary Bean 再显式二选一返回，
 * 并对"开关与装配不一致"给出可读启动错误（如选 deepseek 却没配 Key）。</p>
 *
 * <p><b>环境语义</b>：provider 选择器由 {@code ChatProviderEnvironmentPostProcessor} 派生
 * （qianfan→openai）；<b>默认 deepseek</b>，qianfan 为可选。校验只针对<b>当前激活的
 * provider</b>——默认 deepseek 路径绝不因 QIANFAN_API_KEY 缺失/无效而启动失败。
 * qianfan 需要 QIANFAN_API_KEY、deepseek 需要 DEEPSEEK_API_KEY、ollama 不需要云端 Key。
 * embedding 始终走 Ollama，不受开关影响。</p>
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
                                     ObjectProvider<OllamaChatModel> ollamaChatModel,
                                     ObjectProvider<OpenAiChatModel> openAiChatModel,
                                     @Value("${spring.ai.openai.api-key:}") String qianfanApiKey,
                                     @Value("${spring.ai.openai.base-url:}") String qianfanBaseUrl,
                                     @Value("${spring.ai.openai.chat.options.model:}") String qianfanModel) {
        String p = (provider == null || provider.isBlank())
                ? "deepseek" : provider.trim().toLowerCase(Locale.ROOT);
        return switch (p) {
            case "qianfan" -> {
                // S47：百度千帆 v2（OpenAI 兼容）。Key 只读环境变量，启动校验不打印任何片段
                if (qianfanApiKey == null || qianfanApiKey.isBlank()) {
                    throw new IllegalStateException(
                            "LLM_PROVIDER=qianfan 但未配置 QIANFAN_API_KEY：请设置环境变量 QIANFAN_API_KEY，"
                                    + "或把 LLM_PROVIDER 改回 deepseek");
                }
                OpenAiChatModel model = openAiChatModel.getIfAvailable();
                if (model == null) {
                    throw new IllegalStateException(
                            "LLM_PROVIDER=qianfan 但 OpenAI 兼容 ChatModel 未装配："
                                    + "请确认 spring.ai.openai.base-url / chat.options.model 配置");
                }
                // S47：日志只打 base-url 与模型名，绝不打印 Key
                log.info("对话模型已装配：百度千帆（OpenAI 兼容）base-url={} model={}", qianfanBaseUrl, qianfanModel);
                yield model;
            }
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
                            "LLM_PROVIDER=deepseek 但 DeepSeek ChatModel 未装配：请配置环境变量 DEEPSEEK_API_KEY"
                                    + "，或改 LLM_PROVIDER=qianfan 使用百度千帆 / ollama 使用本机模型");
                }
                log.info("对话模型已装配：DeepSeek（默认，deepseek-chat）");
                yield model;
            }
            default -> throw new IllegalStateException(
                    "未知 LLM_PROVIDER=" + provider + "（仅支持 qianfan | deepseek | ollama）");
        };
    }
}
