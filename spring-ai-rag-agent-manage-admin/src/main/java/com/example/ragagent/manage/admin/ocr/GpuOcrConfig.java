package com.example.ragagent.manage.admin.ocr;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * P1.2-S39 OCR 配置绑定（{@code app.ocr.*}）。
 */
@Configuration
@EnableConfigurationProperties(OcrProperties.class)
public class GpuOcrConfig {
}