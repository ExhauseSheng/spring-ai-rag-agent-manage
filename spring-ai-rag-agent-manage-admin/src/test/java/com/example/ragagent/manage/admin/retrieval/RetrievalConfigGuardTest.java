package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * P1.1-S15 F2：hybrid + rerank 同开必须留一条 WARN（不拒绝启动、不改默认值）。
 */
class RetrievalConfigGuardTest {

    private static List<ILoggingEvent> fire(RetrievalProperties props) {
        Logger logger = (Logger) LoggerFactory.getLogger(RetrievalConfigGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new RetrievalConfigGuard(props).warnOnHybridWithRerank();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list;
    }

    @Test
    void warnsWhenHybridAndRerankBothOpen() {
        RetrievalProperties props = new RetrievalProperties();
        props.setMode(RetrievalProperties.Mode.HYBRID);
        props.getRerank().setEnabled(true);

        List<ILoggingEvent> events = fire(props);

        assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage())
                        .contains("hybrid + rerank 同开实测 Recall@5 0.60 < hybrid 单独 0.72")
                        .contains("docs/eval/joint-g1g2-v2.md")
                        .contains("不建议同开"));
    }

    @Test
    void noWarnWhenHybridAloneOrRerankAlone() {
        RetrievalProperties hybridOnly = new RetrievalProperties();
        hybridOnly.setMode(RetrievalProperties.Mode.HYBRID); // rerank 默认 false
        assertThat(fire(hybridOnly)).filteredOn(e -> e.getLevel() == Level.WARN).isEmpty();

        RetrievalProperties rerankOnly = new RetrievalProperties();
        rerankOnly.getRerank().setEnabled(true); // mode 默认 VECTOR
        assertThat(fire(rerankOnly)).filteredOn(e -> e.getLevel() == Level.WARN).isEmpty();

        // 产品默认（vector + rerank 关闭）同样静默
        assertThat(fire(new RetrievalProperties())).filteredOn(e -> e.getLevel() == Level.WARN).isEmpty();
    }
}