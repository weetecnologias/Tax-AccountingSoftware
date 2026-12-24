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

    private static byte[] png(int width, int height) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_BYTE_BINARY), "png", out);
        return out.toByteArray();
    }

    /** A few kilobytes can claim a picture that needs gigabytes of memory. */
    @Test
    void hugePicturesAreRefusedBeforeTheyAreUnpacked() throws Exception {
        TextReader r = new TextReader("java src/test/resources/ocr/FakeOcr.java statement", Duration.ofSeconds(30));
        byte[] huge = png(20000, 20000);
        assertThatThrownBy(() -> r.read(huge, "image/png")).isInstanceOf(ApiException.class).hasMessageContaining("too large");
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            var image = new org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject(pdf, new java.io.ByteArrayInputStream(new byte[100]), org.apache.pdfbox.cos.COSName.FLATE_DECODE, 30000, 30000, 8,
                    org.apache.pdfbox.pdmodel.graphics.color.PDDeviceRGB.INSTANCE);
            try (var c = new org.apache.pdfbox.pdmodel.PDPageContentStream(pdf, page)) {
                c.drawImage(image, 0, 0, 100, 100);
            }
            pdf.save(out);
            assertThatThrownBy(() -> r.read(out.toByteArray(), "application/pdf")).isInstanceOf(ApiException.class).hasMessageContaining("too large");
        }
    }

    @Test
    void failuresOfTheProgramAreReported() throws Exception {
        assertThatThrownBy(() -> new TextReader("java src/test/resources/ocr/FakeOcr.java", Duration.ofSeconds(30)).read(png(10, 10), "image/png")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> new TextReader("no-such-program-here", Duration.ofSeconds(5)).read(png(10, 10), "image/png")).isInstanceOf(ApiException.class).hasMessageContaining("did not start");
        assertThat(TextReader.split("\"C:/Program Files/ocr.exe\" stdin stdout")).isEqualTo(List.of("C:/Program Files/ocr.exe", "stdin", "stdout"));
    }
}
