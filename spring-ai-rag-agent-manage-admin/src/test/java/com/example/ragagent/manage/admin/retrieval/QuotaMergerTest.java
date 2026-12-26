package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * B1-B 配额合并：保底配额（2 路各 2 / 3 路各 1）、去重、同文档上限 2、补满顺序、末尾放宽。
 */
class QuotaMergerTest {

    private static QuotaMerger.Item item(long chunkId, long docId, double score, int sub, int rankInSub) {
        return new QuotaMerger.Item(chunkId, docId, (int) chunkId, score, "vector", sub, rankInSub);
    }

    private static List<QuotaMerger.Item> sub(int subIndex, long... chunkIds) {
        List<QuotaMerger.Item> out = new ArrayList<>();
        for (int i = 0; i < chunkIds.length; i++) {
            out.add(item(chunkIds[i], 100L + chunkIds[i], 1.0 - i * 0.1, subIndex, i));
        }
        return out;
    }

    @Test
    void twoRoutesKeepTwoSeatsEach() {
        QuotaMerger.Result result = QuotaMerger.merge(
                List.of(sub(0, 1, 2, 3, 4), sub(1, 11, 12, 13, 14)), 5);

        assertThat(result.items()).hasSize(5);
        // 前 4 席 = 两路各 2（round-robin：s1#1, s2#1, s1#2, s2#2）
        assertThat(result.items().subList(0, 4)).extracting(QuotaMerger.Item::chunkId)
                .containsExactly(1L, 11L, 2L, 12L);
        assertThat(result.items().get(4).subIndex()).isIn(0, 1);
    }

    @Test
    void threeRoutesKeepOneSeatEach() {
        QuotaMerger.Result result = QuotaMerger.merge(
                List.of(sub(0, 1, 2, 3), sub(1, 11, 12, 13), sub(2, 21, 22, 23)), 5);

        assertThat(result.items()).hasSize(5);
        assertThat(result.items().subList(0, 3)).extracting(QuotaMerger.Item::chunkId)
                .containsExactly(1L, 11L, 21L);
        assertThat(result.items().subList(3, 5)).extracting(QuotaMerger.Item::subIndex)
                .containsExactlyInAnyOrder(0, 1);
    }

    @Test
    void sameChunkFromBothRoutesIsDeduplicated() {
        QuotaMerger.Result result = QuotaMerger.merge(
                List.of(sub(0, 1, 2, 3), sub(1, 1, 12, 13)), 5);

        assertThat(result.items()).extracting(QuotaMerger.Item::chunkId).doesNotHaveDuplicates();
        assertThat(result.items()).hasSizeLessThanOrEqualTo(5);
    }

    @Test
    void perDocumentCapIsTwo() {
        List<QuotaMerger.Item> a = new ArrayList<>(List.of(
                item(1, 900, 0.9, 0, 0), item(2, 900, 0.8, 0, 1), item(3, 900, 0.7, 0, 2)));
        List<QuotaMerger.Item> b = new ArrayList<>(List.of(
                item(11, 901, 0.9, 1, 0), item(12, 902, 0.8, 1, 1), item(13, 903, 0.7, 1, 2)));

        QuotaMerger.Result result = QuotaMerger.merge(List.of(a, b), 5);

        long fromDoc900 = result.items().stream().filter(it -> it.docId() == 900L).count();
        assertThat(fromDoc900).isLessThanOrEqualTo(QuotaMerger.MAX_PER_DOC);
    }

    @Test
    void docCapIsRelaxedOnlyWhenFewerThanLimit() {
        List<QuotaMerger.Item> a = new ArrayList<>(List.of(
                item(1, 900, 0.9, 0, 0), item(2, 900, 0.8, 0, 1), item(3, 900, 0.7, 0, 2)));

        QuotaMerger.Result result = QuotaMerger.merge(List.of(a), 5);

        assertThat(result.items()).hasSize(3);
        assertThat(result.docCapRelaxed()).isTrue();
    }

    @Test
    void quotaKeepsSecondRouteSeatWhenFirstRouteHasMoreCandidates() {
        // 保底的真正作用：子路 A 有 5 条，子路 B 只有 2 条。没有保底时按 norm 补满会得到
        // A1,B1,A2,A3,A4（B2 被挤掉）；有保底则是 A1,B1,A2,B2,A3。
        List<QuotaMerger.Item> a = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            a.add(item(100 + i, 800 + i, 1.0 - i * 0.1, 0, i));
        }
        List<QuotaMerger.Item> b = new ArrayList<>(List.of(
                item(200, 900, 1.0, 1, 0), item(201, 901, 0.0, 1, 1)));

        QuotaMerger.Result result = QuotaMerger.merge(List.of(a, b), 5);

        assertThat(result.items()).extracting(QuotaMerger.Item::chunkId)
                .containsExactly(100L, 200L, 101L, 201L, 102L);
    }

    @Test
    void seatsKeepOriginalPathSeatsBeforeFill() {
        // 变体 A：两子路各 1 席 + 原路径 2 席；变体 B：原路径 3 席
        List<List<QuotaMerger.Item>> routes = List.of(
                sub(0, 1, 2, 3), sub(1, 11, 12, 13), sub(2, 21, 22, 23));

        QuotaMerger.Result variantA = QuotaMerger.mergeWithSeats(routes, 5, 1, 2);
        assertThat(variantA.items()).extracting(QuotaMerger.Item::chunkId)
                .containsExactly(1L, 11L, 21L, 22L, 2L);
        assertThat(variantA.items()).extracting(QuotaMerger.Item::subIndex)
                .contains(2);

        QuotaMerger.Result variantB = QuotaMerger.mergeWithSeats(routes, 5, 1, 3);
        assertThat(variantB.items()).extracting(QuotaMerger.Item::chunkId)
                .containsExactly(1L, 11L, 21L, 22L, 23L);
    }

    @Test
    void originalPathSeatIsPreservedEvenWhenSubScoresAreHigher() {
        // 原路径名次被预留：即使子路 norm 更高，orig#1 也进最终 5（LOSE=0 的机制保证）
        List<List<QuotaMerger.Item>> routes = List.of(sub(0, 1, 2), sub(1, 11, 12),
                List.of(item(901, 700, 0.01, 2, 0)));

        QuotaMerger.Result result = QuotaMerger.mergeWithSeats(routes, 5, 1, 2);

        assertThat(result.items()).extracting(QuotaMerger.Item::chunkId).contains(901L);
        assertThat(result.items().indexOf(result.items().stream()
                .filter(it -> it.chunkId() == 901L).findFirst().orElseThrow())).isLessThan(3);
    }

    @Test
    void diverseStrategyTakesOnePerDocumentBeforeSecondSeat() {
        // 单路 4 条、其中前两条同 doc：rank 取 [1,2]（同 doc），diverse 取 [1,3]（换 doc）
        List<List<QuotaMerger.Item>> routes = List.of(List.of(
                item(1, 700, 0.9, 0, 0), item(2, 700, 0.8, 0, 1),
                item(3, 800, 0.7, 0, 2), item(4, 900, 0.6, 0, 3)));

        QuotaMerger.Result rank = QuotaMerger.mergeWithSeats(routes, 5, 1, 2, false);
        assertThat(rank.items().subList(0, 2)).extracting(QuotaMerger.Item::chunkId)
                .containsExactly(1L, 2L);

        QuotaMerger.Result diverse = QuotaMerger.mergeWithSeats(routes, 5, 1, 2, true);
        assertThat(diverse.items().subList(0, 2)).extracting(QuotaMerger.Item::chunkId)
                .as("多样化：第一轮席位按 doc 去重").containsExactly(1L, 3L);
    }

    @Test
    void emptyRouteSubListIsTolerated() {
        QuotaMerger.Result result = QuotaMerger.merge(
                List.of(sub(0, 1, 2), List.of(), sub(2, 21, 22)), 5);

        assertThat(result.items()).isNotEmpty();
        assertThat(result.items().get(0).chunkId()).isEqualTo(1L);
    }
}