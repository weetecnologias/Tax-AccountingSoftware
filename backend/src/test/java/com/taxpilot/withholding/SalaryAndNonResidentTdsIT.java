package com.taxpilot.withholding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

/** Salary and non-resident deductions from payment to challan, statement and the official text file. */
class SalaryAndNonResidentTdsIT extends AccountingTestSupport {

    private static final String W = "/api/v1/withholding";

    private JsonNode send(MockHttpServletRequestBuilder req, Object body, int status) throws Exception {
        return read(mvc.perform(authed(req, accountant.token()).content(body(body))).andExpect(status().is(status)).andReturn());
    }

    private String employee(String name, String pan) throws Exception {
        Map<String, Object> e = new HashMap<>(Map.of("clientId", clientId, "name", name, "joinedOn", "2026-07-01", "monthlySalary", "150000", "declared", Map.of("regime", "NEW")));
        if (pan != null) e.put("pan", pan);
        return send(post(W + "/employees"), e, 201).get("id").asString();
    }

    private String nonResident(String name, String pan, Map<String, Object> more) throws Exception {
        Map<String, Object> p = new HashMap<>(Map.of("clientId", clientId, "partyType", "VENDOR", "name", name, "creditDays", 15));
        if (pan != null) p.put("pan", pan);
        String id = send(post("/api/v1/parties"), p, 201).get("id").asString();
        Map<String, Object> profile = new HashMap<>(Map.of("statusCode", 1, "countryCode", 267));
        profile.putAll(more);
        send(put(W + "/non-residents/" + id), profile, 200);
        return id;
    }

    private void challan(String serial, List<JsonNode> entries, String tax) throws Exception {
        send(post("/api/v1/challans"), Map.of("clientId", clientId, "tax", "TDS", "periodEnd", "2026-07-31", "paidOn", "2026-08-06", "referenceNo", serial, "bsrCode", "0510002", "bankAccountId", acct.get("1121"), "heads", Map.of("TAX", tax),
                "withholdingIds", entries.stream().map(x -> x.get("id").asString()).toList()), 201);
    }

    private JsonNode approved(String type) throws Exception {
        JsonNode f = send(put("/api/v1/returns"), Map.of("clientId", clientId, "type", type, "periodStart", "2026-07-01", "periodEnd", "2026-09-30", "inputs", Map.of()), 200);
        assertThat(f.get("data").get("blockers")).isEmpty();
        String url = "/api/v1/returns/" + f.get("id").asString();
        send(post(url + "/submit"), Map.of(), 200);
        mvc.perform(authed(post(url + "/approve"), partner.token())).andExpect(status().isOk());
        return f;
    }

    private List<String[]> file(JsonNode filing) throws Exception {
        String text = mvc.perform(authed(get("/api/v1/returns/" + filing.get("id").asString() + "/export?format=JSON"), accountant.token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(text).endsWith("\r\n");
        List<String[]> rows = Arrays.stream(text.split("\r\n")).map(l -> l.split("\\^", -1)).toList();
        Map<String, Integer> sizes = Map.of("FH", 18, "BH", 72, "CD", 30, "DD", 45);
        for (int i = 0; i < rows.size(); i++) {
            assertThat(rows.get(i)).hasSize(sizes.get(rows.get(i)[1]));
            assertThat(rows.get(i)[0]).isEqualTo(String.valueOf(i + 1));
        }
        return rows;
    }

    private void completeRecords() throws Exception {
        db.update("update clients set tan='BLRA12345B', email='accounts@example.test', phone='9900000000' where id=?::uuid", clientId);
        send(post("/api/v1/clients/" + clientId + "/addresses"), Map.of("addressType", "REGISTERED", "line1", "14 Residency Road Industrial Layout Phase Two", "city", "Bengaluru", "stateCode", "29", "pincode", "560025", "country", "India"), 201);
        send(put(W + "/deductor"), Map.of("clientId", clientId, "category", "K", "personName", "Meera Rao", "designation", "Director", "personPan", randomPan('P'), "phone", "9900000001", "email", "meera@example.test"), 200);
    }

    @Test
    void salaryTaxIsTheAverageRateOfTheYear() throws Exception {
        String pan = randomPan('P'), asha = employee("Asha Nair", pan), ravi = employee("Ravi Das", null);
        // 13,50,000 for nine months less 75,000: tax 71,250 + 4% cess = 74,100, spread over nine months
        JsonNode p = send(post(W + "/salaries/preview"), Map.of("employeeId", asha, "eventDate", "2026-07-31", "amount", "150000"), 200);
        assertThat(p.get("estimatedIncome").asString()).isEqualTo("1275000.00");
        assertThat(p.get("yearTax").asString()).isEqualTo("74100.00");
        assertThat(p.get("taxAmount").asString()).isEqualTo("8233.00");
        assertThat(send(post(W + "/salaries/run"), Map.of("clientId", clientId, "eventDate", "2026-07-31"), 200).get("recorded").asInt()).isEqualTo(2);
        assertThat(send(post(W + "/salaries/run"), Map.of("clientId", clientId, "eventDate", "2026-07-31"), 200).get("skipped")).hasSize(2);
        List<JsonNode> july = getJson(W + "?clientId=" + clientId + "&tax=TDS&from=2026-07-01&to=2026-07-31", accountant.token()).valueStream().toList();
        assertThat(july).extracting(x -> x.get("taxAmount").asString()).containsExactly("8233.00", "30000.00"); // no PAN: 20%
        assertThat(july.getFirst().get("pan").asString()).doesNotContain(pan).endsWith(pan.substring(6));
        assertThat(getJson(W + "/employees?clientId=" + clientId, accountant.token()).toString()).doesNotContain(pan);
        // a bonus paid in August is taxed in August and nothing is deducted twice
        assertThat(send(post(W + "/salaries/preview"), Map.of("employeeId", asha, "eventDate", "2026-08-31", "amount", "150000"), 200).get("taxAmount").asString()).isEqualTo("8233.00");

        challan("00311", july, "38233");
        db.update("update clients set tan='BLRA12345B' where id=?::uuid", clientId);
        JsonNode f = approved("TDS_SALARY");
        String url = "/api/v1/returns/" + f.get("id").asString() + "/export?format=JSON";
        assertThat(read(mvc.perform(authed(get(url), accountant.token())).andExpect(status().isConflict()).andReturn()).toString()).contains("Address of the client", "Person responsible for TDS");
        completeRecords();
        List<String[]> rows = file(f);
        assertThat(rows).extracting(r -> r[1]).containsExactly("FH", "BH", "CD", "DD", "DD");
        String[] bh = rows.get(1), cd = rows.get(2), dd = rows.get(3), noPan = rows.get(4);
        assertThat(List.of(bh[4], bh[12], bh[14], bh[15], bh[16], bh[17], bh[25], bh[46], bh[51])).containsExactly("138", "BLRA12345B", clientPan, "202728", "202627", "Q2", "15", "38233.00", "N");
        assertThat(bh[20]).isEqualTo("14 RESIDENCY ROAD");
        assertThat(bh[24]).isEqualTo("BENGALURU");
        assertThat(List.of(cd[3], cd[4], cd[7], cd[11], cd[12], cd[14], cd[16], cd[18], cd[20])).containsExactly("1", "2", "38233.00", "38233.00", "C", "0510002", "00311", "06082026", "38233.00");
        assertThat(List.of(dd[4], dd[7], dd[8], dd[14], dd[18], dd[19], dd[23], dd[28])).containsExactly("1", pan, "ASHA NAIR", "1002", "31072026", "150000.00", "8233.00", "06082026");
        assertThat(List.of(noPan[7], noPan[31])).containsExactly("PANNOTAVBL", "C");
        assertThat(ravi).isNotEmpty();
        assertThat(db.queryForObject("select count(*) from audit_logs where action='TDS_FILE_CREATED' and entity_id=?::uuid", Long.class, f.get("id").asString())).isEqualTo(1);
        String viewer = createUser("VIEWER").token();
        mvc.perform(authed(get(url), viewer)).andExpect(status().isForbidden()); // full PANs
        // the file is refused once the books no longer match what was approved
        employee("Late Joiner", randomPan('P'));
        send(post(W + "/salaries/run"), Map.of("clientId", clientId, "eventDate", "2026-08-31"), 200);
        assertThat(read(mvc.perform(authed(get(url), accountant.token())).andExpect(status().isConflict()).andReturn()).get("code").asString()).isEqualTo("BOOKS_CHANGED");
    }

    @Test
    void nonResidentTaxUsesTheLowerRateOnlyWithItsPapers() throws Exception {
        assertThat(getJson(W + "/countries", accountant.token())).hasSizeGreaterThan(200);
        String pan = randomPan('C'), papers = nonResident("Northwind Inc", pan, Map.of("residencyValidTo", "2027-03-31", "form41Reference", "F41-1"));
        Map<String, Object> pay = new HashMap<>(Map.of("clientId", clientId, "partyId", papers, "ruleCode", "TDS.NR.ROYALTY", "eventDate", "2026-07-10", "amount", "1000000"));
        assertThat(send(post(W + "/non-residents/preview"), pay, 200).get("taxAmount").asString()).isEqualTo("208000.00"); // 20% + 4% cess
        pay.put("treatyRate", "1e-600000000"); // must be refused at once
        send(post(W + "/non-residents/preview"), pay, 400);
        pay.put("treatyRate", "10");
        JsonNode p = send(post(W + "/non-residents/preview"), pay, 200);
        assertThat(p.get("taxAmount").asString()).isEqualTo("100000.00");
        assertThat(p.get("basis").asString()).isEqualTo("Treaty");
        assertThat(p.get("remittanceForm").asString()).contains("146");
        JsonNode first = send(post(W + "/non-residents/payments"), pay, 201);

        String none = nonResident("Contoso Ltd", null, Map.of("residencyValidTo", "2027-03-31", "form41Reference", "F41-2"));
        pay.put("partyId", none);
        assertThat(send(post(W + "/non-residents/preview"), pay, 200).get("taxAmount").asString()).isEqualTo("200000.00"); // no PAN and no details: 20%
        send(put(W + "/non-residents/" + none), Map.of("statusCode", 1, "countryCode", 265, "residencyValidTo", "2027-03-31", "form41Reference", "F41-2", "foreignTaxId", "GB123", "address", "1 High Street London", "email", "pay@example.test", "phone", "442000000"), 200);
        pay.putAll(Map.of("amount", "90000", "grossUp", true));
        JsonNode second = send(post(W + "/non-residents/payments"), pay, 201); // the payee must receive 90,000, so 1,00,000 is taxed
        assertThat(second.get("amount").asString()).isEqualTo("100000.00");
        assertThat(second.get("taxAmount").asString()).isEqualTo("10000.00");
        String expired = nonResident("Fabrikam", randomPan('C'), Map.of("residencyValidTo", "2026-06-30", "form41Reference", "F41-3"));
        pay.put("partyId", expired);
        assertThat(send(post(W + "/non-residents/preview"), pay, 200).get("basis").asString()).isEqualTo("Act");
        pay.put("ruleCode", "TDS.CONTRACTOR");
        send(post(W + "/non-residents/preview"), pay, 400);

        challan("00312", List.of(first, second), "110000");
        completeRecords();
        List<String[]> rows = file(approved("TDS_NON_RESIDENT"));
        assertThat(rows.get(1)[4]).isEqualTo("144");
        String[] a = rows.get(4), b = rows.get(3); // sorted by name
        assertThat(List.of(a[7], a[11], a[13], a[14], a[15], a[16], a[20], a[27], a[29], a[36])).containsExactly(pan, "1", "N", "1057", "49", "267", "N", "10.0000", "B", "");
        assertThat(List.of(b[7], b[16], b[20], b[36], b[40])).containsExactly("PANNOTAVBL", "265", "Y", "1 HIGH STREET LONDON", "GB123");
    }

    @Test
    void residentFileCarriesTheFourDigitCodes() throws Exception {
        String vendor = send(post("/api/v1/parties"), Map.of("clientId", clientId, "partyType", "VENDOR", "name", "Rapid Transport", "creditDays", 15, "gstin", gstin("29", randomPan('C'))), 201).get("id").asString();
        JsonNode d = send(post(W), Map.of("clientId", clientId, "tax", "TDS", "partyId", vendor, "ruleCode", "TDS.CONTRACTOR", "eventDate", "2026-07-20", "amount", "100025"), 201);
        assertThat(d.get("taxAmount").asString()).isEqualTo("2000.50");
        challan("00313", List.of(d), "2001"); // rounded up to whole rupees
        completeRecords();
        JsonNode f = approved("TDS_STATEMENT");
        List<String[]> rows = file(f);
        assertThat(List.of(rows.get(1)[4], rows.get(2)[7], rows.get(2)[20], rows.get(3)[14], rows.get(3)[27])).containsExactly("140", "2001.00", "2000.50", "1024", "2.0000");
        send(post(W + "/preview"), Map.of("clientId", clientId, "tax", "TDS", "partyId", vendor, "ruleCode", "TDS.SALARY", "eventDate", "2026-07-20", "amount", "1000"), 400);
    }
}
