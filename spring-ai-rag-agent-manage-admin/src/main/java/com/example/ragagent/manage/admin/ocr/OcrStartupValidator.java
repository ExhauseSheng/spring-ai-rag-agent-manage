package com.example.ragagent.manage.admin.ocr;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * OCR 启动前置校验（P1.2-S39，fail fast）。
 *
 * <p>1) {@code app.ocr.enabled=true && app.ocr.evict-embedding=false} → 启动失败：
 * OCR 必须能驱逐 embedding，否则永远排不上显存，不能静默降级成“永不生效”。</p>
 *
 * <p>2) 8020 已被占用 → 启动失败：多半是上次崩溃/强杀留下的 Paddle 侧车（占 3214MiB）；
 * 盲目复用或静默占用都不允许，提示运维手动结束。仅在 OCR 开启时探测——
 * 关闭 OCR 的部署不得被一个残留进程拦住启动。</p>
 */
@Component
@Order(0)
public class OcrStartupValidator implements ApplicationRunner {

    static final String EVICT_DISABLED_MESSAGE =
            "OCR 必须能驱逐 embedding（app.ocr.evict-embedding=true），否则永远排不上显存";
    static final String PORT_OCCUPIED_MESSAGE =
            "检测到残留 OCR 侧车（端口 %d），请先手动结束后再启动";

    private final OcrProperties props;

    public OcrStartupValidator(OcrProperties props) {
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!props.isEnabled()) {
            return;
        }
        if (!props.isEvictEmbedding()) {
            throw new IllegalStateException(EVICT_DISABLED_MESSAGE);
        }
        assertPortFree(props.getPort());
    }

    private void assertPortFree(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        } catch (IOException e) {
            throw new IllegalStateException(String.format(PORT_OCCUPIED_MESSAGE, port), e);
        }
    }
}