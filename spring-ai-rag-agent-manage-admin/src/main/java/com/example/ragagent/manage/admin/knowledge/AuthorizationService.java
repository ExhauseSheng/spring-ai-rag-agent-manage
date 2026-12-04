package com.example.ragagent.manage.admin.knowledge;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.dto.AuthorizedUserView;
import com.example.ragagent.manage.admin.knowledge.dto.AuthorizationSaveRequest;
import com.example.ragagent.manage.admin.knowledge.entity.KbAuthorization;

@Service
public class AuthorizationService {

    private final KbAuthorizationMapper authMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final JdbcTemplate jdbc;

    public AuthorizationService(KbAuthorizationMapper authMapper, KnowledgeBaseMapper kbMapper,
                                JdbcTemplate jdbc) {
        this.authMapper = authMapper;
        this.kbMapper = kbMapper;
        this.jdbc = jdbc;
    }

    public List<AuthorizedUserView> list(Long kbId) {
        requireKb(kbId);
        return jdbc.query(
                "SELECT a.user_id, u.username, u.nickname FROM kb_authorization a "
                        + "JOIN sys_user u ON u.id = a.user_id WHERE a.kb_id = ? ORDER BY u.username",
                (rs, n) -> new AuthorizedUserView(rs.getLong("user_id"),
                        rs.getString("username"), rs.getString("nickname")),
                kbId);
    }

    /** 整体替换该库授权；userIds 必须全部存在，否则回滚不清空。 */
    @Transactional
    public void replace(Long kbId, AuthorizationSaveRequest request) {
        requireKb(kbId);
        List<Long> ids = request.userIds() == null ? List.of() : request.userIds().stream().distinct().toList();
        if (!ids.isEmpty()) {
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                placeholders.append(i == 0 ? "?" : ",?");
            }
            Integer found = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM sys_user WHERE id IN (" + placeholders + ")",
                    Integer.class, ids.toArray());
            if (found == null || found != ids.size()) {
                throw new BizException(400, "存在无效用户");
            }
        }
        jdbc.update("DELETE FROM kb_authorization WHERE kb_id = ?", kbId);
        for (Long userId : ids) {
            KbAuthorization auth = new KbAuthorization();
            auth.setKbId(kbId);
            auth.setUserId(userId);
            authMapper.insert(auth);
        }
    }

    private void requireKb(Long kbId) {
        if (kbMapper.selectById(kbId) == null) {
            // 固定消息，不泄露库是否存在以外的任何信息
            throw new BizException(404, "知识库不存在");
        }
    }
}
