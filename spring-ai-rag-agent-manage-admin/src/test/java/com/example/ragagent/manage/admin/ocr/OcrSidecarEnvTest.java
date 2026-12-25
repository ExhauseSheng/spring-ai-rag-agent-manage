package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P2/P6：launcher 启动前必须固化/校验子进程环境；缺失一律 fail-fast，
 * 错误文案含 `OCR_SIDECAR_ENV_INVALID`。P6 起默认 cuDNN 目录是固定目录
 * `D:/Models/paddle-cuda-libs`（绝不回落 %TEMP%），且 10 个 DLL 必须齐全。
 */
class OcrSidecarEnvTest {

    @TempDir
    Path temp;

    private Path python() throws Exception {
        Path p = temp.resolve("python.exe");
        return Files.exists(p) ? p : Files.createFile(p);
    }

    private Path cudnn() throws Exception {
        return createLib(temp.resolve("cudnn-lib"), List.of());
    }

    private Path cudnnWithout(String missing) throws Exception {
        return createLib(temp.resolve("cudnn-lib-" + missing), List.of(missing));
    }

    private static Path createLib(Path dir, List<String> missing) throws Exception {
        Files.createDirectories(dir);
        List<String> skip = new ArrayList<>(missing);
        for (String dll : OcrSidecarLauncher.REQUIRED_CUDNN_DLLS) {
            if (!skip.contains(dll)) {
                Path p = dir.resolve(dll);
                if (!Files.exists(p)) {
                    Files.createFile(p);
                }
            }
        }
        return dir;
    }

    private Path script() throws Exception {
        Path p = temp.resolve("serve_ocr.py");
        return Files.exists(p) ? p : Files.createFile(p);
    }

    @Test
    void validEnvResolvesAbsolutePaths() throws Exception {
        OcrSidecarLauncher.SidecarEnv env = OcrSidecarLauncher.resolveEnv(
                python().toString(), cudnn().toString(), "", script().toString());

        assertThat(env.python()).isEqualTo(python().toAbsolutePath().normalize().toString());
        assertThat(env.cudnnDir()).isEqualTo(cudnn().toAbsolutePath().normalize().toString());
        assertThat(env.script()).isEqualTo(script().toAbsolutePath().normalize().toString());
    }

    @Test
    void missingPythonFailsFastWithGrepCode() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                "", cudnn().toString(), "", script().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("python-path");
    }

    @Test
    void relativePythonIsRejected() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                "python.exe", cudnn().toString(), "", script().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("绝对路径");
    }

    @Test
    void missingCudnnDirFailsFastWithGrepCode() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), temp.resolve("no-such-cudnn").toString(), "",
                script().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("cuDNN 目录不存在");
    }

    @Test
    void blankExplicitCudnnUsesConfiguredFixedDefaultDir() throws Exception {
        Path fixedDefault = createLib(temp.resolve("fixed-default"), List.of());
        OcrSidecarLauncher.SidecarEnv env = OcrSidecarLauncher.resolveEnv(
                python().toString(), "", fixedDefault.toString(), script().toString());
        assertThat(env.cudnnDir()).isEqualTo(fixedDefault.toAbsolutePath().normalize().toString());
    }

    @Test
    void explicitCudnnOverridesFixedDefault() throws Exception {
        Path explicit = createLib(temp.resolve("explicit"), List.of());
        Path fixedDefault = createLib(temp.resolve("default-unused"), List.of());
        OcrSidecarLauncher.SidecarEnv env = OcrSidecarLauncher.resolveEnv(
                python().toString(), explicit.toString(), fixedDefault.toString(),
                script().toString());
        assertThat(env.cudnnDir()).isEqualTo(explicit.toAbsolutePath().normalize().toString());
    }

    @Test
    void missingCublasFailsFastWithGrepCode() throws Exception {
        Path lib = cudnnWithout("cublas64_12.dll");
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), lib.toString(), "", script().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("cublas64_12.dll");
    }

    @Test
    void missingHeuristicDllFailsFastWithFileName() throws Exception {
        Path lib = cudnnWithout("cudnn_heuristic64_9.dll");
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), lib.toString(), "", script().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("cudnn_heuristic64_9.dll");
    }

    @Test
    void missingScriptFailsFast() throws Exception {
        assertThatThrownBy(() -> OcrSidecarLauncher.resolveEnv(
                python().toString(), cudnn().toString(), "",
                temp.resolve("no-such-script.py").toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR_SIDECAR_ENV_INVALID")
                .hasMessageContaining("script-path");
    }

    @Test
    void propertiesDefaultIsFixedDirNotTemp() {
        String dir = new OcrProperties().getCudnnDefaultDir();
        assertThat(dir).isEqualTo("D:/Models/paddle-cuda-libs");
        assertThat(dir.toUpperCase()).doesNotContain("TEMP");
    }
}