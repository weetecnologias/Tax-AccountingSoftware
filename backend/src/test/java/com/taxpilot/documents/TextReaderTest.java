package com.taxpilot.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;

import com.taxpilot.common.ApiException;

public class TextReaderTest {

    /** A reader without a text recognition program. */
    public static TextReader plain() {
        return new TextReader("", Duration.ofSeconds(5));
    }

    public static byte[] scannedPdf() throws Exception {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            pdf.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void readsScansThroughTheProgramAndSaysSoWhenThereIsNone() throws Exception {
        TextReader.Text t = new TextReader("java src/test/resources/ocr/FakeOcr.java statement", Duration.ofSeconds(30)).read(scannedPdf(), "application/pdf");
        assertThat(t.scanned()).isTrue();
        assertThat(t.text()).contains("UPI RAO TRADERS");
        assertThatThrownBy(() -> plain().read(scannedPdf(), "application/pdf")).isInstanceOf(ApiException.class);
    }

    @Test
    void failuresOfTheProgramAreReported() {
        assertThatThrownBy(() -> new TextReader("java src/test/resources/ocr/FakeOcr.java", Duration.ofSeconds(30)).read(new byte[]{1, 2}, "image/png")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> new TextReader("no-such-program-here", Duration.ofSeconds(5)).read(new byte[]{1}, "image/png")).isInstanceOf(ApiException.class).hasMessageContaining("did not start");
        assertThat(TextReader.split("\"C:/Program Files/ocr.exe\" stdin stdout")).isEqualTo(List.of("C:/Program Files/ocr.exe", "stdin", "stdout"));
    }
}
