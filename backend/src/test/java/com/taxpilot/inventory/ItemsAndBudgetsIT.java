package com.taxpilot.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

/** Stock from item to purchase, sale, adjustment and closing entry; and budgets against actual figures. */
class ItemsAndBudgetsIT extends AccountingTestSupport {

    private JsonNode send(String url, String token, Object body, int status) throws Exception {
        return read(mvc.perform(authed(post(url), token).content(body(body))).andExpect(status().is(status)).andReturn());
    }

    private void invoice(String type, String party, String account, String item, String date, String qty, String price) throws Exception {
        Map<String, Object> b = new HashMap<>(Map.of("clientId", clientId, "invoiceType", type, "invoiceDate", date, "partyId", party, "gstRegistrationId", gstRegistrationId, "lines",
                List.of(Map.of("description", "Cotton shirts", "hsnSac", "6205", "accountId", acct.get(account), "itemId", item, "quantity", qty, "unitPrice", price, "gstRate", "18"))));
        if (type.equals("PURCHASE")) b.put("supplierInvoiceNumber", "P-" + date);
        String url = "/api/v1/invoices/" + send("/api/v1/invoices", accountant.token(), b, 201).get("id").asString();
        send(url + "/submit", accountant.token(), Map.of(), 200);
        send(url + "/approve", partner.token(), Map.of(), 200);
    }

    @Test
    void stockFollowsInvoicesAndReachesTheBooks() throws Exception {
        String party = send("/api/v1/parties", accountant.token(), Map.of("clientId", clientId, "partyType", "BOTH", "name", "Rao Garments", "creditDays", 30, "stateCode", "29"), 201).get("id").asString();
        Map<String, Object> item = new HashMap<>(Map.of("clientId", clientId, "code", "sh1", "name", "Shirt", "kind", "GOODS", "unit", "NOS", "hsnSac", "6205", "gstRate", "18", "openingQty", "10", "openingValue", "1000", "reorderLevel", "25"));
        String id = send("/api/v1/items", accountant.token(), item, 201).get("id").asString();
        send("/api/v1/items", accountant.token(), item, 400); // same code
        item.put("code", "sh2");
        item.put("gstRate", "17");
        send("/api/v1/items", accountant.token(), item, 400); // not a GST rate
        invoice("PURCHASE", party, "5110", id, "2026-06-01", "30", "140");
        invoice("SALES", party, "4110", id, "2026-06-10", "15", "250");
        send("/api/v1/items/" + id + "/adjustments", accountant.token(), Map.of("adjustedOn", "2026-06-20", "quantity", "-1", "reason", "Damaged"), 204);
        JsonNode s = getJson("/api/v1/items/stock?clientId=" + clientId + "&asOf=2026-06-30", accountant.token()), l = s.get("lines").get(0);
        // (1000 + 4200) / 40 = 130 each; 10 + 30 - 15 - 1 = 24
        assertThat(l.get("closing").asString()).isEqualTo("24");
        assertThat(l.get("averageCost").asString()).isEqualTo("130.00");
        assertThat(l.get("value").asString()).isEqualTo("3120.00");
        assertThat(l.get("low").asBoolean()).isTrue();
        approveJournal(send("/api/v1/items/closing-entry", accountant.token(), Map.of("clientId", clientId, "asOf", "2026-06-30"), 201).get("journalId").asString());
        assertThat(getJson("/api/v1/items/stock?clientId=" + clientId + "&asOf=2026-06-30", accountant.token()).get("difference").asString()).isEqualTo("0.00");
        send("/api/v1/items/closing-entry", accountant.token(), Map.of("clientId", clientId, "asOf", "2026-06-30"), 409);
        assertThat(send("/api/v1/items/rate-change", accountant.token(), Map.of("clientId", clientId, "hsnPrefix", "62", "fromRate", "18", "toRate", "5"), 200).get("changed").asInt()).isEqualTo(1);
    }

    @Test
    void budgetAgainstActual() throws Exception {
        postJournal("2026-05-10", "Rent", "R1", new Object[]{"5510", "30000", null}, new Object[]{"1121", null, "30000"});
        mvc.perform(authed(put("/api/v1/budgets"), accountant.token()).content(body(Map.of("clientId", clientId, "startYear", 2026, "amounts", Map.of(acct.get("5510"), "120000"))))).andExpect(status().isOk());
        JsonNode row = getJson("/api/v1/budgets?clientId=" + clientId + "&startYear=2026&asOf=2026-05-31", accountant.token()).valueStream().filter(r -> r.get("code").asString().equals("5510")).findFirst().orElseThrow();
        assertThat(row.get("expectedToDate").asString()).isEqualTo("20000.00");
        assertThat(row.get("variance").asString()).isEqualTo("10000.00");
        assertThat(row.get("usedPercent").asString()).isEqualTo("25.0");
        mvc.perform(authed(put("/api/v1/budgets"), accountant.token()).content(body(Map.of("clientId", clientId, "startYear", 2026, "amounts", Map.of(acct.get("1121"), "1"))))).andExpect(status().isBadRequest());
    }
}
