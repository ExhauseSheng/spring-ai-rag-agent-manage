package com.example.ragagent.manage.admin.chunk;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.document.dto.ChunkView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 分段接口（功能设计 §6 契约 #11 #12）。
 * 列表按授权；增删改仅管理员（curl 直调被 @PreAuthorize 拒绝）。
 */
@RestController
@RequestMapping("/api")
public class ChunkController {

    private final ChunkService chunkService;

    public ChunkController(ChunkService chunkService) {
        this.chunkService = chunkService;
    }

    /** 分段分页列表（契约 #11：文档ID + 分页，20/页）。 */
    @GetMapping("/documents/{docId}/chunks")
    public Result<ChunkService.Page<ChunkView>> list(
            @PathVariable Long docId,
            @RequestParam(value = "page", defaultValue = "1") int page) {
        return Result.ok(chunkService.list(docId, page));
    }

    /** 新增分段（契约 #12：指定位置——afterSeq 缺省=末尾）。 */
    @PostMapping("/documents/{docId}/chunks")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ChunkView> create(@PathVariable Long docId, @Valid @RequestBody ChunkUpsertRequest req) {
        return Result.ok(chunkService.create(docId, req.content(), req.afterSeq()));
    }

    /** 编辑分段（契约 #12：≤2000 字，保存即生效）。 */
    @PutMapping("/chunks/{chunkId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ChunkView> update(@PathVariable Long chunkId, @Valid @RequestBody ChunkUpsertRequest req) {
        return Result.ok(chunkService.update(chunkId, req.content()));
    }

    /** 删除分段（契约 #12：调用方已做二次确认）。 */
    @DeleteMapping("/chunks/{chunkId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> delete(@PathVariable Long chunkId) {
        chunkService.delete(chunkId);
        return Result.ok();
    }

    /**
     * 新增/编辑入参。
     *
     * @param content  分段正文（必填；20000 是防超大请求体的粗闸——
     *                 真正的业务上限 2000 字在 Service 校验并给出统一文案）
     * @param afterSeq 新增位置：null=末尾；n=第 n 号之后（仅新增时生效）
     */
    public record ChunkUpsertRequest(
            @NotNull(message = "分段内容不能为空") @Size(max = 20000, message = "分段内容过长")
            String content,
            Integer afterSeq) {
    }
}
