package com.example.ragagent.manage.admin.knowledge;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.dto.KbUpsertRequest;
import com.example.ragagent.manage.admin.knowledge.dto.KbView;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;

@Service
public class KnowledgeBaseService {

    private final KnowledgeBaseMapper kbMapper;
    private final JdbcTemplate jdbc;

    public KnowledgeBaseService(KnowledgeBaseMapper kbMapper, JdbcTemplate jdbc) {
        this.kbMapper = kbMapper;
        this.jdbc = jdbc;
    }

    public List<KbView> list(boolean isAdmin, String search) {
        if (isAdmin) {
            LambdaQueryWrapper<KnowledgeBase> qw = new LambdaQueryWrapper<>();
            if (search != null && !search.isBlank()) {
                qw.like(KnowledgeBase::getName, search.trim());
            }
            qw.orderByDesc(KnowledgeBase::getCreatedAt);
            return kbMapper.selectList(qw).stream().map(KbView::from).toList();
        }
        Long uid = currentUid();
        StringBuilder sql = new StringBuilder(
                "SELECT kb.* FROM knowledge_base kb JOIN kb_authorization a ON a.kb_id = kb.id AND a.user_id = ? ");
        if (search != null && !search.isBlank()) {
            sql.append("WHERE kb.name LIKE ? ");
        }
        sql.append("ORDER BY kb.created_at DESC");
        List<KnowledgeBase> rows = search == null || search.isBlank()
                ? jdbc.query(sql.toString(), (rs, n) -> mapRow(rs), uid)
                : jdbc.query(sql.toString(), (rs, n) -> mapRow(rs), uid, "%" + search.trim() + "%");
        return rows.stream().map(KbView::from).toList();
    }

    public KbView create(KbUpsertRequest request) {
        validate(request);
        Long count = kbMapper.selectCount(new LambdaQueryWrapper<KnowledgeBase>()
                .eq(KnowledgeBase::getName, request.name().trim()));
        if (count != null && count > 0) {
            throw new BizException(409, "知识库名称已存在");
        }
        KnowledgeBase kb = new KnowledgeBase();
        kb.setName(request.name().trim());
        kb.setDescription(request.description());
        kb.setCreatedBy(currentUid());
        kbMapper.insert(kb);
        return KbView.from(kb);
    }

    public KbView update(Long id, KbUpsertRequest request) {
        validate(request);
        KnowledgeBase kb = require(id);
        String newName = request.name().trim();
        Long count = kbMapper.selectCount(new LambdaQueryWrapper<KnowledgeBase>()
                .eq(KnowledgeBase::getName, newName)
                .ne(KnowledgeBase::getId, id));
        if (count != null && count > 0) {
            throw new BizException(409, "知识库名称已存在");
        }
        kb.setName(newName);
        kb.setDescription(request.description());
        kbMapper.updateById(kb);
        return KbView.from(kb);
    }

    @Transactional
    public void delete(Long id) {
        require(id);
        kbMapper.deleteById(id);
        jdbc.update("DELETE FROM kb_authorization WHERE kb_id = ?", id);
    }

    private void validate(KbUpsertRequest request) {
        if (request.name() == null || request.name().isBlank()) {
            throw new BizException(400, "知识库名称不能为空");
        }
        if (request.name().trim().length() > 50) {
            throw new BizException(400, "名称最长50字符");
        }
        if (request.description() != null && request.description().length() > 500) {
            throw new BizException(400, "描述最长500字符");
        }
    }

    private KnowledgeBase require(Long id) {
        KnowledgeBase kb = kbMapper.selectById(id);
        if (kb == null) {
            throw new BizException(404, "知识库不存在");
        }
        return kb;
    }

    private KnowledgeBase mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(rs.getLong("id"));
        kb.setName(rs.getString("name"));
        kb.setDescription(rs.getString("description"));
        kb.setCreatedBy(rs.getLong("created_by"));
        java.sql.Timestamp createdAt = rs.getTimestamp("created_at");
        if (createdAt != null) {
            kb.setCreatedAt(createdAt.toLocalDateTime());
        }
        return kb;
    }

    private Long currentUid() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }
}
