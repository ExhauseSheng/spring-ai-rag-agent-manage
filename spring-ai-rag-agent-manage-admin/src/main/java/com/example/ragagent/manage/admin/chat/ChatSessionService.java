package com.example.ragagent.manage.admin.chat;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.chat.dto.ChatSessionView;

/**
 * 会话读取/新建（排期 M4 #1；接口契约 #15a；技术报告 §3.7）。
 *
 * <p><b>会话粒度</b>：每个（用户 × 知识库）一个进行中的会话——sessionId 采用
 * 确定性约定 {@code chat-{uid}-{kbId}}，天然幂等：读取时 findOrCreate 即"续接"，
 * "新建对话"= 删除旧会话 + 重建（清空历史与摘要，已拍板决策 3）。</p>
 *
 * <p><b>存储</b>：Spring AI Session JDBC 事件溯源，全量消息落库；
 * 压缩只改变进 prompt 的内容、不影响本接口回显（技术报告 §3.7.4）。</p>
 */
@Service
public class ChatSessionService {

    private static final Logger log = LoggerFactory.getLogger(ChatSessionService.class);

    /** 会话元数据键：所属用户/知识库（便于 findByMetadata 与审计）。 */
    public static final String META_USER_ID = "user_id";
    public static final String META_KB_ID = "kb_id";

    private final SessionService sessionService;
    private final KnowledgeBaseMapper kbMapper;
    private final JdbcTemplate jdbc;

    public ChatSessionService(SessionService sessionService, KnowledgeBaseMapper kbMapper, JdbcTemplate jdbc) {
        this.sessionService = sessionService;
        this.kbMapper = kbMapper;
        this.jdbc = jdbc;
    }

    /** 会话标识约定（用户×知识库维度；问答服务复用同一构造，保证落库与回显一致）。 */
    public static String sessionIdOf(Long uid, Long kbId) {
        return "chat-" + uid + "-" + kbId;
    }

    /** 读取当前会话（不存在则创建）：刷新/重登后历史完整恢复。 */
    public ChatSessionView current(Long kbId) {
        Long uid = requireVisible(kbId);
        String sessionId = sessionIdOf(uid, kbId);
        findOrCreate(sessionId, uid, kbId);
        return new ChatSessionView(sessionId, loadMessages(sessionId));
    }

    /** 新建对话：删除旧会话（历史与摘要一并清空）+ 立即建新会话，返回空历史。 */
    public ChatSessionView reset(Long kbId) {
        Long uid = requireVisible(kbId);
        String sessionId = sessionIdOf(uid, kbId);
        if (sessionService.findById(sessionId) != null) {
            sessionService.delete(sessionId);
            log.info("新建对话：旧会话已清空 sessionId={}", sessionId);
        }
        findOrCreate(sessionId, uid, kbId);
        return new ChatSessionView(sessionId, List.of());
    }

    /**
     * 确保会话存在并返回 sessionId（问答服务拒不调模型的拒答分支也要落历史时复用；
     * 调用方已做过权限校验）。
     */
    public String ensureSession(Long uid, Long kbId) {
        String sessionId = sessionIdOf(uid, kbId);
        findOrCreate(sessionId, uid, kbId);
        return sessionId;
    }

    /**
     * 最近一条助手消息的稳定 key（`e:{eventId}`；P1.1-S24）。
     *
     * <p>流式/非流式问答完成后调用，作为该条回答的 messageKey 随 done 事件下发，
     * 与刷新后历史接口回传的值一致。拿不到（事件尚未落库/异常）时返回 null，
     * 前端退化为会话内助手序号 `q{n}`。</p>
     */
    public String lastAssistantMessageKey(String sessionId) {
        try {
            List<SessionEvent> events = sessionService.getEvents(sessionId);
            for (int i = events.size() - 1; i >= 0; i--) {
                SessionEvent e = events.get(i);
                if (!e.isSynthetic() && e.hasMessage()
                        && e.getMessageType() == MessageType.ASSISTANT) {
                    return "e:" + e.getId();
                }
            }
        } catch (Exception ex) {
            log.warn("读取助手消息 eventId 失败 sessionId={} reason={}", sessionId, ex.getMessage());
        }
        return null;
    }

    // ===== 内部 =====

    private Session findOrCreate(String sessionId, Long uid, Long kbId) {
        return sessionService.findOrCreate(CreateSessionRequest.builder()
                .id(sessionId)
                // 元数据供 findByMetadata 查询与审计；已存在则忽略
                .metadata(META_USER_ID, String.valueOf(uid))
                .metadata(META_KB_ID, String.valueOf(kbId))
                .build());
    }

    /**
     * 全量历史消息（仅 user/assistant 参与前端回显；system/tool 不进气泡）。
     *
     * <p>M4-004 修复：**过滤 synthetic 事件**——压缩产生的摘要事件（内部形态为
     * user="Summarize the conversation…" + assistant=摘要正文，带 synthetic 元数据）
     * 是 prompt 层实现细节，不得出现在用户历史视图；若不过滤，刷新后会出现
     * 内部英文提示词气泡。用事件流（而非 getMessages）以取到 synthetic 标记。</p>
     */
    private List<ChatSessionView.ChatMessageView> loadMessages(String sessionId) {
        List<SessionEvent> events = sessionService.getEvents(sessionId);
        List<ChatSessionView.ChatMessageView> out = new ArrayList<>(events.size());
        for (SessionEvent e : events) {
            if (e.isSynthetic() || !e.hasMessage()) {
                continue; // 摘要/影子提示等内部事件、非消息事件一律不进气泡
            }
            Message m = e.getMessage();
            if (m.getMessageType() == MessageType.USER) {
                out.add(new ChatSessionView.ChatMessageView("user", m.getText()));
            } else if (m.getMessageType() == MessageType.ASSISTANT) {
                // S24：事件 id（UUID）作为该条助手消息的稳定身份，刷新前后不变；
                // 反馈 clientKey = m:{sessionId}#e:{eventId}，不再依赖答案正文 hash。
                // S42：生成层拒答的模型原文若为 RareToken，回显时映射为标准话术（绝不漏给前端）。
                String text = RefusalSignal.sanitize(m.getText());
                out.add(new ChatSessionView.ChatMessageView("assistant", text,
                        "e:" + e.getId()));
            }
        }
        return out;
    }

    /**
     * 可见性 + 返回 uid（管理员短路，否则须有库授权）。
     * 库不存在 → 404（前端提示"该知识库已被删除"并禁用输入，验收 A4.19）。
     */
    private Long requireVisible(Long kbId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Long uid = auth == null ? null : (Long) auth.getPrincipal();
        if (kbMapper.selectById(kbId) == null) {
            throw new BizException(404, "知识库不存在");
        }
        boolean isAdmin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (isAdmin) {
            return uid;
        }
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ? AND user_id = ?",
                Integer.class, kbId, uid);
        if (n == null || n == 0) {
            throw new BizException(403, "无权限");
        }
        return uid;
    }
}