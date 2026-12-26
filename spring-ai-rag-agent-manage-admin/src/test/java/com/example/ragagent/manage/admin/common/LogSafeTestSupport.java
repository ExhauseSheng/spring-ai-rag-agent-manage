package com.example.ragagent.manage.admin.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** 测试辅助：捕获某个类的 logger，断言日志既不含 secret（消息与参数数组）、也不含换行。 */
public final class LogSafeTestSupport {

    private LogSafeTestSupport() {
    }

    public static void assertNoLeak(Class<?> owner, String secret, Runnable action) {
        assertNoLeak(owner, secret, action, (String[]) null);
    }

    /** 额外断言：日志里出现了某个稳定原因码。 */
    public static void assertNoLeak(Class<?> owner, String secret, Runnable action, String... codes) {
        Logger logger = (Logger) LoggerFactory.getLogger(owner);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            List<String> leaks = new ArrayList<>();
            List<String> breaks = new ArrayList<>();
            for (ILoggingEvent event : appender.list) {
                String message = event.getFormattedMessage();
                boolean inArgs = false;
                if (event.getArgumentArray() != null) {
                    for (Object arg : event.getArgumentArray()) {
                        if (arg != null && String.valueOf(arg).contains(secret)) {
                            inArgs = true;
                            break;
                        }
                    }
                }
                if ((message != null && message.contains(secret)) || inArgs) {
                    leaks.add(message);
                }
                if (message != null && (message.contains("\n") || message.contains("\r"))) {
                    breaks.add(message);
                }
            }
            assertThat(leaks).as("日志不得含用户问题原文").isEmpty();
            assertThat(breaks).as("日志不得含换行/回车").isEmpty();
            if (codes != null) {
                for (String code : codes) {
                    assertThat(appender.list).as("日志里应出现稳定码 " + code)
                            .anyMatch(e -> e.getFormattedMessage().contains(code));
                }
            }
        } finally {
            logger.detachAppender(appender);
        }
    }
}