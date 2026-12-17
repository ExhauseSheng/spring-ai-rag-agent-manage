package com.example.ragagent.manage.admin.retrieval;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;

/**
 * 混合检索（G1）配置：注册 v2 客户端与 {@link RetrievalProperties}。
 *
 * <p>客户端复用既有 Milvus 地址（spring.ai.vectorstore.milvus.client.host/port，
 * 与 v1 VectorStore 同一实例）；SDK milvus-sdk-java 已由 starter 传递引入（2.6.21），
 * 无新增依赖。lazy 连接：构造只建 channel，首个请求才真正建立 gRPC。</p>
 */
@Configuration
@EnableConfigurationProperties(RetrievalProperties.class)
public class RetrievalConfig {

    @Bean(destroyMethod = "close")
    public MilvusClientV2 milvusV2Client(
            @Value("${spring.ai.vectorstore.milvus.client.host:localhost}") String host,
            @Value("${spring.ai.vectorstore.milvus.client.port:19530}") int port) {
        ConnectConfig config = ConnectConfig.builder()
                .uri("http://" + host + ":" + port)
                .build();
        return new MilvusClientV2(config);
    }
}