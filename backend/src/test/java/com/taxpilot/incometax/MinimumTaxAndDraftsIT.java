package com.taxpilot.incometax;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** MAT, AMT and their credit across two years, CMA projections, and the draft return in the department's layout. */
class MinimumTaxAndDraftsIT extends AccountingTestSupport {

    @Autowired
    private JsonMapper mapper;

    private JsonNode prepare(String client, String type, int year, Map<String, Object> inputs, int status) throws Exception {
        return read(mvc.perform(authed(put("/api/v1/returns"), accountant.token()).content(body(Map.of("clientId", client, "type", type, "periodStart", year + "-04-01", "periodEnd", (year + 1) + "-03-31", "inputs", inputs))))
                .andExpect(status().is(status)).andReturn());
    }

    private static String figure(JsonNode f, String label) {
        return f.get("data").get("figures").valueStream().filter(x -> x.get("label").asString().equals(label)).findFirst().orElseThrow().get("value").asString();
    }

    private static String cell(JsonNode f, String section, String row, int column) {
        JsonNode s = f.get("data").get("sections").valueStream().filter(x -> x.get("title").asString().startsWith(section)).findFirst().orElseThrow();
        return s.get("rows").valueStream().filter(x -> x.get(0).asString().equals(row)).findFirst().orElseThrow().get(column).asString();
    }

    private String client(String type, char pan) throws Exception {
        Map<String, Object> b = new HashMap<>(clientBody(randomPan(pan), type));
        b.put("accountantId", accountant.id());
        b.put("reviewerId", partner.id());
        String id = read(mvc.perform(authed(post("/api/v1/clients"), accountant.token()).content(body(b))).andExpect(status().isCreated()).andReturn()).get("id").asString();
        for (String s : List.of("UNDER_VERIFICATION", "READY_FOR_APPROVAL", "ACTIVE")) {
            String token = s.equals("ACTIVE") ? createUser("PARTNER").token() : accountant.token();
            mvc.perform(authed(post("/api/v1/clients/" + id + "/status"), token).content(body(Map.of("targetStatus", s)))).andExpect(status().isOk());
        }
        return id;
    }

    @Test
    void companyPaysMinimumTaxAndCarriesTheCredit() throws Exception {
        // normal tax: 2,00,000 at 30% + cess = 62,400; book profit 8,00,000 at 15% + cess = 1,24,800
        Map<String, Object> in = new HashMap<>(Map.of("regime", "NORMAL", "otherIncome", "800000", "otherDeductions", "600000", "bookProfitAdditions", "800000", "filingDate", "2026-10-30"));
        JsonNode first = prepare(clientId, "INCOME_TAX", 2025, in, 200);
        assertThat(figure(first, "Tax payable")).isEqualTo("124800.00");
        assertThat(cell(first, "Carried forward", "Minimum tax credit", 1)).isEqualTo("62400.00");
        String url = "/api/v1/returns/" + first.get("id").asString();
        mvc.perform(authed(post(url + "/submit"), accountant.token())).andExpect(status().isOk());
        mvc.perform(authed(post(url + "/approve"), partner.token())).andExpect(status().isOk());

        postJournal("2026-06-01", "Sales", "S1", new Object[]{"1121", "1000000", null}, new Object[]{"4110", null, "1000000"});
        postJournal("2026-06-02", "Rent", "R1", new Object[]{"5510", "200000", null}, new Object[]{"1121", null, "200000"});
        JsonNode next = prepare(clientId, "INCOME_TAX", 2026, Map.of("regime", "NORMAL", "otherDeductions", "600000"), 200);
        assertThat(figure(next, "Tax payable")).isEqualTo("116480.00"); // 14% from 2026-27, and no new credit
        assertThat(next.get("data").get("warnings").toString()).contains("Minimum tax credit of Rs. 62400.00 was left");
        assertThat(next.get("data").get("sections").toString()).doesNotContain("Carried forward to later years");
        // under the concessional regime a quarter of the year's tax can come from the old credit
        JsonNode concession = prepare(clientId, "INCOME_TAX", 2026, Map.of("regime", "CONCESSIONAL", "minimumTaxCredit", "62400"), 200);
        assertThat(figure(concession, "Tax payable")).isEqualTo("151005.00"); // 8,00,000 at 22% + 10% + 4% = 2,01,340, less 50,335
    }

    @Test
    void alternateMinimumTaxNeedsAProfitLinkedDeductionAndTwentyLakh() throws Exception {
        String person = client("PROPRIETORSHIP", 'P');
        Map<String, Object> in = new HashMap<>(Map.of("regime", "OLD", "presumptiveIncome", "3000000", "profitDeductions", "2500000"));
        // 5,00,000 taxable: rebate leaves nil tax, so AMT is 18.5% of 30,00,000 + cess
        JsonNode f = prepare(person, "INCOME_TAX", 2025, in, 200);
        assertThat(figure(f, "Tax payable")).isEqualTo("577200.00");
        assertThat(cell(f, "Carried forward", "Minimum tax credit", 1)).isEqualTo("577200.00");
        in.putAll(Map.of("presumptiveIncome", "1900000", "profitDeductions", "1400000"));
        assertThat(figure(prepare(person, "INCOME_TAX", 2025, in, 200), "Tax payable")).isEqualTo("0.00");
    }

    @Test
    void draftReturnFollowsTheOfficialLayoutAndListsWhatIsMissing() throws Exception {
        String person = client("INDIVIDUAL", 'P');
        mvc.perform(authed(put("/api/v1/work/tax-profiles/" + person), partner.token()).content(body(Map.of("businessIncome", false, "taxAudit", false, "tdsApplicable", false, "tcsApplicable", false, "advanceTax", false)))).andExpect(status().isOk());
        JsonNode f = prepare(person, "INCOME_TAX", 2025, Map.of("salary", "1500000", "savingsInterest", "12000", "otherInterest", "30000", "fatherName", "Ramesh Rao", "verifyPlace", "Mysuru", "employerCategory", "OTH", "filingDate", "2026-07-20"), 200);
        assertThat(figure(f, "Return form")).isEqualTo("ITR-1");
        String url = "/api/v1/returns/" + f.get("id").asString() + "/itr-draft";
        JsonNode d = read(mvc.perform(authed(post(url), accountant.token())).andExpect(status().isOk()).andReturn());
        assertThat(d.get("schemaProblems")).isEmpty();
        assertThat(d.get("readyForUpload").asBoolean()).isFalse();
        assertThat(d.get("missing").toString()).contains("Software ID issued by the Income Tax Department", "Bank account for the refund");
        JsonNode itr = d.get("file").get("ITR").get("ITR1");
        assertThat(itr.get("CreationInfo").has("SWCreatedBy")).isFalse(); // never invented
        assertThat(itr.get("ITR1_IncomeDeductions").get("TotalIncome").asLong()).isEqualTo(1_467_000);
        assertThat(itr.get("ITR1_TaxComputation").get("GrossTaxLiability").asLong()).isEqualTo(104_052);
        // every gap in the file is one of the listed ones
        assertThat(ItrSchema.load(mapper, "ITR-1", 2026).check(d.get("file"))).allMatch(p -> p.matches(".*(SWCreatedBy|JSONCreatedBy|Address\\.\\w+|DOB|MobileNo|EmailAddress): missing"));

        JsonNode four = prepare(person, "INCOME_TAX", 2025, Map.of("presumptiveIncome", "400000", "presumptiveSection", "44AD", "turnoverBank", "6000000", "turnoverCash", "1000000", "businessName", "Rao Stores", "businessCode", "09028", "fatherName", "Ramesh Rao", "verifyPlace", "Mysuru"), 200);
        assertThat(four.get("data").get("warnings").toString()).contains("least allowed for this turnover, Rs. 440000.00");
        JsonNode d4 = read(mvc.perform(authed(post(url), accountant.token())).andExpect(status().isOk()).andReturn());
        assertThat(d4.get("form").asString()).isEqualTo("ITR-4");
        assertThat(d4.get("schemaProblems")).isEmpty();
        // a gain taxed at a special rate rules the short forms out
        assertThat(figure(prepare(person, "INCOME_TAX", 2025, Map.of("presumptiveIncome", "400000", "stcgEquity", "5000"), 200), "Return form")).isEqualTo("ITR-3");
        // the file layout for the next assessment year is not published yet
        String later = prepare(person, "INCOME_TAX", 2026, Map.of("salary", "900000"), 200).get("id").asString();
        mvc.perform(authed(post("/api/v1/returns/" + later + "/itr-draft"), accountant.token())).andExpect(status().isConflict());
    }

    @Test
    void cmaProjectionsBalance() throws Exception {
        postJournal("2026-06-01", "Sales", "S1", new Object[]{"1121", "1000000", null}, new Object[]{"4110", null, "1000000"});
        postJournal("2026-06-02", "Rent", "R1", new Object[]{"5510", "200000", null}, new Object[]{"1121", null, "200000"});
        prepare(clientId, "CMA", 2026, Map.of("salesGrowth", "ten"), 400);
        JsonNode f = prepare(clientId, "CMA", 2026, Map.of("years", "2", "salesGrowth", "10; 20", "materialPercent", "50", "taxPercent", "25", "stockDays", "36.5", "payableDays", "73"), 200);
        assertThat(cell(f, "Form II:", "Net profit", 2)).isEqualTo("800000.00");
        assertThat(cell(f, "Form II:", "Net profit", 3)).isEqualTo("247500.00");
        assertThat(cell(f, "Form II:", "Sales", 4)).isEqualTo("1320000.00");
        assertThat(cell(f, "Form IV", "Cash and bank", 3)).isEqualTo("1102500.00");
        for (int year = 1; year <= 4; year++) assertThat(cell(f, "Form III", "Total assets", year)).isEqualTo(cell(f, "Form III", "Total liabilities", year));
        assertThat(figure(f, "Bank finance, method 2")).isEqualTo("758125.00");
        assertThat(figure(f, "Bank finance, turnover method")).isEqualTo("220000.00");
        assertThat(prepare(clientId, "CMA", 2026, Map.of("drawings", "5000000"), 200).get("data").get("warnings").toString()).contains("short of funds");
    }
}
