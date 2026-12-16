package com.example.ragagent.manage.admin.auth;

import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.auth.captcha.CaptchaProperties;
import com.example.ragagent.manage.admin.auth.captcha.CaptchaService;
import com.example.ragagent.manage.admin.auth.dto.LoginResponse;
import com.example.ragagent.manage.admin.auth.dto.UserView;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.user.UserMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;

import io.jsonwebtoken.Claims;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final TokenBlacklistService blacklistService;
    private final CaptchaService captchaService;
    private final CaptchaProperties captchaProperties;
    private final LoginRateLimitService rateLimitService;
    /** 用户不存在时执行一次假 BCrypt，拉平与真实密码校验的响应时序（防用户名枚举）。 */
    private final String dummyHash;

    public AuthService(UserMapper userMapper, PasswordEncoder passwordEncoder,
                       JwtService jwtService, TokenBlacklistService blacklistService,
                       CaptchaService captchaService, CaptchaProperties captchaProperties,
                       LoginRateLimitService rateLimitService) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.blacklistService = blacklistService;
        this.captchaService = captchaService;
        this.captchaProperties = captchaProperties;
        this.rateLimitService = rateLimitService;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /**
     * 登录唯一入口（禁止提供跳过验证码的重载）。
     * 顺序固定：封禁检查 → 验证码一次性消费 → 密码校验 → 状态校验 → 签发/黑名单注册。
     */
    public LoginResponse login(String username, String password, String captchaId, String captchaCode) {
        String normalizedUser = normalize(username);
        String ip = currentIp();
        try {
            // 1. 封禁检查（不消费验证码、不查库、不跑 BCrypt）
            rateLimitService.checkBlocked(normalizedUser, ip);

            // 2. 验证码字段与校验（一次性消费）
            if (captchaProperties.isEnabled()) {
                if (isBlank(captchaId) || isBlank(captchaCode)) {
                    rateLimitService.onCaptchaFailure(ip);
                    log.warn("Login rejected: username={}, ip={}, reason=captcha-missing", normalizedUser, ip);
                    throw new BizException(400, "请输入验证码");
                }
                if (!captchaService.verifyAndConsume(captchaId, captchaCode)) {
                    rateLimitService.onCaptchaFailure(ip);
                    log.warn("Login rejected: username={}, ip={}, reason=captcha", normalizedUser, ip);
                    throw new BizException(400, "验证码错误或已过期，请刷新后重试");
                }
            }

            // 3. 查用户（安全审查修复：与限流键统一用 normalize 后的身份——原实现限流按
            //     小写/去空白计数、查库用原始输入，Unicode 变体（全角/大小写）可使限流键
            //     与真实账号脱离，削弱按账号的失败封禁。表默认 utf8mb4 大小写不敏感排序，
            //     归一后查询对既有账号语义不变）；不存在也跑假 BCrypt 拉平时序
            SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getUsername, normalizedUser));
            if (user == null) {
                passwordEncoder.matches(password, dummyHash);
                rateLimitService.onCredentialFailure(normalizedUser, ip);
                log.warn("Login rejected: username={}, ip={}, reason=credentials", normalizedUser, ip);
                throw new BadCredentialsException("用户名或密码错误");
            }

            // 4. 密码校验
            if (!passwordEncoder.matches(password, user.getPassword())) {
                rateLimitService.onCredentialFailure(normalizedUser, ip);
                log.warn("Login rejected: username={}, ip={}, reason=credentials", normalizedUser, ip);
                throw new BadCredentialsException("用户名或密码错误");
            }

            // 5. 状态校验（沿用现有 401 统一文案）
            if (user.getStatus() == null || user.getStatus() != 1) {
                throw new DisabledException("账号已停用");
            }

            // 6. 签发（携带 token_epoch 版本号）+ 注册黑名单；成功时只清账号失败计数
            String token = jwtService.generate(user.getId(), user.getRole(),
                    user.getTokenEpoch() == null ? 0L : user.getTokenEpoch());
            Claims claims = jwtService.parse(token);
            blacklistService.registerToken(user.getId(), jwtService.jti(claims));
            rateLimitService.onSuccess(normalizedUser);
            log.info("Login success: uid={}, username={}, ip={}", user.getId(), normalizedUser, ip);
            return new LoginResponse(token, UserView.from(user));
        } catch (DataAccessException e) {
            // 验证码/计数/黑名单任一 Redis 操作失败 → fail-closed
            log.error("Login unavailable due to Redis/data access error: {}", e.getClass().getSimpleName(), e);
            throw new BizException(503, "登录服务暂不可用，请稍后重试");
        }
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

    /**
     * 登录身份归一（安全审查修复）：NFKC（全角→半角、兼容字符折叠）+ trim + 小写。
     * 限流计数键与查库谓词共用——非归一变体不再能脱离真实账号的失败桶。
     */
    private static String normalize(String username) {
        if (username == null) {
            return "";
        }
        return java.text.Normalizer.normalize(username.trim(), java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 只取 Servlet 容器的 remoteAddr，不读 X-Forwarded-For（防伪造）。 */
    private static String currentIp() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            String ip = sra.getRequest().getRemoteAddr();
            if (ip != null && !ip.isBlank()) {
                return ip;
            }
        }
        return "unknown";
    }
}
