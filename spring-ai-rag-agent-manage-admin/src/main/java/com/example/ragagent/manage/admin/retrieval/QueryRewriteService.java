package com.example.ragagent.manage.admin.retrieval;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Query 改写编排（G3）：规则短路 → 缓存 → 小模型改写 → 失败回退原 query。
 *
 * <p><b>绝不阻塞/报错</b>：超时、非 200、空返回、解析失败一律返回原 query；
 * 调用方（Recall/Chat 检索链）不会看到 500，也不会因改写失败而慢于 timeout。</p>
 *
 * <p><b>规则短路</b>（省延迟）：含编号（如 ZX-9981）、纯大写编号、过短（&lt;8 字）、
 * 或没有指代词的问题直接返回原 query，不发起任何 HTTP。</p>
 *
 * <p><b>缓存</b>：进程内 LRU（容量可配，默认 1000）+ TTL（默认 30min），命中不计延迟；
 * 不引入新依赖（synchronized LinkedHashMap accessOrder=true）。</p>
 */
@Service
public class QueryRewriteService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriteService.class);

    /** 编号：字母 2+ 位 + 短横 + 数字（保留原样，无需改写）。 */
    private static final Pattern CODE_PATTERN = Pattern.compile("[A-Za-z]{2,}-\\d+");
    /** 纯大写/数字编号（如 SERVER8088、OPS1000）。 */
    private static final Pattern UPPER_CODE = Pattern.compile("^[A-Z0-9_\\-]{3,}$");
    /** 指代词：只有出现这些词才值得补全改写。 */
    private static final Pattern DEIXIS = Pattern.compile("它|这个|那个|其|该|上面|上述|之前|刚才|此|这|那");

    private final RetrievalProperties props;
    private final QueryRewriteClient client;

    private final Map<String, CacheEntry> cache;

    private record CacheEntry(String rewritten, long expireAt) {
    }

    public QueryRewriteService(RetrievalProperties props, QueryRewriteClient client) {
        this.props = props;
        this.client = client;
        int size = Math.max(1, props.getQueryRewrite().getCacheSize());
        this.cache = new LinkedHashMap<>(size, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                return size() > size;
            }
        };
    }

    /** 是否满足规则短路（不请求模型）。 */
    boolean shouldShortCircuit(String query) {
        if (query == null || query.isBlank() || query.length() < 8) {
            return true;
        }
        if (CODE_PATTERN.matcher(query).find() || UPPER_CODE.matcher(query.trim()).matches()) {
            return true;
        }
        return !DEIXIS.matcher(query).find();
    }

    /**
     * 全局开关入口（保持旧行为）：等价于 {@code rewrite(original, props.queryRewrite.enabled)}。
     */
    public String rewrite(String original) {
        return rewrite(original, props.getQueryRewrite().isEnabled());
    }

    /**
     * 按库生效值入口（B1）：{@code enabled} 由 {@link RetrievalPolicyResolver} 单一来源解析
     * （KB 三态 > 全局）。关闭时直接返回原 query；其余超时/失败/短路仍回退原 query。
     */
    public String rewrite(String original, boolean enabled) {
        if (!enabled) {
            return original;
        }
        if (original == null || original.isBlank()) {
            return original;
        }
        String query = original.strip();
        if (shouldShortCircuit(query)) {
            return original;
        }

        String cached = cacheGet(query);
        if (cached != null) {
            return cached;
        }

        try {
            String rewritten = client.rewrite(query);
            String cleaned = clean(rewritten);
            if (cleaned.isEmpty()) {
                return original;
            }
            cachePut(query, cleaned);
            return cleaned;
        } catch (Exception e) {
            log.warn("查询改写失败（回退原 query）reason={}",
                    com.example.ragagent.manage.admin.common.LogSafe.reason(
                            com.example.ragagent.manage.admin.common.LogSafe.REWRITE_FAILED, e));
            return original;
        }
    }

    /** 清理模型输出：取首行、去引号/多余前缀空白、限长 200。 */
    private static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.strip();
        int newline = text.indexOf('\n');
        if (newline >= 0) {
            text = text.substring(0, newline).strip();
        }
        text = text.replaceAll("^[\"'“”‘’]+|[\"'“”‘’]+$", "").strip();
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    private synchronized String cacheGet(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expireAt() < System.currentTimeMillis()) {
            cache.remove(key);
            return null;
        }
        return entry.rewritten();
    }

    private synchronized void cachePut(String key, String value) {
        long ttl = Math.max(1, props.getQueryRewrite().getCacheTtlMs());
        cache.put(key, new CacheEntry(value, System.currentTimeMillis() + ttl));
    }

    /** 供单测/排查：当前缓存条数。 */
    synchronized int cacheSize() {
        return cache.size();
    }
}