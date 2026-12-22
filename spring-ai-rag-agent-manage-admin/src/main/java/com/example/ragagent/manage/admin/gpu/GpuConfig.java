package com.example.ragagent.manage.admin.gpu;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * P1.2-S41 显卡开关配置绑定（{@code app.gpu.*}）。
 */
@Configuration
@EnableConfigurationProperties(GpuProperties.class)
public class GpuConfig {
}