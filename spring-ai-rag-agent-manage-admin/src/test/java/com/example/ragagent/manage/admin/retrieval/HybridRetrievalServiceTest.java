package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;

import io.milvus.v2.client.MilvusClientV2;

/**
 * P1.1 G1 单测：RRF 融合正确性（纯函数）与阈值只作用于 dense 候选的语义。
 */
class HybridRetrievalServiceTest {

    private static final int K = 60;

    private static HybridRetrievalService.Candidate c(long id, double score) {
        return new HybridRetrievalService.Candidate(id, score);
    }

    @Test
    void fuseKeepsRawBm25ScoreForObservability() {
        // S42：融合/排序口径不变，只额外透传 raw BM25 分（诊断用，前端 bm25 列）
        List<HybridRetrievalService.HybridHit> hits = HybridRetrievalService.fuse(
                List.of(), List.of(c(1, 12.5), c(2, 8.25)), 5, K);

        assertThat(hits).extracting(HybridRetrievalService.HybridHit::chunkId)
                .containsExactly(1L, 2L);
        assertThat(hits.get(0).bm25Score()).isEqualTo(12.5);
        assertThat(hits.get(1).bm25Score()).isEqualTo(8.25);
        assertThat(hits.get(0).denseScore()).isNull();
        assertThat(hits.get(0).source()).isEqualTo("bm25");
    }

    @Test
    void searchThrowsExplicitV2NotReadyWhenIndexNotReady() {
        // RV-002：v2 未就绪时不能静默返回空/半成品，必须抛带「v2 未就绪」的明确异常，
        // 由 RecallService 既有 catch 降级纯向量（WARN 带原因）。
        MilvusV2IndexService indexService = mock(MilvusV2IndexService.class);
        when(indexService.isReady()).thenReturn(false);
        HybridRetrievalService service = new HybridRetrievalService(
                mock(MilvusClientV2.class), mock(EmbeddingModel.class),
                new RetrievalProperties(), indexService);

        assertThatThrownBy(() -> service.search(1L, "问题", 5, 0.5))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("v2 未就绪");
    }

    @Test
    void rrfRanksTwoPathAgreementAboveSinglePath() {
        // dense: A > B > C；sparse: C > A > D
        List<HybridRetrievalService.Candidate> dense = List.of(c(1, 0.9), c(2, 0.8), c(3, 0.7));
        List<HybridRetrievalService.Candidate> sparse = List.of(c(3, 12.0), c(1, 9.0), c(4, 5.0));

        List<HybridRetrievalService.HybridHit> hits =
                HybridRetrievalService.fuse(dense, sparse, 4, K);

        // A：dense rank1 + sparse rank2 = 1/61 + 1/62（两路命中最高）
        // C：dense rank3 + sparse rank1 = 1/63 + 1/61
        // 手算：A = 0.01639+0.01613=0.03252；C = 0.01587+0.01639=0.03226 → A > C > B/D
        assertThat(hits).extracting(HybridRetrievalService.HybridHit::chunkId)
                .containsExactly(1L, 3L, 2L, 4L);
        assertThat(hits.get(0).source()).isEqualTo("hybrid");
        assertThat(hits.get(1).source()).isEqualTo("hybrid");
        assertThat(hits.get(2).source()).isEqualTo("dense");
        assertThat(hits.get(3).source()).isEqualTo("bm25");
        assertThat(hits.get(0).fusedScore()).isGreaterThan(hits.get(1).fusedScore());
        // dense 原始分保留（供展示/阈值口径）
        assertThat(hits.get(0).denseScore()).isEqualTo(0.9);
        assertThat(hits.get(3).denseScore()).isNull();
    }

    @Test
    void topNTruncatesAfterFusion() {
        List<HybridRetrievalService.Candidate> dense = List.of(c(1, 0.9), c(2, 0.8), c(3, 0.7), c(5, 0.6));
        List<HybridRetrievalService.Candidate> sparse = List.of(c(4, 5.0));

        List<HybridRetrievalService.HybridHit> hits =
                HybridRetrievalService.fuse(dense, sparse, 2, K);
        assertThat(hits).hasSize(2);
        // id1（dense rank1，1/61）与 id4（sparse rank1，1/61）融合分并列居首；
        // 稳定排序保持插入序（dense 先累计），其后是 dense rank2 的 id2
        assertThat(hits).extracting(HybridRetrievalService.HybridHit::chunkId)
                .containsExactly(1L, 4L);
    }

    @Test
    void thresholdOnlyFiltersDenseCandidatesNotFinalOrder() {
        // 语义验证：低于阈值的 dense 候选被移出 dense 路（等价于调用方先过滤），
        // 纯 BM25 命中不受阈值影响仍进入结果——这是与 vector 模式的行为差异。
        List<HybridRetrievalService.Candidate> denseRaw =
                List.of(c(1, 0.9), c(2, 0.4), c(3, 0.3));
        double threshold = 0.5;
        List<HybridRetrievalService.Candidate> denseFiltered = denseRaw.stream()
                .filter(x -> x.score() >= threshold).toList();
        List<HybridRetrievalService.Candidate> sparse = List.of(c(3, 8.0));

        List<HybridRetrievalService.HybridHit> hits =
                HybridRetrievalService.fuse(denseFiltered, sparse, 3, K);

        // id=3 低于 dense 阈值但 BM25 命中 → 仍以 bm25 来源出现在结果
        assertThat(hits).extracting(HybridRetrievalService.HybridHit::chunkId)
                .contains(3L);
        assertThat(hits.get(hits.size() - 1).source()).isEqualTo("bm25");
        // id=2 被阈值过滤，不再出现
        assertThat(hits).extracting(HybridRetrievalService.HybridHit::chunkId)
                .doesNotContain(2L);
    }

    @Test
    void weightedRrfKeepsDenseTopHitAboveBm25TailOnlyHit() {
        // P1.1-S7 / P02 场景确定性复现：真答案在 dense 单侧第 5（相似度 0.55，前 4 是干扰），
// 纯 BM25 命中只在 BM25 第 1（dense 侧无该文档）。
        // 等权：BM25 第1 = 1/61 = 0.01639 > dense 第5 = 1/65 = 0.01538 → BM25 独占命中排第一，
        // 真答案被挤出 topN（P02 现象）。加权 w_dense=2：dense 第5 = 2/65 = 0.03077 > 0.01639，
        // 真答案反超到首位，同时 BM25 命中仍保留（召回不被抹掉）。
        List<HybridRetrievalService.Candidate> dense =
                List.of(c(1, 0.8), c(2, 0.75), c(3, 0.7), c(4, 0.62), c(5, 0.55));
        List<HybridRetrievalService.Candidate> sparse = List.of(c(20, 9.0));

        List<HybridRetrievalService.HybridHit> equal =
                HybridRetrievalService.fuse(dense, sparse, 5, K, 1.0, 1.0);
        List<HybridRetrievalService.HybridHit> weighted =
                HybridRetrievalService.fuse(dense, sparse, 5, K, 2.0, 1.0);

        // 等权下 BM25 独占命中(1/61)与 dense 第1 并列，抢走第 2 位，把 dense 第 5 的真答案挤出 top5
        assertThat(equal.get(1).chunkId()).isEqualTo(20L);
        assertThat(equal).extracting(HybridRetrievalService.HybridHit::chunkId).doesNotContain(5L);
        // 加权 w_dense=2 后：dense 第5 = 2/65 反超 BM25 1/61，真答案回到 top5 末位
        assertThat(weighted).extracting(HybridRetrievalService.HybridHit::chunkId).contains(5L);
        assertThat(weighted.get(4).chunkId()).isEqualTo(5L);
        // BM25 独占命中仍保留在融合结果里（召回不被抹掉），只是排在真答案之后
        List<HybridRetrievalService.HybridHit> weightedTop6 =
                HybridRetrievalService.fuse(dense, sparse, 6, K, 2.0, 1.0);
        assertThat(weightedTop6.get(5).chunkId()).isEqualTo(20L);
    }

    @Test
    void channelTop1SeatPutsEachPathTopHitInFirstTwoSlots() {
        // P02 形态：dense 独占 rank1（真答案 id=1）+ BM25 独占 rank1（id=20），另有多个双路共现项
        // 共现项融合分更高，会把两路 top1 挤到后面 → 保席位后两者必须在前 2。
        List<HybridRetrievalService.Candidate> dense =
                List.of(c(1, 0.9), c(5, 0.8), c(6, 0.7), c(7, 0.6));
        List<HybridRetrievalService.Candidate> sparse =
                List.of(c(20, 9.0), c(5, 8.0), c(6, 7.0), c(7, 6.0));

        List<HybridRetrievalService.HybridHit> withSeat =
                HybridRetrievalService.fuse(dense, sparse, 5, K, 1.0, 1.0, true);
        List<HybridRetrievalService.HybridHit> noSeat =
                HybridRetrievalService.fuse(dense, sparse, 5, K, 1.0, 1.0, false);

        assertThat(withSeat.get(0).chunkId()).isEqualTo(1L);
        assertThat(withSeat.get(1).chunkId()).isEqualTo(20L);
        // 去重：保席位不重复同一 id，长度仍为 topN
        assertThat(withSeat).hasSize(5);
        assertThat(withSeat).extracting(HybridRetrievalService.HybridHit::chunkId).doesNotHaveDuplicates();
        // 关闭开关 → 与旧实现逐元素一致（共现项排在两路单侧榜首之前）
        assertThat(noSeat.get(0).chunkId()).isEqualTo(5L);
        assertThat(withSeat).isNotEqualTo(noSeat);
    }

    @Test
    void channelTop1SeatDeduplicatesWhenBothPathsShareTopHit() {
        List<HybridRetrievalService.Candidate> dense = List.of(c(1, 0.9), c(2, 0.8));
        List<HybridRetrievalService.Candidate> sparse = List.of(c(1, 9.0), c(3, 5.0));

        List<HybridRetrievalService.HybridHit> out =
                HybridRetrievalService.fuse(dense, sparse, 3, K, 1.0, 1.0, true);

        assertThat(out).hasSize(3);
        assertThat(out.get(0).chunkId()).isEqualTo(1L);
        assertThat(out).extracting(HybridRetrievalService.HybridHit::chunkId).doesNotHaveDuplicates();
    }

    @Test
    void emptyInputsReturnEmpty() {
        assertThat(HybridRetrievalService.fuse(List.of(), List.of(), 5, K)).isEmpty();
        assertThat(HybridRetrievalService.fuse(List.of(), List.of(c(7, 1.0)), 5, K))
                .extracting(HybridRetrievalService.HybridHit::chunkId)
                .containsExactly(7L);
    }

    @Test
    void unorderedInputsAreSortedBeforeRanking() {
        // 传入乱序列表：融合前按各路分数降序排名（实现内排序，不信任调用方顺序）
        List<HybridRetrievalService.Candidate> dense = List.of(c(2, 0.7), c(1, 0.9));
        List<HybridRetrievalService.HybridHit> hits =
                HybridRetrievalService.fuse(dense, List.of(), 2, K);
        assertThat(hits).extracting(HybridRetrievalService.HybridHit::chunkId)
                .containsExactly(1L, 2L);
    }
}