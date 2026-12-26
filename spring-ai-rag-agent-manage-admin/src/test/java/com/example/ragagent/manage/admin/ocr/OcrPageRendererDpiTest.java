package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;

/** 3-C：渲染 dpi 重载生效；旧 3 参入口仍为 300dpi（行为不变）。 */
class OcrPageRendererDpiTest {

    private final OcrPageRenderer renderer = new OcrPageRenderer();

    /** 1 英寸宽 × 1 英寸高的空白页：dpi N → 宽/高 N px。 */
    private static byte[] oneInchPdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage(new PDRectangle(72f, 72f)));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static int width(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        return image.getWidth();
    }

    @Test
    void visionDpiIsAppliedAndOldEntryPointStaysThreeHundred() throws Exception {
        byte[] pdf = oneInchPdf();

        byte[] png200 = renderer.render("pdf", pdf, List.of(1), 200).get(0).png();
        byte[] png300 = renderer.render("pdf", pdf, List.of(1)).get(0).png();

        assertThat(width(png200)).as("200dpi → 1in 页宽 ≈200px（±2）").isBetween(198, 202);
        assertThat(width(png300)).as("旧 3 参入口保持 300dpi").isBetween(298, 302);
    }
}