package com.example.ragagent.manage.admin.gpu;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

/**
 * 通过 {@code nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits} 读空闲显存。
 *
 * <p>只在后台探测线程里调用；{@code waitFor(timeout)} 超时即 destroy，绝不让请求线程等待。
 * 多卡机器取第一行（当前 sidecar 固定用默认卡 0）。</p>
 */
@Component
public class NvidiaSmiVramProbe implements HostVramProbe {

    private final long timeoutMs;

    public NvidiaSmiVramProbe(GpuProperties props) {
        this.timeoutMs = props.getHostProbeTimeoutMs();
    }

    @Override
    public Integer freeMib() {
        Process process = null;
        try {
            process = new ProcessBuilder("nvidia-smi", "--query-gpu=memory.free",
                    "--format=csv,noheader,nounits")
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                return null;
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return parseFreeMib(output.lines().findFirst().orElse(""));
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /** 解析 nvidia-smi 单行输出；非数字（N/A / 空）返回 null。 */
    static Integer parseFreeMib(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(trimmed);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}