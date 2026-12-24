package com.taxpilot.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

/** Cash book, settling receipts against invoices, report sign-off, chart templates and statement column layouts. */
class BooksIT extends AccountingTestSupport {

    private static final String A = "/api/v1/accounting";

    @Test
    void cashBookShowsBothSidesDailyTotalsTransfersAndNegativeCash() throws Exception {
        postJournal("2026-04-01", "Capital", null, new Object[]{"1121", "50000", null}, new Object[]{"3100", null, "50000"});
        postJournal("2026-04-02", "Cash withdrawn", null, new Object[]{"1110", "10000", null}, new Object[]{"1121", null, "10000"});
        postJournal("2026-04-02", "Tea and snacks", null, new Object[]{"5220", "400", null}, new Object[]{"1110", null, "400"});
        postJournal("2026-04-05", "Repairs", null, new Object[]{"5560", "9700", null}, new Object[]{"1110", null, "9700"});
        JsonNode book = getJson(A + "/cash-book?clientId=" + clientId + "&accountId=" + acct.get("1110") + "&from=2026-04-01&to=2026-04-30", accountant.token());
        assertThat(book.get("opening").asString()).isEqualTo("0.00");
        assertThat(book.get("days").size()).isEqualTo(2);
        JsonNode day = book.get("days").get(0);
        assertThat(day.get("receipts").asString()).isEqualTo("10000.00");
        assertThat(day.get("payments").asString()).isEqualTo("400.00");
        assertThat(day.get("closing").asString()).isEqualTo("9600.00");
        assertThat(day.get("lines").get(0).get("particulars").asString()).isEqualTo("Primary Bank Account");
        assertThat(day.get("lines").get(0).get("contra").asBoolean()).isTrue();
        assertThat(day.get("lines").get(1).get("contra").asBoolean()).isFalse();
        assertThat(book.get("closing").asString()).isEqualTo("-100.00");
        assertThat(book.get("negativeDays").get(0).asString()).isEqualTo("2026-04-05");
        // The next period opens with the closing figure of this one.
        JsonNode may = getJson(A + "/cash-book?clientId=" + clientId + "&accountId=" + acct.get("1110") + "&from=2026-05-01&to=2026-05-31", accountant.token());
        assertThat(may.get("opening").asString()).isEqualTo("-100.00");
        mvc.perform(authed(get(A + "/cash-book?clientId=" + clientId + "&accountId=" + acct.get("5560") + "&from=2026-04-01&to=2026-04-30"), accountant.token())).andExpect(status().isBadRequest());
    }

    private JsonNode allocate(String party, String line, Map<String, String> amounts, int expected) throws Exception {
        List<Map<String, String>> list = amounts.entrySet().stream().map(e -> Map.of("invoiceId", e.getKey(), "amount", e.getValue())).toList();
        return read(mvc.perform(authed(put(A + "/settlements"), accountant.token()).content(body(Map.of("clientId", clientId, "partyId", party, "kind", "RECEIVABLE", "lineId", line, "allocations", list))))
                .andExpect(status().is(expected)).andReturn());
    }

    private JsonNode ageing(String asOf) throws Exception {
        return getJson(A + "/ageing?clientId=" + clientId + "&kind=RECEIVABLE&asOf=" + asOf, accountant.token());
    }

    @Test
    void receiptsSettleTheInvoicesAPersonChooses() throws Exception {
        String party = newParty("CUSTOMER", "Mehta Garments");
        String older = postInvoice("SALES", party, "2026-04-01", "1000", Map.of()).get("id").asString();
        String newer = postInvoice("SALES", party, "2026-06-01", "1000", Map.of()).get("id").asString();
        JsonNode receipt = postJournal("2026-06-10", "Received from Mehta", "UTR1", new Object[]{"1121", "1500", null}, new Object[]{"1130", null, "1500", party});
        // Unlinked money is assumed to settle the oldest bill: 1,180 on the April bill, 320 on the June one.
        assertThat(ageing("2026-06-30").get("rows").get(0).get("buckets").get(1).asString()).isEqualTo("860.00");

        JsonNode position = getJson(A + "/settlements?clientId=" + clientId + "&partyId=" + party + "&kind=RECEIVABLE", accountant.token());
        assertThat(position.get("unallocated").asString()).isEqualTo("1500.00");
        assertThat(position.get("bills").size()).isEqualTo(2);
        String line = position.get("entries").get(0).get("lineId").asString();
        allocate(party, line, Map.of(newer, "1180.01"), 400);
        allocate(party, line, Map.of(newer, "1000", older, "600"), 400);
        JsonNode after = allocate(party, line, Map.of(newer, "1180"), 200);
        assertThat(after.get("unallocated").asString()).isEqualTo("320.00");
        assertThat(after.get("bills").get(1).get("open").asString()).isEqualTo("0.00");
        // Now the June bill is closed and the April bill, 74 days late, carries the rest.
        JsonNode aged = ageing("2026-06-30");
        assertThat(aged.get("rows").get(0).get("buckets").get(1).asString()).isEqualTo("0.00");
        assertThat(aged.get("rows").get(0).get("buckets").get(3).asString()).isEqualTo("860.00");
        assertThat(aged.get("reconciles").asBoolean()).isTrue();
        // A date before the receipt does not know about it.
        assertThat(ageing("2026-06-05").get("rows").get(0).get("outstanding").asString()).isEqualTo("2360.00");

        JsonNode auto = read(mvc.perform(authed(post(A + "/settlements/oldest-first"), accountant.token()).content(body(Map.of("clientId", clientId, "partyId", party, "kind", "RECEIVABLE")))).andExpect(status().isOk()).andReturn());
        assertThat(auto.get("unallocated").asString()).isEqualTo("0.00");
        assertThat(auto.get("bills").get(0).get("open").asString()).isEqualTo("860.00");

        // Reversing the receipt opens the bills again.
        String reversal = read(mvc.perform(authed(post(A + "/journals/" + receipt.get("id").asString() + "/reverse"), accountant.token()).content(body(Map.of("reversalDate", "2026-06-20", "reason", "Cheque returned")))).andExpect(status().is2xxSuccessful()).andReturn()).get("id").asString();
        approveJournal(reversal);
        JsonNode reversed = getJson(A + "/settlements?clientId=" + clientId + "&partyId=" + party + "&kind=RECEIVABLE", accountant.token());
        assertThat(reversed.get("openBills").asString()).isEqualTo("2360.00");
        assertThat(reversed.get("entries").size()).isZero();
    }

    @Test
    void aCreditNoteSettlesItsOwnInvoice() throws Exception {
        String party = newParty("CUSTOMER", "Rao Stores");
        postInvoice("SALES", party, "2026-04-01", "1000", Map.of());
        String newer = postInvoice("SALES", party, "2026-06-01", "1000", Map.of()).get("id").asString();
        postInvoice("CREDIT_NOTE", party, "2026-06-05", "1000", Map.of("originalInvoiceId", newer, "noteReason", "Goods returned"));
        JsonNode row = ageing("2026-06-30").get("rows").get(0);
        assertThat(row.get("buckets").get(1).asString()).isEqualTo("0.00");
        assertThat(row.get("buckets").get(3).asString()).isEqualTo("1180.00");
    }

    private JsonNode prepare(int expected) throws Exception {
        return read(mvc.perform(authed(post(A + "/report-versions"), accountant.token()).content(body(Map.of("clientId", clientId, "report", "PROFIT_LOSS", "params", Map.of("from", "2026-04-01", "to", "2027-03-31")))))
                .andExpect(status().is(expected)).andReturn());
    }

    private String pdf(String url) throws Exception {
        try (var pdf = Loader.loadPDF(mvc.perform(authed(get(url), partner.token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())) {
            return new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ");
        }
    }

    @Test
    void reportsAreReviewedAsNumberedVersionsThatKeepTheirFigures() throws Exception {
        postJournal("2026-04-10", "Cash sale", null, new Object[]{"1110", "1000", null}, new Object[]{"4110", null, "1000"});
        String query = "clientId=" + clientId + "&report=PROFIT_LOSS&from=2026-04-01&to=2027-03-31";
        assertThat(pdf(A + "/export?" + query)).contains("Draft: these figures have not been reviewed.");
        JsonNode v1 = prepare(201);
        assertThat(v1.get("versionNo").asInt()).isEqualTo(1);
        prepare(409);
        String review = A + "/report-versions/" + v1.get("id").asString() + "/review";
        mvc.perform(authed(post(review), accountant.token()).content(body(Map.of("approve", true)))).andExpect(status().isForbidden());
        mvc.perform(authed(post(review), partner.token()).content(body(Map.of("approve", false)))).andExpect(status().isBadRequest());
        mvc.perform(authed(post(review), partner.token()).content(body(Map.of("approve", true, "comment", "Agreed with bank")))).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVIEWED"));
        mvc.perform(authed(post(review), partner.token()).content(body(Map.of("approve", true)))).andExpect(status().isConflict());
        assertThat(pdf(A + "/export?" + query)).contains("Version 1. Prepared by").contains("Reviewed by Test PARTNER");
        assertThat(getJson(A + "/report-versions/state?" + query, accountant.token()).get("changed").asBoolean()).isFalse();

        postJournal("2026-04-11", "Another sale", null, new Object[]{"1110", "500", null}, new Object[]{"4110", null, "500"});
        assertThat(getJson(A + "/report-versions/state?" + query, accountant.token()).get("changed").asBoolean()).isTrue();
        assertThat(pdf(A + "/export?" + query)).contains("1,500.00").contains("have not been reviewed");
        assertThat(pdf(A + "/report-versions/" + v1.get("id").asString() + "/export")).contains("1,000.00").doesNotContain("1,500.00").contains("Reviewed by");
        assertThat(prepare(201).get("versionNo").asInt()).isEqualTo(2);
        byte[] xlsx = mvc.perform(authed(get(A + "/report-versions/" + v1.get("id").asString() + "/export?format=xlsx"), partner.token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = WorkbookFactory.create(new ByteArrayInputStream(xlsx))) {
            assertThat(wb.getSheetAt(0).getPhysicalNumberOfRows()).isGreaterThan(5);
        }
        assertThat(getJson(A + "/report-versions?clientId=" + clientId, partner.token()).size()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.update("update report_versions set status = 'PREPARED' where id = ?::uuid", v1.get("id").asString())).hasMessageContaining("cannot be changed");
    }

    @Test
    void firmsKeepTheirOwnChartsAndClientsPickUpNewLedgers() throws Exception {
        // The test client is a company, so it was given the company chart.
        assertThat(acct).containsKeys("3150", "5610").doesNotContainKey("3300");
        JsonNode built = getJson(A + "/chart-templates/IN-PARTNERSHIP", accountant.token());
        List<Map<String, Object>> accounts = new ArrayList<>();
        built.get("accounts").forEach(a -> accounts.add(json.convertValue(a, new tools.jackson.core.type.TypeReference<Map<String, Object>>() { })));
        Map<String, Object> req = new HashMap<>(Map.of("name", "Our trading chart", "entityTypes", List.of("LLP"), "accounts", accounts));
        mvc.perform(authed(post(A + "/chart-templates"), accountant.token()).content(body(req))).andExpect(status().isForbidden());
        JsonNode mine = read(mvc.perform(authed(post(A + "/chart-templates"), partner.token()).content(body(req))).andExpect(status().isCreated()).andReturn());
        String code = mine.get("code").asString();
        assertThat(mine.get("version").asInt()).isEqualTo(1);

        List<Map<String, Object>> without = accounts.stream().filter(a -> !a.get("code").equals("1141")).toList();
        Map<String, Object> broken = new HashMap<>(req);
        broken.put("accounts", without);
        broken.put("version", 1);
        mvc.perform(authed(put(A + "/chart-templates/" + code), partner.token()).content(body(broken))).andExpect(status().isBadRequest());

        Map<String, Object> cb = new HashMap<>(clientBody(randomPan('F'), "LLP"));
        cb.put("accountantId", accountant.id());
        String llp = read(mvc.perform(authed(post("/api/v1/clients"), accountant.token()).content(body(cb))).andExpect(status().isCreated()).andReturn()).get("id").asString();
        mvc.perform(authed(post(A + "/chart-of-accounts/apply-template"), accountant.token()).content(body(Map.of("clientId", llp)))).andExpect(status().isOk());
        assertThat(getJson(A + "/chart-of-accounts/update?clientId=" + llp, accountant.token()).get("update").get("template").asString()).isEqualTo(code);

        List<Map<String, Object>> more = new ArrayList<>(accounts);
        more.add(Map.of("code", "5595", "name", "Mandi Charges", "type", "EXPENSE", "group", false, "parent", "5500"));
        Map<String, Object> next = new HashMap<>(req);
        next.put("accounts", more);
        next.put("version", 1);
        mvc.perform(authed(put(A + "/chart-templates/" + code), partner.token()).content(body(next))).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(authed(put(A + "/chart-templates/" + code), partner.token()).content(body(next))).andExpect(status().isConflict());
        JsonNode update = getJson(A + "/chart-of-accounts/update?clientId=" + llp, accountant.token()).get("update");
        assertThat(update.get("missing").size()).isEqualTo(1);
        mvc.perform(authed(post(A + "/chart-of-accounts/update"), accountant.token()).content(body(Map.of("clientId", llp)))).andExpect(status().isOk()).andExpect(jsonPath("$.appliedVersion").value(2));
        JsonNode chart = getJson(A + "/chart-of-accounts?clientId=" + llp, accountant.token());
        assertThat(chart.valueStream().filter(a -> a.get("code").asString().equals("5595")).findFirst().orElseThrow().get("parentId").isNull()).isFalse();
    }

    private ResultActions upload(String path, String name, String csv, String layout) throws Exception {
        var req = multipart("/api/v1/bank-reconciliation/statements" + path).file(new MockMultipartFile("file", name, "text/csv", csv.getBytes(StandardCharsets.UTF_8)));
        if (layout != null) req = req.param("layout", layout).param("remember", "true");
        return mvc.perform(req.param("clientId", clientId).param("ledgerAccountId", acct.get("1121")).header("Authorization", "Bearer " + accountant.token()));
    }

    @Test
    void anUnknownStatementIsReadWithColumnsChosenOnceAndRemembered() throws Exception {
        String april = "Some Cooperative Bank\nBooked;x,What,Sum,Left\n04/02/2026,Salary paid,-2500.00,7500.00\n04/03/2026,Received,1000.00,8500.00\n".replace(";x", "");
        upload("", "coop.csv", april, null).andExpect(status().isBadRequest());
        JsonNode preview = read(upload("/preview", "coop.csv", april, null).andExpect(status().isOk()).andReturn());
        assertThat(preview.get("recognised").asBoolean()).isFalse();
        assertThat(preview.get("rows").get(1).get(1).asString()).isEqualTo("What");
        String layout = body(Map.of("start", 2, "columns", Map.of("DATE", 0, "DESCRIPTION", 1, "AMOUNT", 2, "BALANCE", 3), "dateFormat", "MM/dd/yyyy", "negativeIsDeposit", false));
        JsonNode done = read(upload("", "coop.csv", april, layout).andExpect(status().isCreated()).andReturn()).get("statement");
        assertThat(done.get("totalWithdrawals").asString()).isEqualTo("2500.00");
        assertThat(done.get("totalDeposits").asString()).isEqualTo("1000.00");
        assertThat(done.get("periodFrom").asString()).isEqualTo("2026-04-02");
        assertThat(done.get("warnings").size()).isZero();
        String may = "Booked,What,Sum,Left\n05/02/2026,Rent,-500.00,8000.00\n";
        assertThat(read(upload("/preview", "may.csv", may, null).andReturn()).get("saved").asBoolean()).isTrue();
        assertThat(read(upload("", "may.csv", may, null).andExpect(status().isCreated()).andReturn()).get("statement").get("periodFrom").asString()).isEqualTo("2026-05-02");
        // Two meanings for one column are refused.
        upload("", "x.csv", april + "04/04/2026,More,5.00,8505.00\n", body(Map.of("start", 2, "columns", Map.of("DATE", 0, "DESCRIPTION", 0, "AMOUNT", 2)))).andExpect(status().isBadRequest());
    }

    @Test
    void aLongStatementIsImportedInTheBackground() throws Exception {
        StringBuilder csv = new StringBuilder("Date,Narration,Withdrawal,Deposit,Balance\n");
        for (int i = 0; i < 90; i++) csv.append(LocalDate.of(2026, 4, 1).plusDays(i)).append(",Receipt ").append(i).append(",,10.00,").append((i + 1) * 10).append(".00\n");
        JsonNode queued = read(upload("", "long.csv", csv.toString(), null).andExpect(status().isCreated()).andReturn());
        assertThat(queued.get("statement").isNull()).isTrue();
        JsonNode job = null;
        for (int i = 0; i < 100; i++) {
            job = getJson("/api/v1/jobs/" + queued.get("jobId").asString(), accountant.token());
            if (List.of("DONE", "FAILED").contains(job.get("status").asString())) break;
            Thread.sleep(100);
        }
        assertThat(job.get("status").asString()).as(String.valueOf(job.get("lastError"))).isEqualTo("DONE");
        assertThat(job.get("result").get("transactions").asInt()).isEqualTo(90);
        JsonNode statement = getJson("/api/v1/bank-reconciliation/statements/" + job.get("result").get("statementId").asString(), accountant.token());
        assertThat(statement.get("importedBy").get("id").asString()).isEqualTo(accountant.id());
        assertThat(db.queryForObject("select count(*) from bank_statement_uploads", Long.class)).isZero();
        upload("", "long.csv", csv.toString(), null).andExpect(status().isConflict());
    }
}
