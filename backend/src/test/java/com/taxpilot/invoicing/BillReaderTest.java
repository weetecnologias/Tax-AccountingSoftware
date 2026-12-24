package com.taxpilot.invoicing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Set;

import org.junit.jupiter.api.Test;

class BillReaderTest {

    private static final String SUPPLIER = "27AAPFU0939F1ZV";

    @Test
    void readsAnOrdinaryBill() {
        BillReader.Bill b = BillReader.extract("SHARMA PAPER MART\nGSTIN: " + SUPPLIER + "\nTax Invoice No: SPM/26-27/118   Date: 05/06/2026\nDue Date: 05/07/2026\nA4 paper 48025690 100 100.00 10,000.00\nTaxable Value 10,000.00\nCGST @ 9% 900.00\nSGST @ 9% 900.00\nGrand Total 11,800.00", Set.of(), false);
        assertThat(b.supplierGstin()).isEqualTo(SUPPLIER);
        assertThat(b.invoiceNumber()).isEqualTo("SPM/26-27/118");
        assertThat(b.invoiceDate()).isEqualTo(LocalDate.of(2026, 6, 5));
        assertThat(b.taxable()).isEqualTo("10000.00");
        assertThat(b.total()).isEqualTo("11800.00");
        assertThat(b.gstRate()).isEqualTo("18");
        assertThat(b.checks()).isEmpty();
    }

    @Test
    void doesNotGuess() {
        BillReader.Bill mixed = BillReader.extract("GSTIN " + SUPPLIER + "\nInvoice No. 77 dated 1 Jun 2026\nSub Total 10,000.00\nIGST 1,170.00\nTotal 12,000.00", Set.of(SUPPLIER), true);
        assertThat(mixed.supplierGstin()).as("the client's own number is not the supplier").isNull();
        assertThat(mixed.gstRate()).isNull();
        assertThat(mixed.checks()).anyMatch(c -> c.contains("several rates")).anyMatch(c -> c.contains("do not add up")).anyMatch(c -> c.contains("GSTIN"));
        BillReader.Bill nothing = BillReader.extract("Thank you for your business", Set.of(), true);
        assertThat(nothing.invoiceNumber()).isNull();
        assertThat(nothing.total()).isNull();
        assertThat(nothing.checks()).hasSize(4);
    }
}
