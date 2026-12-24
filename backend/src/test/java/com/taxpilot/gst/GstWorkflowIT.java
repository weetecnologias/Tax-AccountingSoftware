package com.taxpilot.gst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

/** One month of GST from invoices to filed returns, challan, calendar and annual return. */
class GstWorkflowIT extends AccountingTestSupport {

    private record P(String id, String gstin) {
    }

    private P party(String type, String name, String state, boolean registered, String address) throws Exception {
        Map<String, Object> b = new HashMap<>(Map.of("clientId", clientId, "partyType", type, "name", name, "creditDays", 15));
        String g = gstin(state, randomPan('C'));
        if (registered) b.put("gstin", g);
        else b.put("stateCode", state);
        if (address != null) b.put("address", address);
        return new P(read(mvc.perform(authed(post("/api/v1/parties"), accountant.token()).content(body(b))).andExpect(status().isCreated()).andReturn()).get("id").asString(), g);
    }

    private String invoice(String type, P party, String date, String number, String hsn, String price, String rate, String pos) throws Exception {
        Map<String, Object> line = new HashMap<>(Map.of("description", "Cotton fabric", "accountId", acct.get(type.equals("SALES") ? "4110" : "5110"), "quantity", "1", "unitPrice", price, "gstRate", rate));
        if (hsn != null) line.put("hsnSac", hsn);
        Map<String, Object> b = new HashMap<>(Map.of("clientId", clientId, "invoiceType", type, "partyId", party.id, "invoiceDate", date, "gstRegistrationId", gstRegistrationId, "lines", List.of(line)));
        if (number != null) b.put("supplierInvoiceNumber", number);
        if (pos != null) b.put("placeOfSupply", pos);
        String id = read(mvc.perform(authed(post("/api/v1/invoices"), accountant.token()).content(body(b))).andExpect(status().isCreated()).andReturn()).get("id").asString();
        mvc.perform(authed(post("/api/v1/invoices/" + id + "/submit"), accountant.token())).andExpect(status().isOk());
        mvc.perform(authed(post("/api/v1/invoices/" + id + "/approve"), partner.token())).andExpect(status().isOk());
        return id;
    }

    private JsonNode prepare(String type, String from, String to, Map<String, Object> inputs) throws Exception {
        return read(mvc.perform(authed(put("/api/v1/returns"), accountant.token()).content(body(Map.of("clientId", clientId, "type", type, "gstRegistrationId", gstRegistrationId,
                "periodStart", from, "periodEnd", to, "inputs", inputs)))).andExpect(status().isOk()).andReturn());
    }

    private JsonNode act(JsonNode filing, String action, String token, Object body) throws Exception {
        return read(mvc.perform(authed(post("/api/v1/returns/" + filing.get("id").asString() + "/" + action), token).content(body(body))).andExpect(status().isOk()).andReturn());
    }

    private static String figure(JsonNode filing, String label) {
        return filing.get("data").get("figures").valueStream().filter(f -> f.get("label").asString().equals(label)).findFirst().orElseThrow().get("value").asString();
    }

    @Test
    void oneMonthFromInvoicesToFiledReturns() throws Exception {
        P customer = party("CUSTOMER", "Mehta Garments", "29", true, "12 MG Road, Bengaluru, Karnataka 560001"), walkIn = party("CUSTOMER", "Counter sales", "27", false, null);
        P mill = party("VENDOR", "Laxmi Mills", "29", true, null), late = party("VENDOR", "Slow Supplier", "29", true, null), motors = party("VENDOR", "City Motors", "29", true, null);
        mvc.perform(authed(post("/api/v1/work/generate"), accountant.token()).content(body(Map.of("clientId", clientId, "financialYear", "2026-27")))).andExpect(status().isOk());
        String sale = invoice("SALES", customer, "2026-04-10", null, "5208", "100000", "18", null);
        invoice("SALES", walkIn, "2026-04-12", null, "5208", "10000", "5", "27");
        String matched = invoice("PURCHASE", mill, "2026-04-05", "INV/007", "5205", "50000", "18", null);
        invoice("PURCHASE", late, "2026-04-06", "S-1", "5205", "20000", "18", null);
        String car = invoice("PURCHASE", motors, "2026-04-07", "CM-9", "8703", "10000", "18", null);

        // GSTR-2B from the portal: number written differently, one document missing in the books
        String own = gstin("29", clientPan);
        String file = """
                {"data":{"gstin":"%s","rtnprd":"042026","docdata":{"b2b":[
                 {"ctin":"%s","trdnm":"Laxmi Mills","inv":[{"inum":"INV-7","dt":"05-04-2026","val":59000,"pos":"29","rev":"N","itcavl":"Y","txval":50000,"igst":0,"cgst":4500,"sgst":4500,"cess":0}]},
                 {"ctin":"%s","trdnm":"City Motors","inv":[{"inum":"CM-9","dt":"07-04-2026","val":11800,"pos":"29","rev":"N","itcavl":"Y","items":[{"txval":10000,"igst":0,"cgst":900,"sgst":900,"cess":0}]}]},
                 {"ctin":"%s","trdnm":"Unknown Traders","inv":[{"inum":"X1","dt":"09-04-2026","val":1180,"pos":"29","rev":"N","itcavl":"Y","txval":1000,"igst":0,"cgst":90,"sgst":90,"cess":0}]}]}}}"""
                .formatted(own, mill.gstin, motors.gstin, gstin("29", randomPan('C')));
        String url = "/api/v1/gst/" + gstRegistrationId;
        mvc.perform(multipart(url + "/gstr2b?period=2026-05").file(new MockMultipartFile("file", "2b.json", "application/json", file.getBytes())).header("Authorization", "Bearer " + accountant.token()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("WRONG_PERIOD"));
        JsonNode rec = read(mvc.perform(multipart(url + "/gstr2b?period=2026-04").file(new MockMultipartFile("file", "2b.json", "application/json", file.getBytes()))
                .header("Authorization", "Bearer " + accountant.token())).andExpect(status().isOk()).andReturn());
        assertThat(rec.get("matched").asInt()).isEqualTo(2);
        assertThat(rec.get("missingInBooks").asInt()).isEqualTo(1);
        assertThat(rec.get("missingIn2b").asInt()).isEqualTo(1);
        mvc.perform(authed(put("/api/v1/gst/itc/" + car), accountant.token()).content(body(Map.of("eligibility", "BLOCKED")))).andExpect(status().isBadRequest());
        mvc.perform(authed(put("/api/v1/gst/itc/" + car), accountant.token()).content(body(Map.of("eligibility", "BLOCKED", "reason", "Section 17(5): motor car")))).andExpect(status().isNoContent());

        // GSTR-1
        JsonNode g1 = prepare("GSTR1", "2026-04-01", "2026-04-30", Map.of());
        assertThat(figure(g1, "Total tax")).isEqualTo("18500.00");
        assertThat(g1.get("data").get("blockers")).isEmpty();
        mvc.perform(authed(get("/api/v1/returns/" + g1.get("id").asString() + "/export?format=JSON"), accountant.token())).andExpect(status().isConflict());
        act(g1, "submit", accountant.token(), Map.of());
        mvc.perform(authed(post("/api/v1/returns/" + g1.get("id").asString() + "/approve"), accountant.token())).andExpect(status().isForbidden());
        act(g1, "approve", partner.token(), Map.of());
        JsonNode upload = read(mvc.perform(authed(get("/api/v1/returns/" + g1.get("id").asString() + "/export?format=JSON"), accountant.token())).andExpect(status().isOk()).andReturn());
        assertThat(upload.get("fp").asString()).isEqualTo("042026");
        assertThat(upload.get("b2b").get(0).get("ctin").asString()).isEqualTo(customer.gstin);
        assertThat(upload.get("b2cs").get(0).get("iamt").decimalValue()).isEqualByComparingTo("500");
        assertThat(upload.get("hsn").has("hsn_b2b") && upload.get("hsn").has("hsn_b2c")).isTrue();

        // GSTR-3B: only the matched, unblocked purchase gives credit
        JsonNode g3 = prepare("GSTR3B", "2026-04-01", "2026-04-30", Map.of("filingDate", "2026-05-30"));
        assertThat(figure(g3, "Credit used")).isEqualTo("9000.00");
        assertThat(figure(g3, "Payable in cash")).isEqualTo("9500.00");
        assertThat(g3.get("data").get("values").get("interest").asString()).isEqualTo("46.85"); // 9500 × 18% × 10 / 365
        assertThat(g3.get("data").get("values").get("lateFee").asString()).isEqualTo("500.00");
        act(g3, "submit", accountant.token(), Map.of());
        act(g3, "approve", partner.token(), Map.of());
        mvc.perform(authed(put("/api/v1/gst/itc/" + matched), accountant.token()).content(body(Map.of("eligibility", "BLOCKED", "reason", "x")))).andExpect(status().isConflict());
        String id = g3.get("id").asString();
        assertThatThrownBy(() -> db.update("update tax_filings set data='{}' where id=?::uuid", id)).hasStackTraceContaining("cannot be changed");
        JsonNode filed = act(g3, "filed", accountant.token(), Map.of("filedOn", "2026-05-30", "referenceNo", "AA290426000001X"));
        assertThat(filed.get("status").asString()).isEqualTo("FILED");
        mvc.perform(authed(delete("/api/v1/returns/" + id), accountant.token())).andExpect(status().isConflict());
        assertThat(getJson("/api/v1/work/items?clientId=" + clientId + "&status=DONE", accountant.token()).get(0).get("referenceNo").asString()).isEqualTo("AA290426000001X");
        assertThat(db.queryForObject("select count(*) from journal_entries where client_id=?::uuid and reference='GSTR3B-2026-04-30' and status='DRAFT'", Long.class, clientId)).isEqualTo(1);

        // challan with its journal
        Map<String, Object> challan = new HashMap<>(Map.of("clientId", clientId, "tax", "GST", "gstRegistrationId", gstRegistrationId, "periodEnd", "2026-04-30", "paidOn", "2026-05-30",
                "referenceNo", "CPIN26050001", "bankAccountId", acct.get("1121"), "heads", Map.of("IGST", "500", "CGST", "4500", "SGST", "4500", "INTEREST", "46.85", "LATE_FEE", "500")));
        JsonNode c = read(mvc.perform(authed(post("/api/v1/challans"), accountant.token()).content(body(challan))).andExpect(status().isCreated()).andReturn());
        assertThat(c.get("total").asString()).isEqualTo("10046.85");
        assertThat(c.get("journalStatus").asString()).isEqualTo("DRAFT");
        mvc.perform(authed(post("/api/v1/challans"), accountant.token()).content(body(challan))).andExpect(status().isConflict());

        // the next month does not claim the same credit again, and late 2B documents are picked up
        JsonNode may = prepare("GSTR3B", "2026-05-01", "2026-05-31", Map.of());
        assertThat(figure(may, "Credit used")).isEqualTo("0.00");
        String csv = "supplier_gstin,supplier_name,doc_type,doc_number,doc_date,taxable,igst,cgst,sgst,cess,reverse_charge,itc_available\n" + late.gstin + ",Slow Supplier,INVOICE,S-1,2026-04-06,20000,0,1800,1800,0,N,Y\n";
        mvc.perform(multipart(url + "/gstr2b?period=2026-05").file(new MockMultipartFile("file", "2b.csv", "text/csv", csv.getBytes())).header("Authorization", "Bearer " + accountant.token())).andExpect(status().isOk());
        assertThat(getJson("/api/v1/returns/" + may.get("id").asString(), accountant.token()).get("booksChanged").asBoolean()).isTrue();
        assertThat(figure(prepare("GSTR3B", "2026-05-01", "2026-05-31", Map.of()), "Credit carried forward")).isEqualTo("3600.00");

        assertThat(figure(prepare("GSTR9", "2026-04-01", "2027-03-31", Map.of()), "Turnover (books)")).isEqualTo("110000.00");
        for (String f : List.of("PDF", "XLSX")) mvc.perform(authed(get("/api/v1/returns/" + id + "/export?format=" + f), accountant.token())).andExpect(status().isOk());

        // e-invoice file needs complete addresses; the IRN comes from the portal
        String portal = "/api/v1/invoices/" + sale + "/portal";
        mvc.perform(authed(get(portal + "/file?kind=EINVOICE"), accountant.token())).andExpect(status().isConflict());
        db.update("update gst_registrations set principal_place='4 Mill Road, Mysuru, Karnataka 570001' where id=?::uuid", gstRegistrationId);
        JsonNode e = read(mvc.perform(authed(get(portal + "/file?kind=EINVOICE"), accountant.token())).andExpect(status().isOk()).andReturn()).get(0);
        assertThat(e.get("SellerDtls").get("Pin").asInt()).isEqualTo(570001);
        assertThat(e.get("ValDtls").get("TotInvVal").decimalValue()).isEqualByComparingTo("118000");
        mvc.perform(authed(get(portal + "/file?kind=EWAY&vehicleNo=KA01AB1234&distanceKm=150"), accountant.token())).andExpect(status().isOk());
        mvc.perform(authed(put(portal), accountant.token()).content(body(Map.of("irn", "a".repeat(64), "ackNo", "1", "ackDate", "2026-04-10")))).andExpect(status().isOk());
        mvc.perform(authed(put(portal), accountant.token()).content(body(Map.of("irn", "b".repeat(64))))).andExpect(status().isConflict());
    }

    @Test
    void noticeRunsFromReceiptToClosureWithADeadline() throws Exception {
        JsonNode n = read(mvc.perform(authed(post("/api/v1/notices"), accountant.token()).content(body(Map.of("clientId", clientId, "tax", "GST", "noticeType", "ASMT-10", "referenceNo", "ZD290526000001",
                "issuedOn", "2026-05-01", "replyDue", "2026-05-31", "demand", "25000", "subject", "Difference between GSTR-1 and GSTR-3B")))).andExpect(status().isCreated()).andReturn());
        String url = "/api/v1/notices/" + n.get("id").asString();
        mvc.perform(authed(post(url + "/reply"), accountant.token()).content(body(Map.of("reply", "The difference is a credit note.")))).andExpect(status().isOk());
        mvc.perform(authed(post(url + "/replied"), accountant.token()).content(body(Map.of("filedOn", "2026-05-20", "referenceNo", "R1")))).andExpect(status().isConflict());
        mvc.perform(authed(post(url + "/approve"), partner.token())).andExpect(status().isOk());
        mvc.perform(authed(post(url + "/replied"), accountant.token()).content(body(Map.of("filedOn", "2026-05-20", "referenceNo", "R1")))).andExpect(status().isOk());
        mvc.perform(authed(post(url + "/close"), accountant.token())).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSED"));
        assertThat(getJson("/api/v1/work/items?clientId=" + clientId + "&kind=TASK", accountant.token()).get(0).get("status").asString()).isEqualTo("DONE");
    }

    @Test
    void setOffFollowsTheStatutoryOrder() {
        BigDecimal[] owed = {bd("100"), bd("300"), bd("300")}, credit = {bd("400"), bd("250"), bd("50")};
        Gstr3bCalculator.SetOff s = Gstr3bCalculator.setOff(owed, credit);
        assertThat(s.total()).isEqualByComparingTo("700"); // no cash is needed when IGST credit fills the shortfall first
        assertThat(owed).allSatisfy(o -> assertThat(o).isEqualByComparingTo("0"));
        assertThat(credit[0]).isEqualByComparingTo("0");
        assertThat(InwardService.normal("INV/007-26")).isEqualTo(InwardService.normal("inv-7/26"));
    }

    private static BigDecimal bd(String v) {
        return new BigDecimal(v + ".00");
    }
}
