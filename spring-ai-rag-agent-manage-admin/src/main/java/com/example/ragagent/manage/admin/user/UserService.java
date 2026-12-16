package com.example.ragagent.manage.admin.user;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.auth.TokenBlacklistService;
import com.example.ragagent.manage.admin.auth.dto.UserView;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.user.dto.UserUpsertRequest;
import com.example.ragagent.manage.admin.user.entity.SysUser;

@Service
public class UserService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final TokenBlacklistService blacklistService;
    private final JdbcTemplate jdbc;
    private final String defaultPassword;

    public UserService(UserMapper userMapper, PasswordEncoder passwordEncoder,
                       TokenBlacklistService blacklistService, JdbcTemplate jdbc,
                       @Value("${app.auth.default-password}") String defaultPassword) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.blacklistService = blacklistService;
        this.jdbc = jdbc;
        this.defaultPassword = defaultPassword;
    }

    public List<UserView> list() {
        return userMapper.selectList(new LambdaQueryWrapper<SysUser>()
                        .orderByDesc(SysUser::getCreatedAt))
                .stream()
                .map(UserView::from)
                .toList();
    }

    public UserView create(UserUpsertRequest request) {
        validateRole(request.role());
        if (request.password() == null || request.password().length() < 6) {
            throw new BizException(400, "密码至少6个字符");
        }
        Long count = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, request.username()));
        if (count != null && count > 0) {
            throw new BizException(409, "用户名已存在");
        }
        SysUser user = new SysUser();
        user.setUsername(request.username());
        user.setPassword(passwordEncoder.encode(request.password()));
        user.setNickname(request.nickname());
        user.setRole(request.role());
        user.setStatus(1);
        userMapper.insert(user);
        return UserView.from(user);
    }

    public UserView update(Long id, UserUpsertRequest request) {
        SysUser user = requireUser(id);
        boolean roleChanged = false;
        if (request.role() != null) {
            validateRole(request.role());
            // 安全审查修复（stale privilege）：角色变更立即吊销该用户全部已签发令牌——
            // 否则已登录会话沿用旧角色直到过期（降权场景下旧 ADMIN 令牌仍可越权）。
            // 与"停用踢下线"同一机制（Redis user_tokens:{uid} 清空）。
            roleChanged = !request.role().equals(user.getRole());
            user.setRole(request.role());
        }
        if (request.nickname() != null) {
            user.setNickname(request.nickname());
        }
        userMapper.updateById(user);
        if (roleChanged) {
            blacklistService.kickAll(id);
        }
        return UserView.from(user);
    }

    public void resetPassword(Long id) {
        SysUser user = requireUser(id);
        user.setPassword(passwordEncoder.encode(defaultPassword));
        userMapper.updateById(user);
        // 安全审查修复：重置密码视为凭据失效事件，强制重新登录（吊销全部旧令牌），
        // 防止已泄露令牌在改密后继续可用（与停用踢下线同机制）。
        blacklistService.kickAll(id);
    }

    public void updateStatus(Long id, int status) {
        if (status != 0 && status != 1) {
            throw new BizException(400, "状态只能是0或1");
        }
        SysUser user = requireUser(id);
        if ("ADMIN".equals(user.getRole())) {
            throw new BizException(400, "不能停用管理员");
        }
        if (status == 0 && id.equals(currentUid())) {
            throw new BizException(400, "不能停用自己");
        }
        user.setStatus(status);
        userMapper.updateById(user);
        if (status == 0) {
            blacklistService.kickAll(id);
        }
    }

    @Transactional
    public void delete(Long id) {
        SysUser user = requireUser(id);
        if ("ADMIN".equals(user.getRole())) {
            throw new BizException(400, "不能删除管理员");
        }
        if (id.equals(currentUid())) {
            throw new BizException(400, "不能删除自己");
        }
        userMapper.deleteById(id);
        jdbc.update("DELETE FROM kb_authorization WHERE user_id = ?", id);
    }

    private SysUser requireUser(Long id) {
        SysUser user = userMapper.selectById(id);
        if (user == null) {
            throw new BizException(404, "用户不存在");
        }
        return user;
    }

    private void validateRole(String role) {
        if (!"ADMIN".equals(role) && !"USER".equals(role)) {
            throw new BizException(400, "角色只能是 ADMIN 或 USER");
        }
    }

    private Long currentUid() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }
}
