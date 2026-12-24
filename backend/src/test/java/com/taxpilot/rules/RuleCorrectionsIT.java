package com.taxpilot.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.taxpilot.AccountingTestSupport;

/** The corrections of V23, each against the figure the law gives. */
class RuleCorrectionsIT extends AccountingTestSupport {

    @Autowired
    private RuleService rules;

    private String payee(char kind, boolean pan) throws Exception {
        Map<String, Object> b = new java.util.HashMap<>(Map.of("clientId", clientId, "partyType", "VENDOR", "name", "Payee " + System.nanoTime(), "stateCode", "29", "creditDays", 15));
        if (pan) b.put("pan", randomPan(kind));
        return read(mvc.perform(authed(post("/api/v1/parties"), accountant.token()).content(body(b))).andExpect(status().isCreated()).andReturn()).get("id").asString();
    }

    private String tds(String rule, String party, String amount) throws Exception {
        return read(mvc.perform(authed(post("/api/v1/withholding/preview"), accountant.token()).content(body(Map.of("clientId", clientId, "tax", "TDS", "partyId", party, "ruleCode", rule, "eventDate", "2026-08-10", "amount", amount))))
                .andExpect(status().isOk()).andReturn()).get("taxAmount").asString();
    }

    private int sale(String date, String hsn, String rate) throws Exception {
        return mvc.perform(authed(post("/api/v1/invoices"), accountant.token()).content(body(Map.of("clientId", clientId, "invoiceType", "SALES", "partyId", newParty("CUSTOMER", "Buyer"), "invoiceDate", date, "gstRegistrationId", gstRegistrationId,
                "lines", List.of(Map.of("description", "Goods", "hsnSac", hsn, "accountId", acct.get("4110"), "quantity", "1", "unitPrice", "100", "gstRate", rate)))))).andReturn().getResponse().getStatus();
    }

    @Test
    void residentTds() throws Exception {
        assertThat(tds("TDS.DIVIDEND", payee('P', true), "9000")).isEqualTo("0.00");
        assertThat(tds("TDS.DIVIDEND", payee('P', true), "11000")).isEqualTo("1100.00");
        assertThat(tds("TDS.DIVIDEND", payee('C', true), "9000")).isEqualTo("900.00");
        assertThat(tds("TDS.DIVIDEND", payee('H', true), "9000")).isEqualTo("900.00"); // a family is not an individual shareholder
        assertThat(tds("TDS.GOODS", payee('C', false), "5100000")).isEqualTo("5000.00"); // 5% of the 1,00,000 above the limit
    }

    @Test
    void surchargeOnDividendsAbroadStopsAtFifteen() throws Exception {
        String person = payee('P', false);
        Map<String, Object> profile = Map.of("statusCode", 2, "countryCode", 265, "oldRegime", true, "foreignTaxId", "GB1", "address", "1 High Street", "email", "p@example.test", "phone", "442000000");
        mvc.perform(authed(put("/api/v1/withholding/non-residents/" + person), accountant.token()).content(body(profile))).andExpect(status().isOk());
        for (var c : Map.of("TDS.NR.DIVIDEND", "14352000.00", "TDS.NR.ROYALTY", "17097600.00").entrySet()) { // 6 crore at 20%, surcharge 15% or 37%, cess 4%
            assertThat(read(mvc.perform(authed(post("/api/v1/withholding/non-residents/preview"), accountant.token()).content(body(Map.of("clientId", clientId, "partyId", person, "ruleCode", c.getKey(), "eventDate", "2026-07-10", "amount", "60000000"))))
                    .andExpect(status().isOk()).andReturn()).get("taxAmount").asString()).as(c.getKey()).isEqualTo(c.getValue());
        }
    }

    @Test
    void gstRatesByDateAndGoods() throws Exception {
        assertThat(sale("2026-05-10", "2402", "28")).isEqualTo(400);
        assertThat(sale("2026-05-10", "2402", "40")).isEqualTo(201);
        assertThat(sale("2026-05-10", "69041000", "12")).isEqualTo(201);
        assertThat(sale("2026-05-10", "6904", "12")).isEqualTo(201);
        assertThat(sale("2026-05-10", "5208", "12")).isEqualTo(400);
        assertThat(rules.resolve("GST.RATES", LocalDate.parse("2026-01-31")).item("rate", "28")).isPresent();
        assertThat(rules.resolve("GST.RATES", LocalDate.parse("2026-02-01")).item("rate", "28")).isEmpty();
    }

    @Test
    void extendedDatesAndOldVersionsClosed() {
        LocalDate march26 = LocalDate.parse("2026-03-31"), later = LocalDate.parse("2027-03-31");
        assertThat(due("DUE.TAX_AUDIT", march26)).isEqualTo("2026-10-21");
        assertThat(due("DUE.ITR.AUDIT", march26)).isEqualTo("2026-11-21");
        assertThat(due("DUE.ITR.AUDIT", later)).isEqualTo("2027-10-31");
        assertThat(due("DUE.GSTR3B.MONTHLY", LocalDate.parse("2025-09-30"))).isEqualTo("2025-10-25");
        assertThat(due("DUE.TCS.STATEMENT", LocalDate.parse("2025-03-31"))).isEqualTo("2025-05-15");
        assertThat(db.queryForObject("select count(*) from tax_rule_versions where status='REJECTED' and review_comment like 'Replaced by version%' and drafted_by is null", Integer.class)).isEqualTo(21);
    }

    private String due(String code, LocalDate period) {
        return RuleMath.dueDate(rules.resolve(code, period), period).toString();
    }
}
