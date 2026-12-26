package com.example.ragagent.manage.admin.ocr;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.stereotype.Component;

/**
 * 把待 OCR 页渲染成 PNG（PDF 300dpi；图片归一化 PNG）。只在 OCR worker 线程调用。
 */
@Component
public class OcrPageRenderer {

    /** 300dpi：POC-3/8 样张准确率基于该分辨率，别再降。 */
    static final float DPI = 300f;

    public record PageImage(int pageNo, byte[] png) {
    }

    public List<PageImage> render(String ext, byte[] bytes, List<Integer> pages) throws Exception {
        return render(ext, bytes, pages, DPI);
    }

    /**
     * 带 dpi 的重载（批 3-C）：旧调用方走上面的 300dpi 保行为不变；视觉链路传
     * {@code app.ocr.vision.dpi}（默认 200）以避免 300dpi 大图拖慢上传/抬高图 token。
     */
    public List<PageImage> render(String ext, byte[] bytes, List<Integer> pages, double dpi)
            throws Exception {
        if (OcrDecisionService.isImage(ext)) {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
            if (image == null) {
                throw new IllegalStateException("图片解码失败");
            }
            return List.of(new PageImage(1, png(image)));
        }
        List<PageImage> out = new ArrayList<>(pages.size());
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            PDFRenderer renderer = new PDFRenderer(pdf);
            for (int page : pages) {
                if (page < 1 || page > pdf.getNumberOfPages()) {
                    continue;
                }
                BufferedImage image = renderer.renderImageWithDPI(page - 1, (float) dpi);
                out.add(new PageImage(page, png(image)));
            }
        }
        return out;
    }

    private static byte[] png(BufferedImage image) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}