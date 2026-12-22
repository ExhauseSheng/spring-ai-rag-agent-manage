package com.example.ragagent.manage.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.ObjectProvider;

import com.example.ragagent.manage.admin.gpu.GpuProperties;

/**
 * P1.2-S41 §7：显卡开关与 S47 对话模型开关完全正交。
 *
 * <p>翻转 {@code GPU_ENABLED} 不改变 ChatModel 选择；同时用反射守住签名，
 * 防止将来把 {@code app.gpu.*} 类型耦合进对话模型选择方法。</p>
 */
class ChatModelGpuOrthogonalityTest {

    @SuppressWarnings("unchecked")
    @Test
    void gpuToggleDoesNotChangeDeepSeekSelection() throws Exception {
        ChatModelConfig config = new ChatModelConfig();
        DeepSeekChatModel deepseek = mock(DeepSeekChatModel.class);
        ObjectProvider<DeepSeekChatModel> deepseekProvider = mock(ObjectProvider.class);
        ObjectProvider<OllamaChatModel> ollamaProvider = mock(ObjectProvider.class);
        ObjectProvider<OpenAiChatModel> openAiProvider = mock(ObjectProvider.class);
        when(deepseekProvider.getIfAvailable()).thenReturn(deepseek);

        GpuProperties gpu = new GpuProperties();
        gpu.setEnabled(true);
        ChatModel whenGpuOn = config.answerChatModel(
                "deepseek", deepseekProvider, ollamaProvider, openAiProvider, "", "", "");
        gpu.setEnabled(false);
        ChatModel whenGpuOff = config.answerChatModel(
                "deepseek", deepseekProvider, ollamaProvider, openAiProvider, "", "", "");

        assertThat(whenGpuOn).isSameAs(deepseek);
        assertThat(whenGpuOff).isSameAs(deepseek);

        boolean gpuParameter = Arrays.stream(ChatModelConfig.class.getMethod("answerChatModel",
                        String.class, ObjectProvider.class, ObjectProvider.class, ObjectProvider.class,
                        String.class, String.class, String.class)
                .getParameterTypes())
                .anyMatch(t -> t.getPackageName().startsWith("com.example.ragagent.manage.admin.gpu"));
        assertThat(gpuParameter).as("ChatModel 选择不得依赖 app.gpu.*").isFalse();
    }
}