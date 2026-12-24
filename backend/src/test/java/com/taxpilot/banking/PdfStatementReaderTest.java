package com.taxpilot.banking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import com.taxpilot.common.ApiException;
import com.taxpilot.documents.TextReaderTest;

class PdfStatementReaderTest {

    private static byte[] pdf(String... lines) throws Exception {
        try (PDDocument d = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            d.addPage(page);
            try (PDPageContentStream c = new PDPageContentStream(d, page)) {
                c.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 9);
                float y = 740;
                for (String line : lines) {
                    float x = 40;
                    for (String cell : line.split("\\|")) { // columns placed apart, as banks do
                        c.beginText();
                        c.newLineAtOffset(x, y);
                        c.showText(cell);
                        c.endText();
                        x += 130;
                    }
                    y -= 14;
                }
            }
            d.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void readsMultiLineNarrationAndDirectionFromBalance() throws Exception {
        var r = BankStatementParser.parse("june.pdf", pdf("Account statement|Page 1", "Opening Balance|1,00,000.00", "Date|Narration|Amount|Balance", "01/06/2026|UPI RAO TRADERS|25,000.00|1,25,000.00", "02/06/2026|NEFT RENT", "JUNE OFFICE|15,000.00|1,10,000.00",
                "Closing Balance|1,10,000.00"), TextReaderTest.plain());
        assertThat(r.rows()).hasSize(2);
        assertThat(r.rows().get(0).deposit()).isEqualByComparingTo("25000");
        assertThat(r.rows().get(1).withdrawal()).isEqualByComparingTo("15000");
        assertThat(r.rows().get(1).description()).isEqualTo("NEFT RENT JUNE OFFICE");
        assertThat(r.warnings()).isEmpty();
    }

    @Test
    void refusesWhatItCannotProve() throws Exception {
        byte[] wrong = pdf("Opening Balance|1,000.00", "01/06/2026|UPI|100.00|1,250.00");
        assertThatThrownBy(() -> BankStatementParser.parse("a.pdf", wrong, TextReaderTest.plain())).isInstanceOf(ApiException.class);
        byte[] noOpening = pdf("01/06/2026|UPI|100.00|1,250.00");
        assertThatThrownBy(() -> BankStatementParser.parse("a.pdf", noOpening, TextReaderTest.plain())).isInstanceOf(ApiException.class);
    }
}
