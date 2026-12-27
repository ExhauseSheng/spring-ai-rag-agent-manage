package com.example.ragagent.manage.admin.table;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.stereotype.Component;

/** 按扩展名选提取器；无匹配 → 上层返回 UNSUPPORTED（不报错）。 */
@Component
public class TableExtractorRegistry {

    private final List<TableExtractor> extractors;

    public TableExtractorRegistry(List<TableExtractor> extractors) {
        this.extractors = extractors == null ? List.of() : List.copyOf(extractors);
    }

    /** 匹配的提取器（无则 empty）。 */
    public Optional<TableExtractor> find(String ext) {
        if (ext == null || ext.isBlank()) {
            return Optional.empty();
        }
        String normalized = ext.toLowerCase(Locale.ROOT);
        for (TableExtractor extractor : extractors) {
            if (extractor.supports(normalized)) {
                return Optional.of(extractor);
            }
        }
        return Optional.empty();
    }

    /** 是否支持该扩展名（供接入层快速判断，避免白开流）。 */
    public boolean supports(String ext) {
        return find(ext).isPresent();
    }

    public List<TableExtractor> extractors() {
        return extractors;
    }
}