package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P2：launcher 启动前必须固化/校验子进程环境；缺失一律 fail-fast，
 * 错误文案必须含可 grep 的 `OCR_SIDECAR_ENV_INVALID`。
 */
class OcrSidecarEnvTest {

    @TempDir
    Path temp;

    private Path python() throws Exception {
        Path p = temp.resolve("python.exe");
        return Files.exists(p) ? p : Files.createFile(p);
    }

    private Path cudnn() throws Exception {
        Path lib = Files.createDirectories(temp.resolve("torch").resolve("lib"));
        Path cublas = lib.resolve("cublas64_12.dll");
        if (!Files.exists(cublas)) {
            Files.createFile(cublas);
        }
        return lib;
    }

    private Path script() throws Exception {
        Path p = temp.resolve("serve_ocr.py");
        return Files.exists(p) ? p : Files.createFile(p);
    }

    @Test
    void validEnvResolvesAbsolutePaths() throws Exception {
        OcrSidecarLauncher.SidecarEnv env = OcrSidecarLauncher.resolveEnv(
                python().toString(), cudnn().toString(), script().toString(), temp.toString());

        assertThat(env.python()).isEqualTo(python().toAbsolutePath().normalize().toString());
        assertThat(env.cudnnDir()).isEqualTo(cudnn().toAbsolutePath().normalize().toString());
        assertThat(env.script()).isEqualTo(script().toAbsolutePath().normalize().toString());
    }

    @Test
    void missingPythonFailsFastWithGrepCode() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                "", cudnn().toString(), script().toString(), temp.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("python-path");
    }

    @Test
    void relativePythonIsRejected() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                "python.exe", cudnn().toString(), script().toString(), temp.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("绝对路径");
    }

    @Test
    void missingCudnnDirFailsFastWithGrepCode() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), temp.resolve("no-such-cudnn").toString(),
                script().toString(), temp.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("cuDNN 目录不存在");
    }

    @Test
    void blankCudnnFallsBackToTempAndIsChecked() throws Exception {
        Path defaultLib = Files.createDirectories(temp.resolve(
                Path.of("p1poc-gpu", "Lib", "site-packages", "torch", "lib")));
        Files.createFile(defaultLib.resolve("cublas64_12.dll"));
        OcrSidecarLauncher.SidecarEnv env = OcrSidecarLauncher.resolveEnv(
                python().toString(), "", script().toString(), temp.toString());
        assertThat(env.cudnnDir()).isEqualTo(defaultLib.toAbsolutePath().normalize().toString());
    }

    @Test
    void missingCublasFailsFastWithGrepCode() throws Exception {
        Path lib = Files.createDirectories(temp.resolve("no-cublas").resolve("lib"));
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), lib.toString(), script().toString(), temp.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("cublas64_12.dll");
    }

    @Test
    void missingScriptFailsFast() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), cudnn().toString(),
                temp.resolve("no-such-script.py").toString(), temp.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("script-path");
    }
}