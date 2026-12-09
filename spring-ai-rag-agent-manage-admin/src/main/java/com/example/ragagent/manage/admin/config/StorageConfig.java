package com.example.ragagent.manage.admin.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import com.example.ragagent.manage.admin.storage.StorageProperties;

/** 注册存储配置属性（app.storage.*）。 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfig {
}
