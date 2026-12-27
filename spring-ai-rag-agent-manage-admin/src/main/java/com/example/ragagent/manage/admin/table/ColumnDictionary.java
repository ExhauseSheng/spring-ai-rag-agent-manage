package com.example.ragagent.manage.admin.table;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.common.LogSafe;

/**
 * A5 种子列字典（启动加载、不可变、无热更新）。
 *
 * <p>格式：{@code canonical<TAB>synonyms(|)<TAB>type<TAB>group<TAB>priority}。
 * 冲突规则：同一 synonym 命中多条 → 取 priority 高者；同 priority 取先出现者。
 * 只记条目数与文件级告警数量，不打印列名内容以外的东西（列名本身不是客户数据）。</p>
 */
@Component
public class ColumnDictionary {

    private static final Logger log = LoggerFactory.getLogger(ColumnDictionary.class);
    /** classpath 路径（默认；可用 app.table.column-dictionary.seed 覆盖）。 */
    public static final String RESOURCE = "table/column-dictionary.tsv";

    /** 一条匹配结果。 */
    public record Match(String canonical, String type, String group, int priority,
                        boolean contains, String source) {
    }

    private final Map<String, Match> exact = new LinkedHashMap<>();
    private final List<Map.Entry<String, Match>> contains = new ArrayList<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ColumnDictionary(TableDictionaryProperties props) {
        load(props.getSeed());
    }

    /** 测试用：直接给 Reader。 */
    ColumnDictionary(Reader reader) {
        parse(reader);
    }

    private void load(String location) {
        String path = location == null || location.isBlank() ? RESOURCE
                : location.replace("classpath:", "").strip();
        InputStream stream = ColumnDictionary.class.getClassLoader().getResourceAsStream(path);
        if (stream == null) {
            log.warn("列字典种子缺失 classpath={}（按空字典处理）", path);
            return;
        }
        parse(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    private void parse(Reader reader) {
        try (BufferedReader buffered = new BufferedReader(reader)) {
            String line;
            int lineNo = 0;
            while ((line = buffered.readLine()) != null) {
                lineNo++;
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split("\t");
                if (parts.length < 5) {
                    log.warn("列字典非法行（需 5 列）line={}", lineNo);
                    continue;
                }
                String canonical = parts[0].strip();
                String type = normalizeType(parts[2].strip().toUpperCase(Locale.ROOT));
                String group = normalizeGroup(parts[3].strip().toUpperCase(Locale.ROOT));
                int priority = parsePriority(parts[4]);
                for (String synonym : parts[1].split("\\|")) {
                    String norm = TableDictionaryProperties.normalize(synonym);
                    if (norm.isEmpty()) {
                        continue;
                    }
                    Match match = new Match(canonical, type, group, priority, false, "SEED");
                    Match existing = exact.get(norm);
                    if (existing == null || match.priority() > existing.priority()) {
                        exact.put(norm, match);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("列字典读取失败（按空字典处理）reason={}",
                    LogSafe.reason(LogSafe.TABLE_EXTRACT_FAILED, e));
        }
        contains.addAll(exact.entrySet());
    }

    private static int parsePriority(String raw) {
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 类型白名单：DIM/ID 属于「分组语义」，落列时要归到 TEXT（inferred_type 只认值类型）。 */
    private static String normalizeType(String raw) {
        return switch (raw) {
            case "NUMBER", "MONEY", "DATE", "DATETIME", "BOOL" -> raw;
            default -> "TEXT";
        };
    }

    private static String normalizeGroup(String raw) {
        return switch (raw) {
            case "TIME", "ID", "DIM", "MEASURE", "TEXT", "BOOL" -> raw;
            default -> "TEXT";
        };
    }

    public int size() {
        return exact.size();
    }

    /** 精确匹配（归一化后的列名）。 */
    public Match matchExact(String normalizedName) {
        return exact.get(normalizedName);
    }

    /** 包含匹配（列名包含某别名，取最长别名，避免「客户名称全称」被「客户」抢）。 */
    public Match matchContains(String normalizedName) {
        if (normalizedName.isBlank()) {
            return null;
        }
        Map.Entry<String, Match> best = null;
        for (Map.Entry<String, Match> entry : contains) {
            if (normalizedName.contains(entry.getKey())
                    && (best == null || entry.getKey().length() > best.getKey().length())) {
                best = entry;
            }
        }
        if (best == null) {
            return null;
        }
        Match wrapped = best.getValue();
        return new Match(wrapped.canonical(), wrapped.type(), wrapped.group(),
                wrapped.priority(), true, "SEED");
    }

    /** 供测试/排查。 */
    Map<String, Match> entries() {
        return Map.copyOf(exact);
    }
}