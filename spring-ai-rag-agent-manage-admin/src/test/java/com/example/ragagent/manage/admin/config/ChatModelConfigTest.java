package com.example.ragagent.manage.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.ObjectProvider;

/** S47：多厂商对话模型开关（qianfan 默认 / deepseek / ollama），启动校验不打印 Key。 */
class ChatModelConfigTest {

    private static ObjectProvider<OpenAiChatModel> openAi(OpenAiChatModel model) {
        @SuppressWarnings("unchecked")
        ObjectProvider<OpenAiChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);
        return provider;
    }

    private static ObjectProvider<DeepSeekChatModel> deepSeek(DeepSeekChatModel model) {
        @SuppressWarnings("unchecked")
        ObjectProvider<DeepSeekChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);
        return provider;
    }

    private static ObjectProvider<OllamaChatModel> ollama(OllamaChatModel model) {
        @SuppressWarnings("unchecked")
        ObjectProvider<OllamaChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);
        return provider;
    }

    private ChatModelConfig config() {
        return new ChatModelConfig();
    }

    @Test
    void qianfanRequiresApiKeyWithActionableMessage() {
        assertThatThrownBy(() -> config().answerChatModel("qianfan",
                deepSeek(mock(DeepSeekChatModel.class)), ollama(mock(OllamaChatModel.class)),
                openAi(mock(OpenAiChatModel.class)), "  ", "https://qianfan.baidubce.com/v2",
                "deepseek-v4.1-flash-1214"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QIANFAN_API_KEY")
                .hasMessageContaining("LLM_PROVIDER 改回 deepseek");
    }

    @Test
    void qianfanUsesOpenAiChatModel() {
        OpenAiChatModel model = mock(OpenAiChatModel.class);

        assertThat(config().answerChatModel("qianfan",
                deepSeek(mock(DeepSeekChatModel.class)), ollama(mock(OllamaChatModel.class)),
                openAi(model), "test-fake-key", "https://qianfan.baidubce.com/v2",
                "deepseek-v4.1-flash-1214")).isSameAs(model);
    }

    @Test
    void deepseekStillSelectableAsFallback() {
        DeepSeekChatModel model = mock(DeepSeekChatModel.class);

        assertThat(config().answerChatModel("deepseek",
                deepSeek(model), ollama(mock(OllamaChatModel.class)),
                openAi(mock(OpenAiChatModel.class)), "", "", "")).isSameAs(model);
    }

    @Test
    void defaultProviderIsDeepSeekAndNeverValidatesQianfanKey() {
        // S47 回退：不设 LLM_PROVIDER 时必须走 deepseek，且不因 QIANFAN_API_KEY 缺失/无效而失败
        DeepSeekChatModel model = mock(DeepSeekChatModel.class);

        assertThat(config().answerChatModel(null,
                deepSeek(model), ollama(mock(OllamaChatModel.class)),
                openAi(mock(OpenAiChatModel.class)), "", "", "")).isSameAs(model);
        assertThat(config().answerChatModel("  ",
                deepSeek(model), ollama(mock(OllamaChatModel.class)),
                openAi(mock(OpenAiChatModel.class)), "", "", "")).isSameAs(model);
    }

    @Test
    void unknownProviderFailsWithSupportedList() {
        assertThatThrownBy(() -> config().answerChatModel("baidu",
                deepSeek(mock(DeepSeekChatModel.class)), ollama(mock(OllamaChatModel.class)),
                openAi(mock(OpenAiChatModel.class)), "k", "", ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qianfan | deepseek | ollama");
    }
}