package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** 批 3-A：内置 fake 必须确定性、按页号变化、零依赖，并可注入故障。 */
class OcrFakeEngineTest {

    private static OcrPageRequest request(int pageNo) {
        return new OcrPageRequest(pageNo, "fake-image".getBytes(StandardCharsets.UTF_8),
                "image/png", "zh");
    }

    @Test
    void outputDiffersByPageAndIsDeterministic() {
        OcrFakeEngine engine = new OcrFakeEngine();

        OcrPageResult page1 = engine.recognize(request(1));
        OcrPageResult page1Again = engine.recognize(request(1));
        OcrPageResult page2 = engine.recognize(request(2));

        assertThat(engine.name()).isEqualTo("fake");
        assertThat(page1.pageNo()).isEqualTo(1);
        assertThat(page1.markdown()).isEqualTo(page1Again.markdown());
        assertThat(page1.elapsedMs()).isEqualTo(page1Again.elapsedMs());
        assertThat(page1.markdown()).isNotEqualTo(page2.markdown());
        // B2：第 1 页带 GFM 表格（覆盖 is_table=true 路径），其余页纯段落（覆盖 false 路径）
        assertThat(page1.markdown()).contains("第 1 页", "page-1", "| 列A | 列B |", "| --- | --- |");
        assertThat(page2.markdown()).contains("第 2 页", "page-2").doesNotContain("|");
        assertThat(page1.elapsedMs()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void failPagesThrowInjectedFailure() {
        OcrFakeEngine engine = new OcrFakeEngine(Set.of(3));

        assertThat(engine.recognize(request(1)).markdown()).isNotBlank();
        assertThatThrownBy(() -> engine.recognize(request(3)))
                .isInstanceOf(OcrEngineException.class)
                .hasMessageContaining("fake OCR 注入失败")
                .hasMessageContaining("page=3");
    }
}