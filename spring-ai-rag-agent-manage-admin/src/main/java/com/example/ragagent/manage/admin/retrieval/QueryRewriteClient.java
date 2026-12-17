package com.example.ragagent.manage.admin.retrieval;

/**
 * Query 改写模型客户端（G3）。实现可为本地 Ollama；单测用 mock。
 *
 * <p>实现约定：失败（超时 / 非 200 / 解析失败）必须抛异常，由
 * {@link QueryRewriteService} 统一回退原 query——调用方不会看到 500。</p>
 */
public interface QueryRewriteClient {

    /** 返回改写后的检索 query（可能为空串，由服务层判空回退）。 */
    String rewrite(String query) throws Exception;
}