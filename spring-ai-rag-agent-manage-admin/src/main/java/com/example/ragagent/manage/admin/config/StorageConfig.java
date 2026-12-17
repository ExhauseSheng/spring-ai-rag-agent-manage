package com.example.ragagent.manage.admin.config;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import com.example.ragagent.manage.admin.storage.StorageCredentialValidator;
import com.example.ragagent.manage.admin.storage.StorageProperties;

/** 注册存储配置属性（app.storage.*）并在启动时校验 MinIO 凭证（SEC-04）。 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfig {

    @Bean
    public Object storageCredentialStartupCheck(StorageProperties props, Environment environment) {
        List<String> profiles = new ArrayList<>();
        for (String p : environment.getActiveProfiles()) {
            profiles.add(p);
        }
        for (String p : environment.getDefaultProfiles()) {
            profiles.add(p);
        }
        StorageCredentialValidator.validate(props, profiles);
        return new Object();
    }
}
