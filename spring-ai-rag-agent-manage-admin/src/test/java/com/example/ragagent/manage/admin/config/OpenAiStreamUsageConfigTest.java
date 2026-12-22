package com.example.ragagent.manage.admin.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mock.env.MockEnvironment;

/**
 * S47：流式 usage 必须真被请求（{@code spring.ai.openai.chat.stream-options.include-usage: true}），
 * 否则流式末帧不带 usage、qa_usage 的 token/花费恒为 0。
 *
 * <p>两层断言：① application.yml 文本含该键（<b>顶层</b>规范路径）；
 * ② 真绑定——断言 autoconfig 真正交给模型的 {@code properties.toOptions()} 带上
 * includeUsage（只构造属性，不发网络请求）。</p>
 *
 * <p>注意：{@code OpenAiChatProperties} 同时有顶层 {@code streamOptions} 与嵌套
 * {@code options.streamOptions}；autoconfig 用的是 {@code toOptions()}，只断言顶层 getter
 * 是假绿。yml 也必须写顶层路径，避免被嵌套 bag 遮蔽。</p>
 */
class OpenAiStreamUsageConfigTest {

    private static final String KEY = "spring.ai.openai.chat.stream-options.include-usage";

    @Test
    void applicationYmlRequestsStreamUsageForOpenAi() throws Exception {
        String yaml = Files.readString(
                Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("app-yml", new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));

        assertThat(sources).isNotEmpty();
        assertThat(sources.get(0).getProperty(KEY))
                .as("流式必须请求 include_usage（顶层路径），否则 usage 恒为 null")
                .isEqualTo(Boolean.TRUE);
        // 旧路径（被 options 嵌套 bag 遮蔽）不得再出现
        assertThat(sources.get(0).getProperty(
                "spring.ai.openai.chat.options.stream-options.include-usage"))
                .as("不要再用嵌套 options.stream-options 路径")
                .isNull();
        // 未做占位符解析，断言原始字符串含默认基址（路径必须带 /v2）
        assertThat(String.valueOf(sources.get(0).getProperty("spring.ai.openai.base-url")))
                .contains("https://qianfan.baidubce.com/v2");
    }

    @Test
    void streamUsageActuallyReachesToOptions() {
        // 真绑定：Boot Binder 构造属性 → toOptions() 是 autoconfig 交给模型的那份
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.ai.openai.api-key", "test-fake-key")
                .withProperty("spring.ai.openai.base-url", "https://qianfan.baidubce.com/v2")
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4.1-flash-1214")
                .withProperty(KEY, "true");

        OpenAiChatProperties properties = Binder.get(env)
                .bind("spring.ai.openai.chat", Bindable.of(OpenAiChatProperties.class))
                .orElseGet(OpenAiChatProperties::new);

        assertThat(properties.toOptions().getStreamOptions())
                .as("toOptions() 必须带上 include_usage（autoconfig 真正交给模型的那份）")
                .isNotNull();
        assertThat(properties.toOptions().getStreamOptions().includeUsage()).isTrue();
    }
}