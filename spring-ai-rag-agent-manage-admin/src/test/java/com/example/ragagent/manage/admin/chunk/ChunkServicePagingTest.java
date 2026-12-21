package com.example.ragagent.manage.admin.chunk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.document.DocumentChunkMapper;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.DocumentChunk;
import com.example.ragagent.manage.admin.document.entity.KbDocument;

/** S43：分页偏移量 long 计算，page 越界/极大值 400（不是 500）。 */
class ChunkServicePagingTest {

    private static final long DOC_ID = 100L;

    private DocumentChunkMapper chunkMapper;
    private ChunkService service;

    @BeforeEach
    void setUp() {
        chunkMapper = mock(DocumentChunkMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        KbDocument doc = new KbDocument();
        doc.setId(DOC_ID);
        doc.setKbId(1L);
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc);
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        service = new ChunkService(chunkMapper, documentMapper, mock(JdbcTemplate.class),
                mock(VectorSyncService.class));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void pageOneReturnsNormalResult() {
        when(chunkMapper.selectCount(any())).thenReturn(1L);
        DocumentChunk chunk = new DocumentChunk();
        chunk.setId(11L);
        chunk.setDocId(DOC_ID);
        chunk.setSeq(1);
        chunk.setContent("内容");
        chunk.setCharCount(2);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk));

        ChunkService.Page<?> page = service.list(DOC_ID, 1);

        assertThat(page.page()).isEqualTo(1);
        assertThat(page.total()).isEqualTo(1);
    }

    @Test
    void nonPositivePageRejectedWith400() {
        assertThatThrownBy(() -> service.list(DOC_ID, 0))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("页码需从 1 开始");
        assertThatThrownBy(() -> service.list(DOC_ID, -1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("页码需从 1 开始");
    }

    @Test
    void hugePageRejectedWith400Not500() {
        // Integer.MAX_VALUE × 20 在 int 下会溢出成负数；必须 400 而不是 500
        assertThatThrownBy(() -> service.list(DOC_ID, Integer.MAX_VALUE))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("页码过大");
    }
}