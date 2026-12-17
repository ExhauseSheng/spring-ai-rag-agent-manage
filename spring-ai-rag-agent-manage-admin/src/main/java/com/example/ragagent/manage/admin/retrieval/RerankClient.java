package com.example.ragagent.manage.admin.retrieval;

import java.util.List;

/**
 * rerank 打分客户端（G2）。实现可为本地 sidecar HTTP；单测用 mock。
 *
 * <p>实现约定：任何失败（超时 / 非 200 / 解析失败 / 返回条数不匹配）**必须抛异常**，
 * 由 {@link RerankService} 统一降级为原序——调用方不会看到 500。</p>
 */
public interface RerankClient {

    /** 按输入顺序返回每个文档的相关性分数（越高越相关）。 */
    List<Double> score(String query, List<String> documents) throws Exception;
}