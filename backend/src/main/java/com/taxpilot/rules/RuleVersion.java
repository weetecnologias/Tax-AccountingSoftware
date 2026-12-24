package com.taxpilot.rules;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.taxpilot.common.ApiException;

import tools.jackson.databind.JsonNode;

/** One dated version of a statutory rule, as used by a calculation. */
public record RuleVersion(UUID id, UUID ruleId, String code, String name, String kind, int versionNo, LocalDate from,
                          LocalDate to, String status, JsonNode params) {

    /** True until a tax expert has approved the version. Provisional results may be viewed but not finalised. */
    public boolean provisional() {
        return !"APPROVED".equals(status) && !"SUPERSEDED".equals(status);
    }

    public String text(String field) {
        JsonNode n = params.get(field);
        return n == null || n.isNull() ? "" : n.asString();
    }

    public BigDecimal num(String field) {
        String t = text(field);
        if (t.isBlank()) throw ApiException.conflict("RULE_INCOMPLETE", "Rule " + code + " has no value for " + field);
        return new BigDecimal(t);
    }

    public Optional<BigDecimal> optNum(String field) {
        String t = text(field);
        return t.isBlank() ? Optional.empty() : Optional.of(new BigDecimal(t));
    }

    public int integer(String field) {
        return num(field).intValueExact();
    }

    public List<JsonNode> rows(String field) {
        List<JsonNode> out = new ArrayList<>();
        JsonNode n = params.get(field);
        if (n != null) n.forEach(out::add);
        return out;
    }

    public Optional<JsonNode> item(String key, String value) {
        return rows("items").stream().filter(r -> value.equals(r.path(key).asString(""))).findFirst();
    }
}
