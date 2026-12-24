package com.taxpilot.incometax;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

/** TDS from payment to filed statement, assets to depreciation journal, and a company's tax computation. */
class DirectTaxWorkflowIT extends AccountingTestSupport {

    private JsonNode send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, String token, Object body, int status) throws Exception {
        return read(mvc.perform(authed(req, token).content(body(body))).andExpect(status().is(status)).andReturn());
    }

    private JsonNode prepare(String type, String from, String to, Map<String, Object> inputs) throws Exception {
        return send(put("/api/v1/returns"), accountant.token(), Map.of("clientId", clientId, "type", type, "periodStart", from, "periodEnd", to, "inputs", inputs), 200);
    }

    private void approve(JsonNode f) throws Exception {
        String url = "/api/v1/returns/" + f.get("id").asString();
        send(post(url + "/submit"), accountant.token(), Map.of(), 200);
        send(post(url + "/approve"), partner.token(), Map.of(), 200);
    }

    private static String figure(JsonNode filing, String label) {
        return filing.get("data").get("figures").valueStream().filter(f -> f.get("label").asString().equals(label)).findFirst().orElseThrow(() -> new AssertionError(label + " not in " + filing.get("data").get("figures"))).get("value").asString();
    }

    @Test
    void tdsFromDeductionToFiledStatement() throws Exception {
        String vendor = send(post("/api/v1/parties"), accountant.token(), Map.of("clientId", clientId, "partyType", "VENDOR", "name", "Rapid Transport Pvt Ltd", "creditDays", 15, "gstin", gstin("29", randomPan('C'))), 201).get("id").asString();
        Map<String, Object> e = new HashMap<>(Map.of("clientId", clientId, "tax", "TDS", "partyId", vendor, "ruleCode", "TDS.CONTRACTOR", "eventDate", "2026-07-05", "amount", "25000"));
        assertThat(send(post("/api/v1/withholding"), accountant.token(), e, 201).get("taxAmount").asString()).isEqualTo("0.00");
        e.put("eventDate", "2026-07-20");
        e.put("amount", "80000");
        JsonNode p = send(post("/api/v1/withholding/preview"), accountant.token(), e, 200);
        assertThat(p.get("taxedAmount").asString()).isEqualTo("105000.00"); // yearly limit crossed: the earlier bill is caught up
        JsonNode d = send(post("/api/v1/withholding"), accountant.token(), e, 201);
        assertThat(d.get("taxAmount").asString()).isEqualTo("2100.00");
        assertThat(d.get("journalStatus").asString()).isEqualTo("DRAFT");

        JsonNode st = prepare("TDS_STATEMENT", "2026-07-01", "2026-09-30", Map.of());
        assertThat(st.get("data").get("blockers")).hasSize(2); // no TAN, unpaid
        db.update("update clients set tan='BLRA12345B' where id=?::uuid", clientId);
        Map<String, Object> challan = new HashMap<>(Map.of("clientId", clientId, "tax", "TDS", "periodEnd", "2026-07-31", "paidOn", "2026-08-20", "referenceNo", "00123", "bsrCode", "0510002", "bankAccountId", acct.get("1121"),
                "heads", Map.of("TAX", "2000"), "withholdingIds", List.of(d.get("id").asString())));
        send(post("/api/v1/challans"), accountant.token(), challan, 400);
        challan.put("heads", Map.of("TAX", "2100", "INTEREST", "63"));
        send(post("/api/v1/challans"), accountant.token(), challan, 201);
        mvc.perform(authed(delete("/api/v1/withholding/" + d.get("id").asString()), accountant.token())).andExpect(status().isConflict());
        st = prepare("TDS_STATEMENT", "2026-07-01", "2026-09-30", Map.of());
        assertThat(figure(st, "Interest for late payment")).isEqualTo("63.00"); // 1.5% for July and August
        approve(st);
        assertThat(send(post("/api/v1/returns/" + st.get("id").asString() + "/filed"), accountant.token(), Map.of("filedOn", "2026-10-20", "referenceNo", "PRN1234"), 200).get("status").asString()).isEqualTo("FILED");
    }

    @Test
    void assetsDepreciationAndCompanyTax() throws Exception {
        send(post("/api/v1/assets"), accountant.token(), Map.of("clientId", clientId, "name", "Laptops", "block", "COMPUTER", "cost", "100000", "acquiredOn", "2026-04-05", "putToUseOn", "2026-04-10"), 201);
        send(post("/api/v1/assets"), accountant.token(), Map.of("clientId", clientId, "name", "Tables", "block", "FURNITURE", "cost", "50000", "acquiredOn", "2026-12-01", "putToUseOn", "2026-12-01"), 201);
        JsonNode dep = prepare("DEPRECIATION", "2026-04-01", "2027-03-31", Map.of());
        assertThat(figure(dep, "Depreciation for income tax")).isEqualTo("42500.00"); // 40% + half of 10%
        approve(dep);
        assertThat(getJson("/api/v1/returns/" + dep.get("id").asString(), accountant.token()).get("allowedActions").valueStream().map(JsonNode::asString)).doesNotContain("RECORD_FILED");
        Map<String, Object> j = db.queryForMap("select total_debit, status from journal_entries where client_id=?::uuid and reference='DEP-2027-03-31'", clientId);
        assertThat(j.get("status")).isEqualTo("DRAFT");
        send(post("/api/v1/returns/" + dep.get("id").asString() + "/reopen"), partner.token(), Map.of("reason", "Check lives"), 200);
        assertThat(db.queryForObject("select status from journal_entries where client_id=?::uuid and reference='DEP-2027-03-31'", String.class, clientId)).isEqualTo("CANCELLED");

        // only depreciation so far: the business loss reduces the interest income of the same year
        JsonNode loss = prepare("INCOME_TAX", "2026-04-01", "2027-03-31", Map.of("otherInterest", "100000"));
        assertThat(figure(loss, "Total income")).isEqualTo("57500.00");
        assertThat(loss.get("data").get("warnings").toString()).contains("Rs. 42500.00 is set off").contains("Rs. 0.00 is left to carry forward");
        assertThat(figure(prepare("INCOME_TAX", "2026-04-01", "2027-03-31", Map.of("otherInterest", "10000")), "Total income")).isEqualTo("0.00");

        postJournal("2026-06-01", "Sales for the quarter", "S1", new Object[]{"1121", "1000000", null}, new Object[]{"4110", null, "1000000"});
        postJournal("2026-06-02", "Rent", "R1", new Object[]{"5510", "200000", null}, new Object[]{"1121", null, "200000"});
        JsonNode tax = prepare("INCOME_TAX", "2026-04-01", "2027-03-31", Map.of("tdsCredit", "150000"));
        assertThat(figure(tax, "Regime")).contains("115BAA");
        assertThat(figure(tax, "Total income")).isEqualTo("757500.00");
        assertThat(figure(tax, "Tax payable")).isEqualTo("190650.00");
        assertThat(figure(tax, "Return form")).isEqualTo("ITR-6");
        assertThat(figure(prepare("TAX_AUDIT", "2026-04-01", "2027-03-31", Map.of()), "Turnover")).isEqualTo("1000000.00");

        String csv = "category,payer,payer_tan,amount,tax_deducted\nINTEREST,State Bank,MUMS12345A,50000,5000\nBUSINESS_RECEIPTS,\"Mehta, Sons\",,900000,0\n";
        mvc.perform(multipart("/api/v1/tax-statements/import?clientId=" + clientId + "&startYear=2026&source=26AS").file(new MockMultipartFile("file", "a.csv", "text/csv", csv.getBytes())).header("Authorization", "Bearer " + accountant.token()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        assertThat(figure(prepare("INCOME_TAX", "2026-04-01", "2027-03-31", Map.of()), "Taxes paid")).isEqualTo("5000.00");
    }
}
