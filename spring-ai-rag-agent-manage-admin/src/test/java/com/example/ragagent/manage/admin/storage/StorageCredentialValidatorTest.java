package com.example.ragagent.manage.admin.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.example.ragagent.manage.admin.config.StorageConfig;

/**
 * SEC-04 单测：MinIO 默认凭证移除；非 local/e2e profile 下缺凭证/弱默认 fail-fast。
 */
class StorageCredentialValidatorTest {

    private static StorageProperties props(String type, String access, String secret) {
        StorageProperties p = new StorageProperties();
        p.setType(type);
        p.getMinio().setAccessKey(access);
        p.getMinio().setSecretKey(secret);
        return p;
    }

    @Test
    void productionMinioRejectsBlankCredentials() {
        assertThatThrownBy(() -> StorageCredentialValidator.validate(
                props("minio", null, null), List.of("prod")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MINIO_ACCESS_KEY")
                .hasMessageContaining("MINIO_SECRET_KEY");
    }

    @Test
    void productionMinioRejectsMinioadminDefaults() {
        assertThatThrownBy(() -> StorageCredentialValidator.validate(
                props("minio", "minioadmin", "minioadmin"), List.of("prod")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("minioadmin");
        assertThatThrownBy(() -> StorageCredentialValidator.validate(
                props("minio", "real-ak", "minioadmin"), List.of()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void productionMinioAcceptsStrongCredentials() {
        StorageCredentialValidator.validate(
                props("minio", "real-ak-123", "real-sk-456"), List.of("prod"));
    }

    @Test
    void localAndE2eAllowMinioadmin() {
        StorageCredentialValidator.validate(
                props("minio", "minioadmin", "minioadmin"), List.of("local"));
        StorageCredentialValidator.validate(
                props("minio", "minioadmin", "minioadmin"), List.of("e2e"));
    }

    @Test
    void localTypeDoesNotRequireMinioCredentials() {
        StorageCredentialValidator.validate(props("local", null, null), List.of("prod"));
    }

    @Test
    void startupContextFailsForProductionMinioWithoutCredentials() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(StorageConfig.class)
                .withPropertyValues(
                        "app.storage.type=minio",
                        "app.storage.minio.access-key=",
                        "app.storage.minio.secret-key=");
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("MINIO_ACCESS_KEY");
                });
    }
}