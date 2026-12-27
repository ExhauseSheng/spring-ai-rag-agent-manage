package com.example.ragagent.manage.admin.table;

import java.util.List;
import java.util.Map;

/**
 * A6 表卡片向量索引（独立集合）。实现失败只 warning，不得向上抛（DB 为权威）。
 */
public interface CardIndex {

    /** 卡片文档（一表一卡，id=tableId）。 */
    record CardRecord(long tableId, long kbId, long docId, int schemaVersion, String cardVersion,
                      float[] embedding) {
    }

    /** 检索命中（只 tableId + 相似度）。 */
    record Hit(long tableId, double score) {
    }

    boolean ensureReady();

    boolean isReady();

    /** @return false = 未就绪/失败/保留集合名拒绝（调用方据此标记 reconcile） */
    boolean upsert(List<CardRecord> cards);

    boolean deleteByDoc(long docId);

    boolean deleteByKb(long kbId);

    boolean deleteByIds(List<Long> tableIds);

    /** 某 doc 现有卡片 id → card_version（reparse/reconcile 用）。 */
    Map<Long, String> versionsByDoc(long docId);

    /** 某 kb 现有卡片 id → card_version（reconcile 用）。 */
    Map<Long, String> versionsByKb(long kbId);

    /** 当前 kb 的向量检索。 */
    List<Hit> search(long kbId, float[] vector, int topK);
}