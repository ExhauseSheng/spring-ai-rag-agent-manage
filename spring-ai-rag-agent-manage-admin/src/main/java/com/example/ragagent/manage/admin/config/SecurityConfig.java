package com.example.ragagent.manage.admin.config;

import java.io.IOException;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import jakarta.servlet.DispatcherType;

import com.example.ragagent.manage.admin.auth.JwtAuthFilter;
import com.example.ragagent.manage.admin.auth.LoginRateLimitProperties;
import com.example.ragagent.manage.admin.auth.captcha.CaptchaProperties;
import com.example.ragagent.manage.admin.common.Result;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties({CaptchaProperties.class, LoginRateLimitProperties.class})
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final ObjectMapper objectMapper;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter, ObjectMapper objectMapper) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // P1.1-D1：SSE（SseEmitter.complete 后）与容器错误页会以 ASYNC/ERROR
                        // 分派再进一次过滤器链；原始 REQUEST 已鉴权，这里只放行二次分派，
                        // 否则响应已提交后会被 anyRequest().authenticated() 拦截、无法收尾，
                        // 前端 SSE 读不到 EOF（「停止生成」常驻）。REQUEST 鉴权语义不变。
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/api/auth/login", "/api/auth/captcha").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> writeJson(res, 401, "未认证"))
                        .accessDeniedHandler((req, res, ex) -> writeJson(res, 403, "无权限")))
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private void writeJson(jakarta.servlet.http.HttpServletResponse res, int status, String message)
            throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        // 修复缺陷 M1-002：必须在 getWriter() 之前显式声明 UTF-8。
        // Servlet 规范中，未指定编码时 getWriter() 回落 ISO-8859-1，
        // 中文消息（如「未认证」）无法表示会被替换为 '?'。
        // 注意：setCharacterEncoding 必须早于 getWriter() 调用才生效。
        res.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
        objectMapper.writeValue(res.getWriter(), Result.error(status, message));
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
