package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;

import org.junit.jupiter.api.Test;

class OcrPidFileTest {

    @Test
    void v2RoundTripKeepsScriptPathWithSpaces() throws Exception {
        try {
            OcrPidFile.write(18080, 123L, 456L, "tools/my ocr/serve_ocr.py");
            OcrPidFile.Entry e = OcrPidFile.read(18080).orElseThrow();
            assertThat(e.schemaVersion()).isEqualTo(2);
            assertThat(e.pid()).isEqualTo(123L);
            assertThat(e.startEpochMillis()).isEqualTo(456L);
            assertThat(e.port()).isEqualTo(18080);
            assertThat(e.scriptPath()).isEqualTo("tools/my ocr/serve_ocr.py");
        } finally {
            OcrPidFile.delete(18080);
        }
    }

    @Test
    void legacyOneLinePidFileIsUntrusted() throws Exception {
        try {
            Files.createDirectories(OcrPidFile.path(18081).getParent());
            Files.writeString(OcrPidFile.path(18081), "123\n");
            assertThat(OcrPidFile.read(18081)).isEmpty();
        } finally {
            OcrPidFile.delete(18081);
        }
    }
}
