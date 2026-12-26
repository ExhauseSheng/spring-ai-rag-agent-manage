package com.example.ragagent.manage.admin.ocr;

import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.ragagent.manage.admin.ocr.entity.DocumentOcrPage;

/**
 * OCR 逐页结果（V16）。upsert 走 {@code ON DUPLICATE KEY UPDATE}：
 * 同一 (doc_id, page_no) 重写时**显式刷新 updated_at=NOW()**，不能被“值没变就不更新”吞掉。
 */
@Mapper
public interface DocumentOcrPageMapper extends BaseMapper<DocumentOcrPage> {

    @Insert("""
            INSERT INTO document_ocr_page
                (id, doc_id, page_no, `text`, markdown, is_table, content_hash, created_at, updated_at)
            VALUES
                (#{id}, #{docId}, #{pageNo}, #{text}, #{markdown}, #{isTable}, #{contentHash}, NOW(), NOW())
            ON DUPLICATE KEY UPDATE
                `text`=VALUES(`text`),
                markdown=VALUES(markdown),
                is_table=VALUES(is_table),
                content_hash=VALUES(content_hash),
                updated_at=NOW()
            """)
    int upsert(DocumentOcrPage page);

    @Select("SELECT id, doc_id, page_no, `text`, markdown, is_table, content_hash, created_at, updated_at "
            + "FROM document_ocr_page WHERE doc_id=#{docId} ORDER BY page_no")
    List<DocumentOcrPage> selectByDoc(@Param("docId") Long docId);

    @Select("SELECT COUNT(*) FROM document_ocr_page WHERE doc_id=#{docId}")
    int countByDoc(@Param("docId") Long docId);

    @Delete("DELETE FROM document_ocr_page WHERE doc_id=#{docId}")
    int deleteByDoc(@Param("docId") Long docId);

    /**
     * A1-a 配套：删掉「不在本次需要 OCR 的 pages 内」的陈旧页行（force→auto 切换后
     * {@code ocr_pages_done} 由行数派生，旧文字页行会让 done &gt; total）。
     * pages 为空时退化为按文档全删。
     */
    @Delete("""
            <script>
            DELETE FROM document_ocr_page WHERE doc_id=#{docId}
            <if test="pages != null and pages.size() > 0">
              AND page_no NOT IN
              <foreach collection="pages" item="pageNo" open="(" separator="," close=")">#{pageNo}</foreach>
            </if>
            </script>
            """)
    int deleteByDocNotInPages(@Param("docId") Long docId, @Param("pages") List<Integer> pages);
}