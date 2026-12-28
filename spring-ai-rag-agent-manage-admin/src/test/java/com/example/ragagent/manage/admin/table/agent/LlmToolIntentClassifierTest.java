package com.example.ragagent.manage.admin.table.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.ai.chat.model.ChatModel;

import com.example.ragagent.manage.admin.table.tool.TableToolProperties;
import com.example.ragagent.manage.admin.table.tool.ToolIntentClassifier.Verdict;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 意图 LLM 分类器：默认关、只给 caption/列名、1 次/超时、TABLE/NOT_TABLE 严格解析。
 */
class LlmToolIntentClassifierTest {

    private final TableToolProperties props = new TableToolProperties();
    private final ToolAgentServiceTest.ScriptedChatModel model =
            new ToolAgentServiceTest.ScriptedChatModel();

    @SuppressWarnings("unchecked")
    private LlmToolIntentClassifier classifier(ToolAgentServiceTest.ScriptedChatModel scripted) {
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(scripted);
        return new LlmToolIntentClassifier(props, provider, "deepseek");
    }

    private static TableHit hit() {
        return new TableHit(1001L, "一年级三班花名册", 0.9, 1,
                List.of(new ColumnSummary(0, "班级", "班级", "TEXT", "DIM", false),
                        new ColumnSummary(1, "姓名", "姓名", "TEXT", "TEXT", false),
                        new ColumnSummary(3, "金额", "金额", "MONEY", "MEASURE", false)),
                4, null, null);
    }

    @Test
    void disabledNeverCallsModel() {
        LlmToolIntentClassifier classifier = classifier(model);

        assertThat(classifier.isEnabled()).isFalse();
        assertThat(classifier.classify("一年级三班有多少人", List.of(hit())))
                .isEqualTo(Verdict.UNCERTAIN);
        assertThat(model.prompts).isEmpty();
    }

    @Test
    void enabledParsesTableAndNotTableTokens() {
        props.getIntentLlm().setEnabled(true);
        LlmToolIntentClassifier classifier = classifier(model);

        model.responses.add(ToolAgentServiceTest.text("TABLE"));
        assertThat(classifier.classify("一年级三班有多少人", List.of(hit())))
                .isEqualTo(Verdict.TABLE);
        // P2：maxTokens 必须 ≥64 且 DeepSeek 显式关 thinking（4 token 会被推理吃掉）
        assertThat(model.prompts.get(0).getOptions())
                .isInstanceOf(org.springframework.ai.deepseek.DeepSeekChatOptions.class);
        assertThat(model.prompts.get(0).getOptions().getMaxTokens()).isEqualTo(64);

        model.responses.add(ToolAgentServiceTest.text("NOT_TABLE"));
        assertThat(classifier.classify("今天天气如何", List.of(hit())))
                .isEqualTo(Verdict.NOT_TABLE);

        model.responses.add(ToolAgentServiceTest.text("不知道"));
        assertThat(classifier.classify("???", List.of(hit()))).isEqualTo(Verdict.UNCERTAIN);
    }

    @Test
    void promptCarriesOnlyCaptionsAndColumnsNoRowValues() {
        props.getIntentLlm().setEnabled(true);
        LlmToolIntentClassifier classifier = classifier(model);
        model.responses.add(ToolAgentServiceTest.text("TABLE"));

        classifier.classify("一年级三班有多少人", List.of(hit()));

        String content = model.prompts.get(0).getInstructions().stream()
                .map(message -> String.valueOf(message.getText()))
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(content).contains("一年级三班花名册", "班级", "姓名", "金额")
                .doesNotContain("张三", "003", "120.5");
    }

    @Test
    void timeoutFallsBackToUncertain() {
        props.getIntentLlm().setEnabled(true);
        props.getIntentLlm().setTimeoutMs(50);
        LlmToolIntentClassifier classifier = classifier(model);
        model.delayMs = 200;
        model.responses.add(ToolAgentServiceTest.text("TABLE"));

        assertThat(classifier.classify("一年级三班有多少人", List.of(hit())))
                .isEqualTo(Verdict.UNCERTAIN);
    }
}