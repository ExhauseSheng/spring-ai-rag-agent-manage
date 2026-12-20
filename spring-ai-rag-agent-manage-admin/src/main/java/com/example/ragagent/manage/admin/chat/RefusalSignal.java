package com.example.ragagent.manage.admin.chat;

/**
 * 生成层拒答信号（P1.2-S42）。
 *
 * <p>检索层救不回的假命中（如 NA-03：语料主题相邻但没有答案）由模型判定：
 * system prompt 要求“仅当资料确实不含答案时，只输出 {@link #TOKEN}”，
 * ChatService 对答案做 <b>trim 后全等</b> 匹配（绝不用 contains——正常答案里出现该词
 * 不应被误判为拒答）。</p>
 *
 * <p>token 选罕见 ASCII 串：中文字面词模型会自然吐出，容易误判；同时前端永远不应看到它，
 * ChatService/历史读取会把它映射回 {@link ChatService#REFUSAL_ANSWER}。</p>
 */
public final class RefusalSignal {

    /** 罕见拒答信号（正常回答不会自然产生）。 */
    public static final String TOKEN = "<<KB_NO_ANSWER_7f3c9a2e>>";

    /** 追加到 system prompt 的生成层拒答指令（防过度拒答：先看资料再判断）。 */
    public static final String INSTRUCTION =
            "\n\n回答前请先核对上面提供的资料是否确实包含问题所需答案；"
                    + "只有资料确实不含答案时，才只输出 " + TOKEN + "（不要输出任何其他字符）；"
                    + "资料能够回答时必须正常作答，不得因相似度低或资料不完整而拒答。"
                    + "禁止用资料之外的常识补全人物关系、生平、奖项、日期或数字；"
                    + "资料未明确写出这些信息时，同样视为资料不含答案。";

    private RefusalSignal() {
    }

    /** 是否为“模型明确拒答”信号：trim 后与 token 全等。 */
    public static boolean isToken(String text) {
        return text != null && text.trim().equals(TOKEN);
    }

    /**
     * 生成层拒答判定：token 全等，或模型直接输出了标准话术本身
     * （基础 system prompt 已要求“资料不足时明确回复知识库中未找到相关内容”）。
     * 两者都必须 trim 后全等，绝不能用 contains。
     */
    public static boolean isRefusal(String text) {
        return text != null && (isToken(text) || text.trim().equals(ChatService.REFUSAL_ANSWER));
    }

    /** 把偶发泄漏到正文里的 token 替换成标准话术（正常答案里不应出现该串）。 */
    public static String sanitize(String text) {
        if (text == null || !text.contains(TOKEN)) {
            return text;
        }
        return text.replace(TOKEN, ChatService.REFUSAL_ANSWER);
    }
}