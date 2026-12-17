package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.ragagent.manage.admin.user.UserMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * SEC-02 单测：默认密码不落日志；未配置/生产弱默认启动失败；local/e2e 仍可用 admin123。
 */
class AdminBootstrapRunnerTest {

    private static UserMapper mapperWithAdminAbsent() {
        UserMapper mapper = mock(UserMapper.class);
        when(mapper.selectCount(any(Wrapper.class))).thenReturn(0L);
        return mapper;
    }

    private static PasswordEncoder encoder() {
        PasswordEncoder enc = mock(PasswordEncoder.class);
        when(enc.encode(any())).thenAnswer(inv -> "ENC:" + inv.getArgument(0));
        return enc;
    }

    private static MockEnvironment env(String... profiles) {
        MockEnvironment e = new MockEnvironment();
        e.setActiveProfiles(profiles);
        return e;
    }

    @Test
    void blankPasswordFailsFastWithEnvHint() {
        UserMapper mapper = mapperWithAdminAbsent();
        AdminBootstrapRunner runner = new AdminBootstrapRunner(mapper, encoder(), "  ", env("prod"));
        assertThatThrownBy(() -> runner.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ADMIN_DEFAULT_PASSWORD");
        verify(mapper, never()).insert(any(SysUser.class));
    }

    @Test
    void productionProfileRejectsWeakDefaultPassword() {
        UserMapper mapper = mapperWithAdminAbsent();
        AdminBootstrapRunner runner = new AdminBootstrapRunner(mapper, encoder(), "admin123", env("prod"));
        assertThatThrownBy(() -> runner.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ADMIN_DEFAULT_PASSWORD");
        verify(mapper, never()).insert(any(SysUser.class));
    }

    @Test
    void productionProfileAcceptsStrongPasswordAndNeverLogsIt() {
        UserMapper mapper = mapperWithAdminAbsent();
        String strong = "Str0ng!Pass#2026";
        AdminBootstrapRunner runner = new AdminBootstrapRunner(mapper, encoder(), strong, env("prod"));

        Logger logger = (Logger) LoggerFactory.getLogger(AdminBootstrapRunner.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            runner.run(null);
        } finally {
            logger.detachAppender(appender);
        }

        verify(mapper).insert(any(SysUser.class));
        assertThat(appender.list).isNotEmpty();
        for (ILoggingEvent event : appender.list) {
            String msg = event.getFormattedMessage();
            assertThat(msg).as("SEC-02：日志不得包含密码").doesNotContain(strong);
            assertThat(msg).doesNotContain("Str0ng");
        }
        assertThat(appender.list).anyMatch(e -> e.getFormattedMessage().contains("username=admin"));
    }

    @Test
    void localAndE2eAllowAdmin123AndDoNotLogPassword() {
        for (String profile : List.of("local", "e2e", "test")) {
            UserMapper mapper = mapperWithAdminAbsent();
            AdminBootstrapRunner runner = new AdminBootstrapRunner(mapper, encoder(), "admin123", env(profile));
            Logger logger = (Logger) LoggerFactory.getLogger(AdminBootstrapRunner.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                runner.run(null);
            } finally {
                logger.detachAppender(appender);
            }
            verify(mapper).insert(any(SysUser.class));
            assertThat(appender.list).noneMatch(e -> e.getFormattedMessage().contains("admin123"));
        }
    }

    @Test
    void existingAdminReturnsWithoutInsertWhenPasswordConfigured() {
        UserMapper mapper = mock(UserMapper.class);
        when(mapper.selectCount(any(Wrapper.class))).thenReturn(1L);
        AdminBootstrapRunner runner = new AdminBootstrapRunner(mapper, encoder(), "Str0ng!Pass#2026", env("prod"));
        runner.run(null);
        verify(mapper, never()).insert(any(SysUser.class));
    }

    @Test
    void existingAdminStillFailsInProductionWhenPasswordMissing() {
        UserMapper mapper = mock(UserMapper.class);
        AdminBootstrapRunner runner = new AdminBootstrapRunner(mapper, encoder(), "", env("prod"));
        assertThatThrownBy(() -> runner.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ADMIN_DEFAULT_PASSWORD");
    }
}