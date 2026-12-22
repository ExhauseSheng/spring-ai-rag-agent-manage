package com.example.ragagent.manage.admin.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** S47：LLM_PROVIDER → spring.ai.model.chat 选择器映射。 */
class ChatProviderEnvironmentPostProcessorTest {

    @Test
    void mapsQianfanToOpenAiSelector() {
        assertThat(ChatProviderEnvironmentPostProcessor.toSelector("qianfan")).isEqualTo("openai");
        assertThat(ChatProviderEnvironmentPostProcessor.toSelector(" QIANFAN ")).isEqualTo("openai");
        assertThat(ChatProviderEnvironmentPostProcessor.toSelector(null)).isEqualTo("deepseek");
    }

    @Test
    void keepsDeepSeekAndOllama() {
        assertThat(ChatProviderEnvironmentPostProcessor.toSelector("deepseek")).isEqualTo("deepseek");
        assertThat(ChatProviderEnvironmentPostProcessor.toSelector("ollama")).isEqualTo("ollama");
    }

    @Test
    void unknownPassesThroughForReadableStartupError() {
        assertThat(ChatProviderEnvironmentPostProcessor.toSelector("baidu")).isEqualTo("baidu");
    }
}