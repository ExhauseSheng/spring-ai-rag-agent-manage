package com.example.ragagent.manage.admin.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B1-B 多路配额合并（方案 §2.3）：保证每一路子问题都进最终 top5，又不被某一路/某文档霸占。
 *
 * <p><b>规则</b>：
 * <ol>
 *   <li>按 chunkId 去重（保留首次来源 = 最小子路序）；</li>
 *   <li>每子路内归一化 {@code (s-min)/(max-min)}，区间为 0 取 0.5（消除 vector/hybrid 量纲差异）；</li>
 *   <li>保底：2 路各取前 2、3 路各取前 1，按子路 round-robin 放置；</li>
 *   <li>补满：剩余候选按 norm 降序、子路内 rank 升序、子路序升序补到 limit；</li>
 *   <li>同文档最多 2 段；若因此不足 limit，末尾才放宽 cap 补满（记 {@code docCapRelaxed}）。</li>
 * </ol>
 * 最终顺序即 rank 1..N；合并只改顺序与归属，不改分数口径。</p>
 */
public final class QuotaMerger {

    /** 每个最终 hit 的交配约束：同文档最多这么多段（放宽前）。 */
    static final int MAX_PER_DOC = 2;

    /** 单条候选（来自某一路子检索）。 */
    public record Item(long chunkId, Long docId, int chunkSeq, double score, String source,
                       int subIndex, int rankInSub) {
    }

    /** 合并结果：{@code items} 已按最终 rank 排序。 */
    public record Result(List<Item> items, boolean docCapRelaxed) {
    }

    private QuotaMerger() {
    }

    /**
     * 带席位计划的合并：前 n-1 路是子问题（各 {@code subSeats} 席），最后一路是**原 query 路径**
     * （{@code origSeats} 席）。席位按计划顺序落座，其余按 norm 补满；同文档 ≤2、末尾才放宽。
     *
     * <p><b>5 席口径（实际采用，与方案 §2.3「2 路各 2」不同）</b>：子路各 1 席 + 原路径 5-n 席
     * （n=2 → 原路径 3、n=3 → 原路径 2），合计 5。调用方须保证
     * {@code subSeats*(routes-1) + origSeats <= limit}（RecallService 有夹紧 + WARN）。</p>
     *
     * <p>这是「合并不得伤害原路径」的实现：原路径的名次被预留，不会被子路挤掉。</p>
     */
    public static Result mergeWithSeats(List<List<Item>> perRoute, int limit, int subSeats, int origSeats) {
        return mergeWithSeats(perRoute, limit, subSeats, origSeats, false);
    }

    /**
     * @param diverse 席位阶段是否「文档多样性优先」：先按 doc 去重各取 1 条，再用原 rank 补满本路席位。
     *                实验臂用；默认 false（{@code seat-strategy=rank}）。
     */
    public static Result mergeWithSeats(List<List<Item>> perRoute, int limit, int subSeats,
                                        int origSeats, boolean diverse) {
        if (perRoute == null || perRoute.isEmpty() || limit <= 0) {
            return new Result(List.of(), false);
        }
        int routes = perRoute.size();
        Map<Long, Item> unique = new LinkedHashMap<>();
        Map<Long, Double> normByChunk = new LinkedHashMap<>();
        for (int sub = 0; sub < routes; sub++) {
            List<Item> items = perRoute.get(sub);
            if (items == null || items.isEmpty()) {
                continue;
            }
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            for (Item item : items) {
                min = Math.min(min, item.score());
                max = Math.max(max, item.score());
            }
            for (Item item : items) {
                double norm = (max > min) ? (item.score() - min) / (max - min) : 0.5;
                if (!unique.containsKey(item.chunkId())) {
                    unique.put(item.chunkId(), item);
                }
                normByChunk.merge(item.chunkId(), norm, Math::max);
            }
        }
        if (unique.isEmpty()) {
            return new Result(List.of(), false);
        }
        int origIndex = routes - 1;
        List<Item> chosen = new ArrayList<>(limit);
        Set<Long> chosenIds = new LinkedHashSet<>();
        Map<Long, Integer> docCount = new LinkedHashMap<>();
        for (int route = 0; route < routes && chosen.size() < limit; route++) {
            int seats = (route == origIndex) ? origSeats : subSeats;
            int taken = 0;
            List<Item> items = perRoute.get(route);
            if (items == null) {
                continue;
            }
            if (diverse) {
                // 多样化优先：本路内先按 doc 各取 1（按原 rank），再按原 rank 补满
                Set<Long> docTakenThisRoute = new LinkedHashSet<>();
                for (Item item : items) {
                    if (taken >= seats || chosen.size() >= limit) {
                        break;
                    }
                    if (!docTakenThisRoute.add(item.docId())) {
                        continue;
                    }
                    if (chosenIds.contains(item.chunkId())
                            || chosen.stream().anyMatch(c -> c.docId().equals(item.docId()))) {
                        continue;
                    }
                    chosen.add(item);
                    chosenIds.add(item.chunkId());
                    docCount.merge(item.docId(), 1, Integer::sum);
                    taken++;
                }
                for (Item item : items) {
                    if (taken >= seats || chosen.size() >= limit) {
                        break;
                    }
                    if (chosenIds.contains(item.chunkId())) {
                        continue;
                    }
                    if (docCount.getOrDefault(item.docId(), 0) >= MAX_PER_DOC) {
                        continue;
                    }
                    chosen.add(item);
                    chosenIds.add(item.chunkId());
                    docCount.merge(item.docId(), 1, Integer::sum);
                    taken++;
                }
                continue;
            }
            for (Item item : items) {
                if (taken >= seats || chosen.size() >= limit) {
                    break;
                }
                if (chosenIds.contains(item.chunkId())) {
                    taken++;
                    continue;
                }
                if (docCount.getOrDefault(item.docId(), 0) >= MAX_PER_DOC) {
                    taken++;
                    continue;
                }
                chosen.add(item);
                chosenIds.add(item.chunkId());
                docCount.merge(item.docId(), 1, Integer::sum);
                taken++;
            }
        }
        List<Item> remaining = new ArrayList<>();
        for (Item item : unique.values()) {
            if (!chosenIds.contains(item.chunkId())) {
                remaining.add(item);
            }
        }
        remaining.sort(Comparator
                .comparingDouble((Item item) -> normByChunk.getOrDefault(item.chunkId(), 0.0))
                .reversed()
                .thenComparingInt(Item::rankInSub)
                .thenComparingInt(Item::subIndex));
        boolean relaxed = false;
        for (Item item : remaining) {
            if (chosen.size() >= limit) {
                break;
            }
            if (docCount.getOrDefault(item.docId(), 0) >= MAX_PER_DOC) {
                continue;
            }
            chosen.add(item);
            chosenIds.add(item.chunkId());
            docCount.merge(item.docId(), 1, Integer::sum);
        }
        if (chosen.size() < limit) {
            for (Item item : remaining) {
                if (chosen.size() >= limit) {
                    break;
                }
                if (chosenIds.contains(item.chunkId())) {
                    continue;
                }
                chosen.add(item);
                chosenIds.add(item.chunkId());
                relaxed = true;
            }
        }
        return new Result(chosen, relaxed);
    }

    /**
     * @param perSub 每路候选人（各自按分数降序，长度可为 0）
     * @param limit  最终条数上限（通常 = topN，评测只看前 5）
     */
    public static Result merge(List<List<Item>> perSub, int limit) {
        if (perSub == null || perSub.isEmpty() || limit <= 0) {
            return new Result(List.of(), false);
        }
        int routes = perSub.size();
        // ① 去重（chunkId）：保留最小子路序/最小 rank
        Map<Long, Item> unique = new LinkedHashMap<>();
        Map<Long, Double> normByChunk = new LinkedHashMap<>();
        for (int sub = 0; sub < routes; sub++) {
            List<Item> items = perSub.get(sub);
            if (items == null || items.isEmpty()) {
                continue;
            }
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            for (Item item : items) {
                min = Math.min(min, item.score());
                max = Math.max(max, item.score());
            }
            for (Item item : items) {
                double norm = (max > min) ? (item.score() - min) / (max - min) : 0.5;
                Item existing = unique.get(item.chunkId());
                if (existing == null) {
                    unique.put(item.chunkId(), item);
                    normByChunk.put(item.chunkId(), norm);
                } else {
                    // 去重：保留更靠前的子路（同 chunk 被多路命中）
                    normByChunk.merge(item.chunkId(), norm, Math::max);
                }
            }
        }
        if (unique.isEmpty()) {
            return new Result(List.of(), false);
        }

        // ② 保底配额：2 路→各 2；3 路→各 1（round-robin）
        int quota = routes == 2 ? 2 : 1;
        List<Item> chosen = new ArrayList<>(limit);
        Set<Long> chosenIds = new LinkedHashSet<>();
        Map<Long, Integer> docCount = new LinkedHashMap<>();
        for (int round = 0; round < quota; round++) {
            for (int sub = 0; sub < routes && chosen.size() < limit; sub++) {
                List<Item> items = perSub.get(sub);
                if (items == null) {
                    continue;
                }
                int taken = 0;
                for (Item item : items) {
                    if (taken >= round + 1) {
                        break;
                    }
                    if (chosenIds.contains(item.chunkId())) {
                        taken++;
                        continue;
                    }
                    if (docCount.getOrDefault(item.docId(), 0) >= MAX_PER_DOC) {
                        taken++;
                        continue;
                    }
                    chosen.add(item);
                    chosenIds.add(item.chunkId());
                    docCount.merge(item.docId(), 1, Integer::sum);
                    break;
                }
            }
        }

        // ③ 补满：norm 降序 → 子路内 rank 升序 → 子路序升序
        List<Item> remaining = new ArrayList<>();
        for (Item item : unique.values()) {
            if (!chosenIds.contains(item.chunkId())) {
                remaining.add(item);
            }
        }
        remaining.sort(Comparator
                .comparingDouble((Item item) -> normByChunk.getOrDefault(item.chunkId(), 0.0))
                .reversed()
                .thenComparingInt(Item::rankInSub)
                .thenComparingInt(Item::subIndex));
        boolean relaxed = false;
        for (Item item : remaining) {
            if (chosen.size() >= limit) {
                break;
            }
            if (docCount.getOrDefault(item.docId(), 0) >= MAX_PER_DOC) {
                continue;
            }
            chosen.add(item);
            chosenIds.add(item.chunkId());
            docCount.merge(item.docId(), 1, Integer::sum);
        }
        // ④ 仍不足 limit 才放宽同文档上限（末尾补齐，保证够 5 条）
        if (chosen.size() < limit) {
            for (Item item : remaining) {
                if (chosen.size() >= limit) {
                    break;
                }
                if (chosenIds.contains(item.chunkId())) {
                    continue;
                }
                chosen.add(item);
                chosenIds.add(item.chunkId());
                relaxed = true;
            }
        }
        return new Result(chosen, relaxed);
    }
}