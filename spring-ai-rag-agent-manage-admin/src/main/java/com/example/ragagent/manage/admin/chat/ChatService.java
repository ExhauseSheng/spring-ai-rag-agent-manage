package com.example.ragagent.manage.admin.chat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.chat.dto.ChatAnswer;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;

/**
 * RAG 问答编排（排期 M4 #2 #4；技术报告 §3.10；功能设计 4.6）。
 *
 * <pre>
 * ① 库级权限校验（未授权 403 / 库被删 404）
 * ② 召回：只针对当前问题，每轮恰好一次（历史问题不重复召回，省计算控上下文）
 * ③ hits 空 → 拒答分支：固定话术，**不调用模型**（日志为证），问题与话术仍落会话历史
 * ④ 组装：库系统提示词 + 编号分段资料 + [Session 顾问注入的压缩后历史] + 当前问题
 * ⑤ ChatClient → 当前 provider 模型（默认 DeepSeek；LLM_PROVIDER 可切 Ollama）
 * ⑥ 引用解析 [n] → 分段元数据；引用开关关则剥离（文本编号保留）
 * ⑦ Session 顾问自动落本轮消息；达到阈值异步压缩（不阻塞当轮）
 * </pre>
 *
 * <p>异常语义（A4.18）：模型不可达/超时 → 502 友好错误，非白屏堆栈。</p>
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** 拒答固定话术（功能设计 4.6；前端拒答气泡）。 */
    public static final String REFUSAL_ANSWER = "知识库中未找到相关内容。";

    /** 答案中的引用标记 [n]。 */
    private static final Pattern CITATION_PATTERN = Pattern.compile("\\[(\\d{1,2})]");

    private final RecallService recallService;
    private final QaConfigService qaConfigService;
    private final ChatSessionService chatSessionService;
    private final ChatClientProvider chatClientProvider;
    private final SessionService sessionService;
    private final KnowledgeBaseMapper kbMapper;
    private final JdbcTemplate jdbc;

    public ChatService(RecallService recallService, QaConfigService qaConfigService,
                       ChatSessionService chatSessionService, ChatClientProvider chatClientProvider,
                       SessionService sessionService, KnowledgeBaseMapper kbMapper, JdbcTemplate jdbc) {
        this.recallService = recallService;
        this.qaConfigService = qaConfigService;
        this.chatSessionService = chatSessionService;
        this.chatClientProvider = chatClientProvider;
        this.sessionService = sessionService;
        this.kbMapper = kbMapper;
        this.jdbc = jdbc;
    }

    /**
     * 提问（服务端自动带历史并压缩；多轮上下文由 Session 顾问注入）。
     */
    public ChatAnswer ask(Long kbId, String question) {
        Long uid = requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        String q = question.strip();
        QaConfigService.Full cfg = qaConfigService.effectiveFull(kbId);

        // ① 召回（只针对当前问题；每轮恰好一次——A4.14 日志取证点）
        RecallResult recall = recallService.recall(kbId, q, cfg.topN(), cfg.threshold());
        List<RecallResult.Hit> hits = recall.hits();
        String sessionId = chatSessionService.ensureSession(uid, kbId);
        log.info("问答召回 kbId={} sessionId={} hits={} topN={} threshold={}",
                kbId, sessionId, hits.size(), cfg.topN(), cfg.threshold());

        // ② 拒答分支：无分段过阈值 → 固定话术，不调用模型（日志为证，A4.5）；
        //    问题与话术仍写入会话历史，保证多轮上下文与刷新回显完整
        if (hits.isEmpty()) {
            log.info("拒答分支：无分段过阈值，不调用模型 kbId={} sessionId={}", kbId, sessionId);
            sessionService.appendMessage(sessionId, new UserMessage(q));
            sessionService.appendMessage(sessionId, new AssistantMessage(REFUSAL_ANSWER));
            return new ChatAnswer(REFUSAL_ANSWER, List.of(), true, sessionId);
        }

        // ③ 组装提示（编号资料注入；模型只复述编号——R4 预案在 M4 验收实测）
        // M4-002 修复：参考资料拼进 **system 消息**（拒答无 system 落库，且
        // allow-system-messages=false 不写入会话历史），用户消息只保留提问原文——
        // 刷新回显时 SessionMemoryAdvisor 存的 user 事件即干净问题，气泡不再出现注入全文
        String systemContent = buildSystemPrompt(cfg.systemPrompt(), hits);
        String answer;
        try {
            answer = callModel(sessionId, systemContent, q);
        } catch (Exception e) {
            // A4.18：模型不可达（断网/Key 错误/超时/本地未启动）→ 友好错误，透传日志备查
            log.error("问答模型调用失败 kbId={} sessionId={} reason={}", kbId, sessionId, e.getMessage());
            throw new BizException(502, "对话模型暂时不可用，请稍后重试");
        }
        String safeAnswer = answer == null ? "" : answer;
        log.info("问答完成 kbId={} sessionId={} 答案长度={} 引用开关={}",
                kbId, sessionId, safeAnswer.length(), cfg.citationEnabled());

        // ④ 引用抽取（开关关 → 空列表；答案文本中的编号标记保留）
        List<ChatAnswer.Citation> citations = cfg.citationEnabled()
                ? extractCitations(safeAnswer, hits)
                : List.of();
        return new ChatAnswer(safeAnswer, citations, false, sessionId);
    }

    /**
     * 单轮模型调用（Session 顾问链：注入压缩后历史 → 调模型 → 落本轮消息 → 超限异步压缩）。
     * protected 供单测覆写（隔离真实模型依赖）；生产实现仅此一处。
     */
    protected String callModel(String sessionId, String systemPrompt, String userContent) {
        return chatClientProvider.chatClient().prompt()
                .advisors(chatClientProvider.sessionAdvisors())
                .advisors(SessionAdvisors.session(sessionId))
                .system(systemPrompt)
                .user(userContent)
                .call()
                .content();
    }

    /**
     * 系统提示词 + 编号资料块（[n] 与本次召回排名一一对应，供答案引用）。
     * 资料放 system 而非 user：避免注入块被 Session 顾问当作"用户消息"落库（M4-002）。
     */
    private String buildSystemPrompt(String kbSystemPrompt, List<RecallResult.Hit> hits) {
        StringBuilder sb = new StringBuilder(kbSystemPrompt);
        sb.append("\n\n以下是从知识库检索到的参考资料（已自动编号）：\n\n");
        for (RecallResult.Hit h : hits) {
            sb.append("[").append(h.rank()).append("] 来源：").append(h.filename())
                    .append(" 分段#").append(h.chunkSeq()).append("\n")
                    .append(h.content()).append("\n\n");
        }
        sb.append("仅依据以上资料回答，并在关键结论后使用 [编号] 标注引用出处；")
                .append("资料不足以回答时直接说明。");
        return sb.toString();
    }

    /** 从答案中抽取 [n] 引用（去重、保序、越界丢弃），映射到本次召回分段。 */
    private List<ChatAnswer.Citation> extractCitations(String answer, List<RecallResult.Hit> hits) {
        Set<Integer> ranks = new LinkedHashSet<>();
        Matcher m = CITATION_PATTERN.matcher(answer);
        while (m.find()) {
            int rank = Integer.parseInt(m.group(1));
            if (rank >= 1 && rank <= hits.size()) {
                ranks.add(rank);
            }
        }
        List<ChatAnswer.Citation> out = new ArrayList<>(ranks.size());
        for (Integer rank : ranks) {
            RecallResult.Hit h = hits.get(rank - 1);
            out.add(new ChatAnswer.Citation(rank, h.docId(), h.filename(),
                    h.chunkId(), h.chunkSeq(), h.content()));
        }
        return out;
    }

    /** 可见性（管理员短路，否则须有授权；库不存在 → 404 供前端"库已被删除"提示）。 */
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