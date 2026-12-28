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

    private static final java.util.concurrent.ExecutorService INTENT_POOL =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final org.springframework.core.task.AsyncTaskExecutor INTENT_EXECUTOR =
            new org.springframework.core.task.support.TaskExecutorAdapter(INTENT_POOL);

    @org.junit.jupiter.api.AfterAll
    static void shutdownPool() {
        INTENT_POOL.shutdownNow();
    }

    @SuppressWarnings("unchecked")
    private LlmToolIntentClassifier classifier(ToolAgentServiceTest.ScriptedChatModel scripted) {
        return classifier(scripted, INTENT_EXECUTOR);
    }

    @SuppressWarnings("unchecked")
    private LlmToolIntentClassifier classifier(ToolAgentServiceTest.ScriptedChatModel scripted,
                                               org.springframework.core.task.AsyncTaskExecutor executor) {
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(scripted);
        return new LlmToolIntentClassifier(props, provider, "deepseek", executor);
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

    @Test
    void saturatedExecutorReturnsUncertainWithoutModelCall() throws Exception {
        props.getIntentLlm().setEnabled(true);
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor =
                new org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(4);
        executor.setRejectedExecutionHandler(
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<?>> blockers = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {   // 1 worker + 4 queue
            blockers.add(executor.submit(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        LlmToolIntentClassifier classifier = classifier(model, executor);
        try {
            assertThat(classifier.classify("一年级三班有多少人", List.of(hit())))
                    .isEqualTo(Verdict.UNCERTAIN);
            assertThat(model.prompts).isEmpty();
        } finally {
            release.countDown();
            for (java.util.concurrent.Future<?> blocker : blockers) {
                blocker.get(2, java.util.concurrent.TimeUnit.SECONDS);
            }
            executor.shutdown();
        }
    }

    @Test
    void exhaustedBudgetReturnsUncertainWithoutModelCall() {
        props.getIntentLlm().setEnabled(true);
        long[] now = {0L};
        com.example.ragagent.manage.admin.table.tool.ToolBudget budget =
                new com.example.ragagent.manage.admin.table.tool.ToolBudget(4, 100L, 50L,
                        () -> now[0]);
        now[0] = 100L;
        LlmToolIntentClassifier classifier = classifier(model);

        Verdict verdict = com.example.ragagent.manage.admin.table.tool.ToolBudgetContext
                .runWith(budget, () -> classifier.classify("一年级三班有多少人", List.of(hit())));

        assertThat(verdict).isEqualTo(Verdict.UNCERTAIN);
        assertThat(model.prompts).isEmpty();
    }

    @Test
    void remainingBudgetShrinksTimeoutBelowPerCall() {
        props.getIntentLlm().setEnabled(true);
        long[] now = {0L};
        com.example.ragagent.manage.admin.table.tool.ToolBudget budget =
                new com.example.ragagent.manage.admin.table.tool.ToolBudget(4, 8_000L, 1_500L,
                        () -> now[0]);
        now[0] = 7_700L;   // 只剩 300ms
        model.delayMs = 500;
        model.responses.add(ToolAgentServiceTest.text("TABLE"));
        LlmToolIntentClassifier classifier = classifier(model);
        long startedAt = System.currentTimeMillis();

        Verdict verdict = com.example.ragagent.manage.admin.table.tool.ToolBudgetContext
                .runWith(budget, () -> classifier.classify("一年级三班有多少人", List.of(hit())));

        assertThat(verdict).isEqualTo(Verdict.UNCERTAIN);
        assertThat(System.currentTimeMillis() - startedAt).isLessThan(1_000);
    }

    @Test
    void classifierPropagatesAndRestoresSecurityContext() throws Exception {
        props.getIntentLlm().setEnabled(true);
        java.util.concurrent.ExecutorService single =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        org.springframework.core.task.AsyncTaskExecutor executor =
                new org.springframework.core.task.support.TaskExecutorAdapter(single);
        org.springframework.security.core.context.SecurityContextHolder.getContext()
                .setAuthentication(new org.springframework.security.authentication
                        .TestingAuthenticationToken(1L, "n/a",
                        List.of(new org.springframework.security.core.authority
                                .SimpleGrantedAuthority("ROLE_ADMIN"))));
        java.util.concurrent.atomic.AtomicReference<Boolean> workerSawAuth =
                new java.util.concurrent.atomic.AtomicReference<>(false);
        ChatModel recording = mock(ChatModel.class);
        when(recording.call(any(org.springframework.ai.chat.prompt.Prompt.class))).thenAnswer(invocation -> {
            workerSawAuth.set(org.springframework.security.core.context.SecurityContextHolder
                    .getContext().getAuthentication() != null);
            return ToolAgentServiceTest.text("TABLE");
        });
        LlmToolIntentClassifier classifier = new LlmToolIntentClassifier(props,
                provider(recording), "deepseek", executor);
        try {
            assertThat(classifier.classify("一年级三班有多少人", List.of(hit())))
                    .isEqualTo(Verdict.TABLE);
            assertThat(workerSawAuth.get()).isTrue();

            java.util.concurrent.atomic.AtomicReference<String> after =
                    new java.util.concurrent.atomic.AtomicReference<>();
            executor.submit(() -> after.set(String.valueOf(
                    org.springframework.security.core.context.SecurityContextHolder
                            .getContext().getAuthentication())))
                    .get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(after.get()).isEqualTo("null");   // finally 已还原
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
            single.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<ChatModel> provider(ChatModel model) {
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);
        return provider;
    }
}