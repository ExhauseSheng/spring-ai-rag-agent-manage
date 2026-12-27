package com.example.ragagent.manage.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * EPP 行为：只读 {@code spring.datasource.url}，命中线上库且未放行时抛错；
 * 放行/无 URL/隔离库均不抛。
 */
class LiveDbGuardEnvironmentPostProcessorTest {

    private static final SpringApplication APP = new SpringApplication();

    private static StandardEnvironment environment(String url, String allowFlag) {
        StandardEnvironment environment = new StandardEnvironment();
        if (url != null) {
            environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                    "testMap", Map.of("spring.datasource.url", url)));
        }
        if (allowFlag != null) {
            environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                    "testAllow", Map.of(LiveDbGuard.ALLOW_PROPERTY, allowFlag)));
        }
        return environment;
    }

    @Test
    void orderIsLowestPrecedence() {
        assertThat(new LiveDbGuardEnvironmentPostProcessor().getOrder())
                .isEqualTo(Ordered.LOWEST_PRECEDENCE);
    }

    @Test
    void liveDatabaseThrowsWithActionableMessage() {
        LiveDbGuardEnvironmentPostProcessor processor = new LiveDbGuardEnvironmentPostProcessor();

        assertThatThrownBy(() -> processor.postProcessEnvironment(
                environment("jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage", null), APP))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring_ai_rag_agent_manage")
                .hasMessageContaining("Flyway")
                .hasMessageContaining(LiveDbGuard.ALLOW_PROPERTY)
                .hasMessageContaining("DataSource");
    }

    @Test
    void allowFlagPasses() {
        LiveDbGuardEnvironmentPostProcessor processor = new LiveDbGuardEnvironmentPostProcessor();

        assertThatCode(() -> processor.postProcessEnvironment(
                environment("jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage", "true"), APP))
                .doesNotThrowAnyException();
    }

    @Test
    void missingUrlPasses() {
        LiveDbGuardEnvironmentPostProcessor processor = new LiveDbGuardEnvironmentPostProcessor();

        assertThatCode(() -> processor.postProcessEnvironment(environment(null, null), APP))
                .doesNotThrowAnyException();
    }

    @Test
    void isolatedDatabasePasses() {
        LiveDbGuardEnvironmentPostProcessor processor = new LiveDbGuardEnvironmentPostProcessor();

        assertThatCode(() -> processor.postProcessEnvironment(
                environment("jdbc:mysql://localhost:3306/b1a_1226?useUnicode=true", null), APP))
                .doesNotThrowAnyException();
    }
}