package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 引擎版本必须能区分表格实现：v1 是文本框聚类重建，不是 PP-StructureV3。
 * 换实现不改版本串 → 旧文档不会被重识别。
 */
class OcrEngineVersionTest {

    @Test
    void currentVersionIdentifiesTableClusterImplementation() {
        assertThat(OcrEngineVersion.CURRENT).isEqualTo("paddle-gpu-3.3.1-tblcluster-v1");
    }
}