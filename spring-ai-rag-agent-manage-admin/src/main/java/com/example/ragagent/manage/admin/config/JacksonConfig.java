package com.example.ragagent.manage.admin.config;

import java.math.BigInteger;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;

/**
 * Jackson 全局定制（修复缺陷 M1-001）。
 *
 * <p>业务背景：本系统主键采用雪花算法生成，为 19 位 Long（如 2129044697994842114），
 * 若以 JSON number 输出，超出 JS Number.MAX_SAFE_INTEGER（2^53-1），前端 JSON.parse
 * 后尾数会被舍入（如 ...842000），导致行内操作（编辑/删除/授权等）携带的 id 与库中
 * 记录不匹配而 404。</p>
 *
 * <p>修复策略：序列化侧将 Long/long/BigInteger 统一写成 JSON 字符串（"id":"2129..."），
 * 前端以 string 类型接收后可无损透传。仅定制序列化（写出），不影响反序列化（读入），
 * 既有请求体中的数字 id 仍可正常解析，保证向后兼容。</p>
 */
@Configuration
public class JacksonConfig {

    /**
     * 注册 Long → String 序列化器。
     *
     * <p>注册到 Spring Boot 自动装配的 JsonMapper 上，从而覆盖所有
     * MVC HttpMessageConverter 与注入的 ObjectMapper 实例，一处定制全局生效。</p>
     */
    @Bean
    public JsonMapperBuilderCustomizer longToStringSerializerCustomizer() {
        return builder -> {
            SimpleModule module = new SimpleModule("long-to-string");
            // 包装类型 Long：DTO/实体字段（如 UserView.id、KbView.createdBy）
            module.addSerializer(Long.class, ToStringSerializer.instance);
            // 基本类型 long：兜底声明为 long 的字段
            module.addSerializer(long.class, ToStringSerializer.instance);
            // BigInteger：与报告修复建议一致，防御性覆盖
            module.addSerializer(BigInteger.class, ToStringSerializer.instance);
            builder.addModule(module);

            // 前端 id 统一为字符串后，请求体中的数字 id（如授权 userIds）会以
            // JSON 字符串形式提交，这里显式允许 String → 数字类型转换（TryConvert），
            // 保证新旧两种提交格式（"123" / 123）都能被正确反序列化，向后兼容。
            builder.withCoercionConfig(tools.jackson.databind.type.LogicalType.Integer,
                    cfg -> cfg.setCoercion(
                            tools.jackson.databind.cfg.CoercionInputShape.String,
                            tools.jackson.databind.cfg.CoercionAction.TryConvert));
            builder.withCoercionConfig(tools.jackson.databind.type.LogicalType.Float,
                    cfg -> cfg.setCoercion(
                            tools.jackson.databind.cfg.CoercionInputShape.String,
                            tools.jackson.databind.cfg.CoercionAction.TryConvert));
        };
    }
}
