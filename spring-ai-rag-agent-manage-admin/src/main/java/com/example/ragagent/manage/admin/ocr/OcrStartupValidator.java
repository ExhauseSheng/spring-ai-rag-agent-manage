package com.example.ragagent.manage.admin.ocr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * OCR 启动前置校验（P1.2-S39；批 3-A 改语义、不改机制）。
 *
 * <p><b>时序不动</b>：仍是 {@link SmartLifecycle}，phase = {@link #PHASE}
 *（{@code Integer.MAX_VALUE - 4096}，小于 Boot {@code WebServerStartStopLifecycle} 的
 * {@code MAX-2048} ⇒ 升序启动时先于 Web 服务器执行），失败会让上下文 refresh 失败
 *（应用不进入可服务状态）。</p>
 *
 * <p><b>判断内容改了</b>（侧车/python/GPU 退役）：
 * <ul>
 *   <li>{@code mode=off}：运维一键关停 —— 不探活、恒 UP；上传入口由 isEnabled 拦成 400；</li>
 *   <li>{@code mode=fake}：恒 UP（内置 fake，零 GPU/零联网/零端口），日志 device=fake；</li>
 *   <li>{@code mode=remote}：{@code app.ocr.endpoint} 为空 ⇒ 启动失败；否则
 *       {@code GET endpoint/health}（3s 超时）：不可达且 {@code health-required=true} ⇒
 *       启动失败，{@code false} ⇒ WARN 后继续。日志 device=remote（不再谎报 cuda）；</li>
 *   <li>{@code mode=vision}（默认主线）：配置由 {@code OcrEngineConfig} 校验（缺 api-key/
 *       base-url/model 即启动失败）；这里不探活、不发任何云端请求（省钱红线）。</li>
 * </ul></p>
 */
@Component
public class OcrStartupValidator implements SmartLifecycle {

    /**
     * 早于 Web 服务器启动（Boot 4 {@code WebServerStartStopLifecycle} = {@code MAX-2048}、
     * 优雅停机 = {@code MAX-1024}）；升序启动 ⇒ 必须比 MAX-2048 小。**本值不要改。**
     */
    static final int PHASE = Integer.MAX_VALUE - 4096;

    private static final Logger log = LoggerFactory.getLogger(OcrStartupValidator.class);

    /** remote 启动探活超时（派单口径：3s）。 */
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3);

    private final OcrProperties props;
    private final HttpClient http;
    private volatile boolean running;

    public OcrStartupValidator(OcrProperties props) {
        this.props = props;
        this.http = HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build();
    }

    @Override
    public void start() {
        if (props.getMode() == OcrProperties.Mode.OFF) {
            // A3：运维一键关停 —— 不探活、恒"可启动"；上传入口由 isEnabled 拦成 400。
            log.info("OCR 启动校验：mode=off device=none（OCR 已关闭，不探活）");
            running = true;
            return;
        }
        if (props.getMode() == OcrProperties.Mode.FAKE) {
            log.info("OCR 启动校验：mode=fake device=fake（内置 fake，恒 UP）");
            running = true;
            return;
        }
        if (props.getMode() == OcrProperties.Mode.VISION) {
            // 配置合法性由 OcrEngineConfig 在装配时校验；这里绝不发云端请求（省钱红线）。
            log.info("OCR 启动校验：mode=vision device=vision（配置装配校验，不探活）");
            running = true;
            return;
        }
        String endpoint = props.getEndpoint();
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException(OcrProperties.MISSING_ENDPOINT_MESSAGE);
        }
        if (probeRemote(endpoint)) {
            log.info("OCR 启动校验：mode=remote device=remote endpoint={} UP", endpoint);
            running = true;
            return;
        }
        if (props.isHealthRequired()) {
            throw new IllegalStateException(
                    "OCR remote 端点不可达：" + endpoint + "（app.ocr.health-required=true）");
        }
        log.warn("OCR 启动校验：mode=remote device=remote endpoint={} 不可达"
                        + "（app.ocr.health-required=false，继续启动；首次识别将失败）", endpoint);
        running = true;
    }

    private boolean probeRemote(String endpoint) {
        String base = endpoint.strip();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/health"))
                    .timeout(PROBE_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("OCR remote 探活失败 endpoint={} reason={}", endpoint, e.getMessage());
            return false;
        }
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }
}