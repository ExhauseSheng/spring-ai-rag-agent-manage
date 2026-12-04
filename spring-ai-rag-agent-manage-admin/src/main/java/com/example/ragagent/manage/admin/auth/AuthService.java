package com.example.ragagent.manage.admin.auth;

import java.time.Duration;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.auth.dto.LoginResponse;
import com.example.ragagent.manage.admin.auth.dto.UserView;
import com.example.ragagent.manage.admin.user.UserMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;
import com.example.ragagent.manage.admin.common.BizException;

import io.jsonwebtoken.Claims;
import org.springframework.security.authentication.DisabledException;

@Service
public class AuthService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final TokenBlacklistService blacklistService;

    public AuthService(UserMapper userMapper, PasswordEncoder passwordEncoder,
                       JwtService jwtService, TokenBlacklistService blacklistService) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.blacklistService = blacklistService;
    }

    public LoginResponse login(String username, String password) {
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, username));
        if (user == null || !passwordEncoder.matches(password, user.getPassword())) {
            throw new org.springframework.security.authentication.BadCredentialsException("用户名或密码错误");
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw new DisabledException("账号已停用");
        }
        String token = jwtService.generate(user.getId(), user.getRole());
        Claims claims = jwtService.parse(token);
        blacklistService.registerToken(user.getId(), jwtService.jti(claims));
        return new LoginResponse(token, UserView.from(user));
    }

    public void logout() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getCredentials() instanceof String jti) {
            blacklistService.blacklist(jti, Duration.ofSeconds(jwtService.ttlSeconds()));
        }
    }

    public UserView me() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Long uid = (Long) auth.getPrincipal();
        SysUser user = userMapper.selectById(uid);
        if (user == null) {
            throw new BizException(401, "用户不存在");
        }
        return UserView.from(user);
    }
}
