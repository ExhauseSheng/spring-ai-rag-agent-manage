package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * P1-1：endpoint 是端口唯一来源；port 配置只在 endpoint 未带端口时兜底。
 */
class OcrPropertiesTest {

    @Test
    void portComesFromEndpoint() {
        OcrProperties props = new OcrProperties();
        props.setEndpoint("http://127.0.0.1:8021");
        props.setPort(8020);

        assertThat(props.getPort()).isEqualTo(8021);
    }

    @Test
    void portConfigIsFallbackWhenEndpointHasNoPort() {
        OcrProperties props = new OcrProperties();
        props.setEndpoint("http://127.0.0.1");
        props.setPort(8021);

        assertThat(props.getPort()).isEqualTo(8021);
    }

    @Test
    void malformedEndpointFallsBackToPort() {
        OcrProperties props = new OcrProperties();
        props.setEndpoint("not a uri");
        props.setPort(8021);

        assertThat(props.getPort()).isEqualTo(8021);
    }
}