package com.example.ragagent.manage.admin.chunk;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 分段策略工厂（技术报告 §3.5"自研 4 类 + 策略工厂"）。
 *
 * <p>启动期注入全部策略 Bean，按类型路由；未知类型回退默认策略
 * （与 {@link SplitStrategyType#from} 的兜底语义一致，防御脏数据）。</p>
 */
@Component
public class SplitStrategyFactory {

    private final Map<SplitStrategyType, SplitStrategy> strategies;

    public SplitStrategyFactory(List<SplitStrategy> all) {
        // 用具体类作 key（4 个策略类与枚举同名对应），避免注册顺序依赖
        this.strategies = Map.of(
                SplitStrategyType.RECURSIVE_SEPARATOR, pick(all, RecursiveSeparatorSplitter.class),
                SplitStrategyType.FIXED_LENGTH, pick(all, FixedLengthSplitter.class),
                SplitStrategyType.PARAGRAPH, pick(all, ParagraphSplitter.class),
                SplitStrategyType.HEADING, pick(all, HeadingSplitter.class));
    }

    private static SplitStrategy pick(List<SplitStrategy> all, Class<? extends SplitStrategy> type) {
        return all.stream()
                .filter(type::isInstance)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("缺少分段策略 Bean: " + type.getSimpleName()));
    }

    /**
     * 执行切分（参数入口断言已由调用方经 SplitParams.of 完成）。
     * 任何策略异常都在此转为 400 业务错误，避免解析任务静默失败。
     */
    public List<SplitChunk> split(SplitStrategyType type, ParsedDocument doc, SplitParams params) {
        SplitStrategy strategy = strategies.getOrDefault(type, strategies.get(SplitStrategyType.RECURSIVE_SEPARATOR));
        return strategy.split(doc, params);
    }
}
