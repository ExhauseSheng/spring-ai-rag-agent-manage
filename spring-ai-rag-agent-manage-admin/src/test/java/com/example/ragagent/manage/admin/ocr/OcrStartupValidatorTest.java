package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContextException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.sun.net.httpserver.HttpServer;

/**
 * 批 3-A：启动校验只改判断内容、不改机制（SmartLifecycle + phase=MAX-4096）。
 *
 * <p>fake 恒 UP；remote 用 JDK HttpServer 起本地桩（断网可跑）：探活失败且
 * health-required=true ⇒ 上下文 refresh 失败（应用不进入可服务状态），false ⇒ 起得来。</p>
 */
class OcrStartupValidatorTest {

    private static AnnotationConfigApplicationContext context(OcrProperties props) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(OcrProperties.class, () -> props);
        ctx.registerBean(OcrStartupValidator.class, () -> new OcrStartupValidator(props));
        return ctx;
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static HttpServer healthStub(int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void phasePrecedesWebServerAndLifecycleStateIsHonest() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.FAKE);
        OcrStartupValidator validator = new OcrStartupValidator(props);

        assertThat(validator.getPhase()).isEqualTo(Integer.MAX_VALUE - 4096);
        assertThat(validator.getPhase()).isLessThan(Integer.MAX_VALUE - 2048);
        assertThat(validator.isAutoStartup()).isTrue();
        assertThat(validator.isRunning()).isFalse();

        validator.start();
        assertThat(validator.isRunning()).isTrue();
        validator.stop();
        assertThat(validator.isRunning()).isFalse();
    }

    @Test
    void fakeModeAlwaysStartsWithoutAnyEndpoint() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.FAKE);
        props.setEndpoint("");

        try (AnnotationConfigApplicationContext ctx = context(props)) {
            assertThatCode(ctx::refresh).doesNotThrowAnyException();
            assertThat(ctx.isActive()).isTrue();
            assertThat(ctx.getBean(OcrStartupValidator.class).isRunning()).isTrue();
        }
    }

    @Test
    void remoteModeFailsFastWhenEndpointMissing() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint("");

        try (AnnotationConfigApplicationContext ctx = context(props)) {
            assertThatThrownBy(ctx::refresh)
                    .isInstanceOf(ApplicationContextException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage(OcrProperties.MISSING_ENDPOINT_MESSAGE);
            assertThat(ctx.isActive()).isFalse();
        }
    }

    @Test
    void offModeStartsWithoutProbingAnyEndpoint() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.OFF);
        props.setEndpoint(""); // 若 OFF 仍探活，空端点会直接失败

        try (AnnotationConfigApplicationContext ctx = context(props)) {
            assertThatCode(ctx::refresh).doesNotThrowAnyException();
            assertThat(ctx.getBean(OcrStartupValidator.class).isRunning()).isTrue();
            assertThat(props.isEnabled()).isFalse();
        }
    }

    @Test
    void visionDefaultFailsFastUntilAdapterLands() {
        OcrProperties props = new OcrProperties(); // 默认 mode=vision

        try (AnnotationConfigApplicationContext ctx = context(props)) {
            assertThatThrownBy(ctx::refresh)
                    .isInstanceOf(ApplicationContextException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage(OcrProperties.VISION_NOT_READY_MESSAGE);
            assertThat(ctx.isActive()).isFalse();
        }
    }

    @Test
    void remoteModeStartsWhenHealthStubIsUp() throws Exception {
        HttpServer stub = healthStub(200);
        try {
            OcrProperties props = new OcrProperties();
            props.setMode(OcrProperties.Mode.REMOTE);
            props.setEndpoint("http://127.0.0.1:" + stub.getAddress().getPort());

            try (AnnotationConfigApplicationContext ctx = context(props)) {
                assertThatCode(ctx::refresh).doesNotThrowAnyException();
                assertThat(ctx.getBean(OcrStartupValidator.class).isRunning()).isTrue();
            }
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void remoteModeFailsFastWhenUnreachableAndHealthRequired() throws Exception {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint("http://127.0.0.1:" + closedPort());
        props.setHealthRequired(true);

        try (AnnotationConfigApplicationContext ctx = context(props)) {
            assertThatThrownBy(ctx::refresh)
                    .isInstanceOf(ApplicationContextException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("OCR remote 端点不可达：" + props.getEndpoint()
                            + "（app.ocr.health-required=true）");
            assertThat(ctx.isActive()).isFalse();
        }
    }

    @Test
    void remoteModeStartsWithWarnWhenUnreachableAndHealthNotRequired() throws Exception {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint("http://127.0.0.1:" + closedPort());
        props.setHealthRequired(false);

        try (AnnotationConfigApplicationContext ctx = context(props)) {
            assertThatCode(ctx::refresh).doesNotThrowAnyException();
            assertThat(ctx.getBean(OcrStartupValidator.class).isRunning()).isTrue();
        }
    }
}