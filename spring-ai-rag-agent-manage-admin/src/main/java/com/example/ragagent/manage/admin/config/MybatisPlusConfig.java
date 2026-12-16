package com.example.ragagent.manage.admin.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;

/**
 * MyBatis-Plus 插件配置（T3 服务端分页）。
 *
 * <p>项目此前没有 MP 分页插件，{@code BaseMapper.selectPage} 不会追加 LIMIT。
 * 这里注册 {@link PaginationInnerInterceptor}（MySQL 方言）后，
 * {@code GET /api/knowledge-bases/page} 才走真正的物理分页。</p>
 *
 * <p>注意：MP 3.5.9+ 把该拦截器拆到 {@code mybatis-plus-jsqlparser} 独立构件，
 * pom 已显式声明；本期只接入知识库分页，ChunkService 的手写 LIMIT/OFFSET
 * 维持不动（迁移属后续独立任务）。</p>
 */
@Configuration
public class MybatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        // 与接口侧 size 上限保持一致：即使调用方传大值也最多 100 条/页
        pagination.setMaxLimit(100L);
        interceptor.addInnerInterceptor(pagination);
        return interceptor;
    }
}