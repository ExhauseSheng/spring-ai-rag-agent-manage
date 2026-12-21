package com.example.ragagent.manage.admin.user;

import java.security.SecureRandom;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    /** SEC-03：重置密码生成的随机密码长度与字符集（≥12 位，含大小写数字符号）。 */
    public static final int RESET_PASSWORD_LENGTH = 16;
    private static final String PWD_UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String PWD_LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String PWD_DIGIT = "23456789";
    private static final String PWD_SYMBOL = "!@#$%^&*-_=+?";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final TokenBlacklistService blacklistService;
    private final JdbcTemplate jdbc;

    public UserService(UserMapper userMapper, PasswordEncoder passwordEncoder,
                       TokenBlacklistService blacklistService, JdbcTemplate jdbc) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.blacklistService = blacklistService;
        this.jdbc = jdbc;
    }

    /** SEC-03：生成高强度随机密码（至少各含 1 个大写/小写/数字/符号，Fisher-Yates 洗牌）。 */
    static String generatePassword(SecureRandom random) {
        String all = PWD_UPPER + PWD_LOWER + PWD_DIGIT + PWD_SYMBOL;
        char[] out = new char[RESET_PASSWORD_LENGTH];
        out[0] = PWD_UPPER.charAt(random.nextInt(PWD_UPPER.length()));
        out[1] = PWD_LOWER.charAt(random.nextInt(PWD_LOWER.length()));
        out[2] = PWD_DIGIT.charAt(random.nextInt(PWD_DIGIT.length()));
        out[3] = PWD_SYMBOL.charAt(random.nextInt(PWD_SYMBOL.length()));
        for (int i = 4; i < RESET_PASSWORD_LENGTH; i++) {
            out[i] = all.charAt(random.nextInt(all.length()));
        }
        for (int i = RESET_PASSWORD_LENGTH - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            char tmp = out[i];
            out[i] = out[j];
            out[j] = tmp;
        }
        return new String(out);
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
        // 安全审查修复：用户名限 ASCII 字符集——登录身份（限流键/查库谓词）经
        // NFKC+trim+lowercase 归一，非 ASCII/全角等 Unicode 变体无法稳健归一，
        // 会造成身份等价关系与 DB 排序规则不一致（按账号封禁绕过面）。
        // 既有账号不受影响（创建侧限制，存量中文用户名登录仍按原归一匹配）。
        if (request.username() == null || !request.username().matches("[A-Za-z0-9_.@-]{3,64}")) {
            throw new BizException(400, "用户名仅支持字母、数字及 _ . @ -，长度 3~64");
        }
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

    @Transactional
    public UserView update(Long id, UserUpsertRequest request) {
        SysUser user = requireUser(id);
        boolean roleChanged = false;
        if (request.role() != null) {
            validateRole(request.role());
            boolean targetAdmin = "ADMIN".equals(user.getRole());
            boolean newAdmin = "ADMIN".equals(request.role());
            boolean changed = !request.role().equals(user.getRole());
            // S43：与 updateStatus/delete 同口径，禁止把管理员降级（避免最后一个管理员被锁死）
            if (targetAdmin && !newAdmin) {
                throw new BizException(400, "不能修改管理员的角色");
            }
            // S43：不能改自己的角色（非 ADMIN 目标时；ADMIN 自己已被上一条拦截）
            if (changed && id.equals(currentUid())) {
                throw new BizException(400, "不能修改自己的角色");
            }
            // 安全审查修复（stale privilege）：角色变更立即吊销该用户全部已签发令牌——
            // 否则已登录会话沿用旧角色直到过期（降权场景下旧 ADMIN 令牌仍可越权）。
            // 与"停用踢下线"同一机制（Redis user_tokens:{uid} 清空）。
            roleChanged = changed;
            user.setRole(request.role());
        }
        if (request.nickname() != null) {
            user.setNickname(request.nickname());
        }
        userMapper.updateById(user);
        if (roleChanged) {
            // 安全审查修复（stale privilege，原子化）：同一事务内自增 token_epoch——
            // JwtAuthFilter 每请求比对版本，旧令牌立即失效；不依赖提交后 Redis 吊销是否成功
            bumpTokenEpoch(id);
            kickAllQuiet(id, "角色变更");
        }
        return UserView.from(user);
    }

    /**
     * 重置密码（SEC-03）：每次生成随机高强度密码，返回给调用方一次性展示；不再使用全局常量。
     * 旧密码立即失效；token_epoch 自增 + Redis 吊销（与密码更新同事务）。
     */
    @Transactional
    public String resetPassword(Long id) {
        SysUser user = requireUser(id);
        String newPassword = generatePassword(SECURE_RANDOM);
        user.setPassword(passwordEncoder.encode(newPassword));
        userMapper.updateById(user);
        // 安全审查修复：重置密码视为凭据失效事件——密码更新与 epoch 自增同事务（原子），
        // 即使后续 Redis 吊销失败，旧令牌也因版本不匹配立即失效（fail-closed）
        bumpTokenEpoch(id);
        kickAllQuiet(id, "重置密码");
        return newPassword;
    }

    /** 令牌版本自增（须在事务内调用）：使该用户全部已签发令牌立即失效。 */
    private void bumpTokenEpoch(Long id) {
        jdbc.update("UPDATE sys_user SET token_epoch = token_epoch + 1 WHERE id = ?", id);
    }

    /**
     * Redis 逐个黑名单吊销（加速会话清理，非安全保证本身——旧令牌失效由 epoch
     * 在 DB 层原子保证）。吊销失败仅记日志，不回滚已生效的 DB 状态变更。
     */
    private void kickAllQuiet(Long id, String action) {
        try {
            blacklistService.kickAll(id);
        } catch (Exception e) {
            log.warn("{}后 Redis 令牌吊销失败 uid={}（旧令牌已由 token_epoch 原子失效）：{}",
                    action, id, e.getMessage());
        }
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
            // 安全审查修复：停用同样自增 epoch（JwtAuthFilter 校验启用状态 + 版本，
            // 双保险）；Redis 吊销仅作加速
            bumpTokenEpoch(id);
            kickAllQuiet(id, "停用");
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
