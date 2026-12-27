package com.example.ragagent.manage.admin.table;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;

/**
 * A6/A7 表卡片运维入口（管理员）：检索（供 B 批工具复用）与对账（重嵌入缺卡/清孤儿）。
 *
 * <p>只返回元数据，不读行；默认关时检索返回空、对账直接返回 disabled。</p>
 */
@RestController
@RequestMapping("/api/admin/table-cards")
@PreAuthorize("hasRole('ADMIN')")
public class TableCardAdminController {

    private final TableSearchService searchService;
    private final TableCardIndexService indexService;

    public TableCardAdminController(TableSearchService searchService,
                                    TableCardIndexService indexService) {
        this.searchService = searchService;
        this.indexService = indexService;
    }

    /** 检索表卡片（只当前 kb；不含样例/行数据）。 */
    @GetMapping("/search")
    public Result<Map<String, Object>> search(@RequestParam long kbId,
                                              @RequestParam(name = "q") String query,
                                              @RequestParam(defaultValue = "5") int topK) {
        List<TableSearchService.TableHit> hits = searchService.searchTables(kbId, query, topK);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", searchService.isEnabled());
        body.put("kbId", kbId);
        body.put("topK", topK);
        body.put("hits", hits);
        return Result.ok(body);
    }

    /** 预览卡片文本（管理员验收/排查；PII 规则同卡片本体）。 */
    @GetMapping("/preview")
    public Result<Map<String, Object>> preview(@RequestParam long tableId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", indexService.isEnabled());
        body.put("tableId", tableId);
        body.put("cardText", indexService.preview(tableId));
        return Result.ok(body);
    }

    /** 对账：缺卡补、过期 hash 更新、无效表删卡；不 drop 集合。 */
    @PostMapping("/reconcile")
    public Result<Map<String, Object>> reconcile(@RequestParam long kbId) {
        indexService.reconcile(kbId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", indexService.isEnabled());
        body.put("kbId", kbId);
        return Result.ok(body);
    }
}