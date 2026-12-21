package com.example.ragagent.manage.admin.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** S43：客户端断开（AsyncRequestNotUsableException）降为 DEBUG，不打 ERROR、不抛。 */
class GlobalExceptionHandlerDisconnectTest {

    @Test
    void clientDisconnectIsDebugAndNotError() {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Level previous = logger.getLevel();
        logger.setLevel(Level.DEBUG); // 默认 root=INFO 时 DEBUG 不会进入 appender
        logger.addAppender(appender);
        try {
            assertThatCode(() -> new GlobalExceptionHandler().handleClientDisconnected(
                    new AsyncRequestNotUsableException("Servlet container error notification for disconnected client")))
                    .doesNotThrowAnyException();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
        }

        List<ILoggingEvent> errors = appender.list.stream()
                .filter(e -> e.getLevel() == Level.ERROR).toList();
        assertThat(errors).as("断连不应产生 ERROR 日志").isEmpty();
        assertThat(appender.list).anySatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.DEBUG));
    }
}