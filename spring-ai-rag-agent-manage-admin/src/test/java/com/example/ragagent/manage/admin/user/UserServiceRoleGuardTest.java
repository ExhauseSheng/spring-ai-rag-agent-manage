package com.example.ragagent.manage.admin.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.example.ragagent.manage.admin.auth.TokenBlacklistService;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.user.dto.UserUpsertRequest;
import com.example.ragagent.manage.admin.user.entity.SysUser;

/** S43：管理员自我锁死防护（update 的角色分支与 updateStatus/delete 同口径）。 */
class UserServiceRoleGuardTest {

    private static final long SELF_UID = 1L;
    private static final long OTHER_UID = 2L;

    private UserMapper userMapper;
    private UserService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        service = new UserService(userMapper, mock(PasswordEncoder.class),
                mock(TokenBlacklistService.class), mock(JdbcTemplate.class));
        // 当前登录人 = SELF_UID（管理员）
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                SELF_UID, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static SysUser user(long id, String role) {
        SysUser u = new SysUser();
        u.setId(id);
        u.setUsername("u" + id);
        u.setRole(role);
        u.setStatus(1);
        return u;
    }

    private static UserUpsertRequest req(String role, String nickname) {
        return new UserUpsertRequest("u" + OTHER_UID, null, nickname, role);
    }

    @Test
    void demotingAdminRejected() {
        when(userMapper.selectById(SELF_UID)).thenReturn(user(SELF_UID, "ADMIN"));

        assertThatThrownBy(() -> service.update(SELF_UID, req("USER", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能修改管理员的角色");
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void changingOwnRoleRejected() {
        // 自己不是 ADMIN（例如运维误配）也不能改自己的角色
        when(userMapper.selectById(SELF_UID)).thenReturn(user(SELF_UID, "USER"));

        assertThatThrownBy(() -> service.update(SELF_UID, req("ADMIN", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能修改自己的角色");
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void changingOtherUserRoleAllowed() {
        when(userMapper.selectById(OTHER_UID)).thenReturn(user(OTHER_UID, "USER"));
        when(userMapper.selectById(SELF_UID)).thenReturn(user(SELF_UID, "ADMIN"));

        assertThat(service.update(OTHER_UID, req("ADMIN", null)).role()).isEqualTo("ADMIN");
        verify(userMapper).updateById(any(SysUser.class));
    }

    @Test
    void sameRoleWithNicknameChangeAllowed() {
        SysUser target = user(OTHER_UID, "USER");
        when(userMapper.selectById(OTHER_UID)).thenReturn(target);
        when(userMapper.selectById(SELF_UID)).thenReturn(user(SELF_UID, "ADMIN"));

        assertThat(service.update(OTHER_UID, req("USER", "新昵称")).nickname()).isEqualTo("新昵称");
        assertThat(target.getNickname()).isEqualTo("新昵称");
        verify(userMapper).updateById(any(SysUser.class));
    }
}