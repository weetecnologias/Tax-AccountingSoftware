package com.taxpilot.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.taxpilot.AccountingTestSupport;
import com.taxpilot.work.WorkService;

import tools.jackson.databind.JsonNode;

/** Rule life cycle, amendments reaching calculations, calendars and people, and the daily reminder job. */
class RuleEngineIT extends AccountingTestSupport {

    @Autowired
    RuleService rules;
    @Autowired
    WorkService work;

    @Test
    void everySeededRulePassesItsOwnTestCases() throws Exception {
        for (JsonNode r : getJson("/api/v1/tax-rules", accountant.token())) {
            for (JsonNode v : getJson("/api/v1/tax-rules/" + r.get("id").asString(), accountant.token()).get("versions")) {
                assertThat(v.get("testResults")).as(r.get("code").asString()).isNotEmpty()
                        .allSatisfy(t -> assertThat(t.get("passed").asBoolean()).as(r.get("code") + " " + t).isTrue());
            }
        }
    }

    @Test
    void amendmentIsDraftedReviewedApprovedAndMovesOpenDueDates() throws Exception {
        TestUser expert = createUser("TAX_EXPERT"), checker = createUser("TAX_EXPERT");
        generate();
        JsonNode before = item("GSTR1.MONTHLY", "2027-02-28");
        assertThat(before.get("dueDate").asString()).isEqualTo("2027-03-11");

        String rule = ruleId("DUE.GSTR1.MONTHLY");
        Map<String, Object> v = version("2027-02-01", Map.of("monthOffset", "1", "day", "14", "overrides", List.of()),
                List.of(Map.of("input", Map.of("periodEnd", "2027-02-28"), "expect", "2027-03-13")));
        mvc.perform(authed(post("/api/v1/tax-rules/" + rule + "/versions"), partner.token()).content(body(v))).andExpect(status().isForbidden());
        JsonNode draft = newest(read(mvc.perform(authed(post("/api/v1/tax-rules/" + rule + "/versions"), expert.token()).content(body(v)))
                .andExpect(status().isCreated()).andReturn()));
        String id = draft.get("id").asString();
        mvc.perform(authed(post("/api/v1/tax-rules/versions/" + id + "/submit"), expert.token())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TESTS_FAILED"));
        v.put("testCases", List.of(Map.of("input", Map.of("periodEnd", "2027-02-28"), "expect", "2027-03-14")));
        mvc.perform(authed(put("/api/v1/tax-rules/versions/" + id), expert.token()).content(body(v))).andExpect(status().isOk());
        mvc.perform(authed(post("/api/v1/tax-rules/versions/" + id + "/submit"), expert.token())).andExpect(status().isOk());

        // a version in review does not affect anyone yet
        assertThat(rules.resolve("DUE.GSTR1.MONTHLY", LocalDate.parse("2027-02-28")).integer("day")).isEqualTo(11);
        JsonNode impact = getJson("/api/v1/tax-rules/versions/" + id + "/impact", expert.token());
        assertThat(impact.get("firms").get(0).get("openDueDates").asLong()).isGreaterThanOrEqualTo(2);

        setSelfApproval(false);
        try {
            mvc.perform(authed(post("/api/v1/tax-rules/versions/" + id + "/approve"), expert.token())).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("MAKER_CHECKER"));
        } finally {
            setSelfApproval(true);
        }
        mvc.perform(authed(post("/api/v1/tax-rules/versions/" + id + "/approve"), checker.token())).andExpect(status().isOk());

        assertThat(item("GSTR1.MONTHLY", "2027-02-28").get("dueDate").asString()).isEqualTo("2027-03-14");
        assertThat(item("GSTR1.MONTHLY", "2027-01-31").get("dueDate").asString()).isEqualTo("2027-02-11"); // earlier periods keep the old rule
        assertThat(getJson("/api/v1/notifications", accountant.token()).get("items").valueStream()
                .filter(n -> n.get("kind").asString().equals("RULE_CHANGE")).map(n -> n.get("title").asString()))
                .anyMatch(t -> t.contains("GSTR-1 (monthly)"));
        mvc.perform(authed(put("/api/v1/tax-rules/versions/" + id), expert.token()).content(body(v))).andExpect(status().isConflict());
        assertThatThrownBy(() -> db.update("update tax_rule_versions set parameters = '{}' where id = ?::uuid", id))
                .hasStackTraceContaining("immutable");
    }

    @Test
    void finalResultsNeedAnApprovedRule() {
        LocalDate d = LocalDate.parse("2026-10-01");
        RuleVersion open = rules.resolve("GST.RATES", d);
        RuleVersion provisional = new RuleVersion(open.id(), open.ruleId(), open.code(), open.name(), open.kind(), 9, d, null, "IN_REVIEW", open.params());
        assertThatThrownBy(() -> rules.requireApproved(provisional)).hasMessageContaining("tax expert must approve");
    }

    @Test
    void timeOfSupplyPicksTheMiddleDate() {
        LocalDate before = LocalDate.parse("2025-09-10"), after = LocalDate.parse("2025-10-05"), later = LocalDate.parse("2025-10-20");
        assertThat(RuleMath.gstRateDate(null, after, null)).isEqualTo(after);
        assertThat(RuleMath.gstRateDate(before, after, later)).isEqualTo(after);          // supplied before, billed and paid after: new rate
        assertThat(RuleMath.gstRateDate(before, before, later)).isEqualTo(before);        // supplied and billed before: old rate
        assertThat(RuleMath.gstRateDate(after, before, before)).isEqualTo(before);        // billed and paid before: old rate
        assertThat(RuleMath.gstRateDate(before, after, null)).isEqualTo(after);
    }

    @Test
    void withholdingCatchesUpWhenTheYearlyLimitIsCrossed() {
        RuleVersion r = rules.resolve("TDS.CONTRACTOR", LocalDate.parse("2026-10-01"));
        BigDecimal prior = new BigDecimal("80000");
        assertThat(RuleMath.withhold(r, new BigDecimal("25000"), prior, prior, true, true).tax()).isEqualByComparingTo("1050");
        assertThat(RuleMath.withhold(r, new BigDecimal("40000"), BigDecimal.ZERO, BigDecimal.ZERO, true, false).rate()).isEqualByComparingTo("20");
    }

    @Test
    void filingNeedsAReferenceAndRemindersAreSentOnce() throws Exception {
        generate();
        JsonNode i = item("GSTR3B.MONTHLY", "2026-04-30");
        Map<String, Object> u = new HashMap<>(Map.of("status", "DONE", "version", i.get("version").asLong()));
        String url = "/api/v1/work/items/" + i.get("id").asString();
        mvc.perform(authed(put(url), accountant.token()).content(body(u))).andExpect(status().isBadRequest());
        u.put("referenceNo", "AA2905260000001");
        mvc.perform(authed(put(url), accountant.token()).content(body(u))).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));

        long count = getJson("/api/v1/work/items?clientId=" + clientId, accountant.token()).size();
        work.runDaily(LocalDate.parse("2026-06-11"));
        work.runDaily(LocalDate.parse("2026-06-11"));
        assertThat(getJson("/api/v1/work/items?clientId=" + clientId, accountant.token()).size()).isEqualTo((int) count);
        JsonNode inbox = getJson("/api/v1/notifications?unread=true", accountant.token());
        assertThat(inbox.get("items").valueStream().filter(n -> n.get("kind").asString().equals("DUE_DATES")).toList()).hasSize(1);
        mvc.perform(authed(post("/api/v1/notifications/read-all"), accountant.token())).andExpect(status().isNoContent());
        assertThat(getJson("/api/v1/notifications", accountant.token()).get("unread").asLong()).isZero();
    }

    @Test
    void pushOnlyAcceptsBrowserVendorServices() throws Exception {
        assertThat(getJson("/api/v1/notifications/push-key", accountant.token()).get("publicKey").asString()).hasSize(87);
        for (String bad : List.of("https://127.0.0.1/x", "http://fcm.googleapis.com/x", "https://fcm.googleapis.com.evil.test/x", "https://fcm.googleapis.com:81/x")) {
            mvc.perform(authed(post("/api/v1/notifications/push-subscriptions"), accountant.token()).content(body(Map.of("endpoint", bad))))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(authed(post("/api/v1/notifications/push-subscriptions"), accountant.token())
                .content(body(Map.of("endpoint", "https://fcm.googleapis.com/fcm/send/test-" + clientId)))).andExpect(status().isNoContent());
        mvc.perform(authed(get("/api/v1/tax-rules"), null)).andExpect(status().isUnauthorized());
    }

    private void generate() throws Exception {
        mvc.perform(authed(post("/api/v1/work/generate"), accountant.token())
                .content(body(Map.of("clientId", clientId, "financialYear", "2026-27")))).andExpect(status().isOk());
    }

    private JsonNode item(String type, String periodEnd) throws Exception {
        return getJson("/api/v1/work/items?clientId=" + clientId, accountant.token()).valueStream()
                .filter(i -> i.get("typeCode").asString().equals(type) && i.get("periodEnd").asString().equals(periodEnd)).findFirst().orElseThrow();
    }

    private String ruleId(String code) throws Exception {
        return getJson("/api/v1/tax-rules", accountant.token()).valueStream().filter(r -> r.get("code").asString().equals(code))
                .findFirst().orElseThrow().get("id").asString();
    }

    private static JsonNode newest(JsonNode rule) {
        return rule.get("versions").valueStream().max(java.util.Comparator.comparingInt(v -> v.get("versionNo").asInt())).orElseThrow();
    }

    private static Map<String, Object> version(String from, Object params, Object tests) {
        return new HashMap<>(Map.of("effectiveFrom", from, "appliesTo", "All taxpayers", "legalReference", "Test notification 1/2027",
                "officialSource", "Test source", "changeNote", "Due date moved", "parameters", params, "testCases", tests));
    }
}
