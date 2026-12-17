package com.example.ragagent.manage.admin.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.example.ragagent.manage.admin.auth.TokenBlacklistService;
import com.example.ragagent.manage.admin.user.entity.SysUser;

/**
 * SEC-03 单测：随机密码强度与两次重置得到不同密码、非固定 admin123；token_epoch/kick 仍执行。
 */
class UserPasswordResetTest {

    @Test
    void generatedPasswordsAreStrongAndDistinct() {
        SecureRandom random = new SecureRandom();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 30; i++) {
            String pwd = UserService.generatePassword(random);
            assertThat(pwd).hasSize(UserService.RESET_PASSWORD_LENGTH);
            assertThat(pwd).matches(".*[A-Z].*");
            assertThat(pwd).matches(".*[a-z].*");
            assertThat(pwd).matches(".*[0-9].*");
            assertThat(pwd).matches(".*[!@#$%^&*\\-_=+?].*");
            assertThat(pwd).isNotEqualTo("admin123");
            seen.add(pwd);
        }
        assertThat(seen).as("30 次生成应互不相同").hasSize(30);
    }

    @Test
    void resetPasswordReturnsDifferentRandomPasswordsAndKeepsEpochKick() {
        UserMapper mapper = mock(UserMapper.class);
        SysUser user = new SysUser();
        user.setId(9L);
        user.setUsername("u1");
        when(mapper.selectById(9L)).thenReturn(user);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenAnswer(inv -> "ENC:" + inv.getArgument(0));
        TokenBlacklistService blacklist = mock(TokenBlacklistService.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        UserService service = new UserService(mapper, encoder, blacklist, jdbc);
        String first = service.resetPassword(9L);
        String second = service.resetPassword(9L);

        assertThat(first).isNotEqualTo(second).isNotNull();
        assertThat(first).isNotEqualTo("admin123");
        assertThat(second).isNotEqualTo("admin123");
        assertThat(first.length()).isGreaterThanOrEqualTo(12);

        // 每次均更新密码、自增 token_epoch、吊销 Redis 令牌
        verify(mapper, org.mockito.Mockito.times(2)).updateById(any(SysUser.class));
        verify(jdbc, org.mockito.Mockito.times(2))
                .update(eq("UPDATE sys_user SET token_epoch = token_epoch + 1 WHERE id = ?"), eq(9L));
        verify(blacklist, org.mockito.Mockito.times(2)).kickAll(9L);

        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(encoder, org.mockito.Mockito.times(2)).encode(raw.capture());
        assertThat(raw.getAllValues()).containsExactlyInAnyOrder(first, second);
    }
}