package com.taxpilot.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.taxpilot.AccountingTestSupport;

import tools.jackson.databind.JsonNode;

/** A client login from invitation to confirmed return, and everything it must not reach. */
class PortalIT extends AccountingTestSupport {

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    private JsonNode send(String url, String token, Object body, int status) throws Exception {
        return read(mvc.perform(authed(post(url), token).content(body(body))).andExpect(status().is(status)).andReturn());
    }

    private String portalLogin(String client) throws Exception {
        String email = "client" + System.nanoTime() + "@test.local";
        send("/api/v1/client-access/" + client + "/logins", accountant.token(), Map.of("email", email, "fullName", "Owner", "temporaryPassword", "TempPassword123"), 201);
        assertThat(getJson("/api/v1/users/assignable", accountant.token()).valueStream().map(u -> u.get("fullName").asString())).isNotEmpty().doesNotContain("Owner");
        return send("/api/v1/auth/change-password", login(email, "TempPassword123"), Map.of("currentPassword", "TempPassword123", "newPassword", USER_PASSWORD), 200).get("accessToken").asString();
    }

    private MockMultipartFile pdf(String text) {
        return new MockMultipartFile("file", "statement.pdf", "application/pdf", ("%PDF-1.4\n" + text + "\n%%EOF").getBytes());
    }

    @Test
    void requestUploadShareConfirm() throws Exception {
        String client = portalLogin(clientId);
        String request = send("/api/v1/client-access/" + clientId + "/requests", accountant.token(), Map.of("title", "April bank statement", "documentType", "BANK_STATEMENT"), 201).get("requests").get(0).get("id").asString();
        JsonNode home = getJson("/api/v1/portal", client);
        assertThat(home.get("requests").get(0).get("title").asString()).isEqualTo("April bank statement");
        assertThat(getJson("/api/v1/notifications", client).get("unread").asLong()).isEqualTo(1);

        home = read(mvc.perform(multipart("/api/v1/portal/documents").file(pdf("one")).param("requestId", request).header("Authorization", "Bearer " + client)).andExpect(status().isCreated()).andReturn());
        assertThat(home.get("requests").get(0).get("status").asString()).isEqualTo("SUBMITTED");
        String doc = home.get("documents").get(0).get("id").asString();
        mvc.perform(authed(get("/api/v1/portal/documents/" + doc + "/download"), client)).andExpect(status().isOk());
        assertThat(getJson("/api/v1/notifications", accountant.token()).get("items").toString()).contains("CLIENT_UPLOAD");
        send("/api/v1/client-access/requests/" + request + "/review", accountant.token(), Map.of("accept", false), 400);
        send("/api/v1/client-access/requests/" + request + "/review", accountant.token(), Map.of("accept", false, "note", "Page 2 is missing"), 200);
        assertThat(getJson("/api/v1/portal", client).get("requests").get(0).get("status").asString()).isEqualTo("OPEN");
        send("/api/v1/client-access/requests/" + request + "/review", accountant.token(), Map.of("accept", true), 200);

        JsonNode f = read(mvc.perform(authed(put("/api/v1/returns"), accountant.token()).content(body(Map.of("clientId", clientId, "type", "GSTR3B", "gstRegistrationId", gstRegistrationId, "periodStart", "2026-06-01", "periodEnd", "2026-06-30",
                "inputs", Map.of())))).andExpect(status().isOk()).andReturn());
        String id = f.get("id").asString(), url = "/api/v1/returns/" + id;
        send("/api/v1/client-access/returns/" + id + "/share", accountant.token(), Map.of(), 409);
        send(url + "/submit", accountant.token(), Map.of(), 200);
        send(url + "/approve", partner.token(), Map.of(), 200);
        mvc.perform(authed(get("/api/v1/portal/returns/" + id + "/pdf"), client)).andExpect(status().isNotFound());
        send("/api/v1/client-access/returns/" + id + "/share", accountant.token(), Map.of(), 200);
        mvc.perform(authed(get("/api/v1/portal/returns/" + id + "/pdf"), client)).andExpect(status().isOk());
        send("/api/v1/portal/returns/" + id + "/decision", client, Map.of("confirm", false), 400);
        assertThat(send("/api/v1/portal/returns/" + id + "/decision", client, Map.of("confirm", true), 200).get("returns").get(0).get("decision").asString()).isEqualTo("CONFIRMED");
        send(url + "/reopen", partner.token(), Map.of("reason", "Late invoice"), 200);
        assertThat(getJson("/api/v1/portal", client).get("returns")).isEmpty();
    }

    @Test
    void aClientLoginReachesNothingElse() throws Exception {
        String mine = portalLogin(clientId), firstClient = clientId, firstAccountant = accountant.token();
        mvc.perform(multipart("/api/v1/portal/documents").file(pdf("mine")).param("documentType", "OTHER").header("Authorization", "Bearer " + mine)).andExpect(status().isCreated());
        String doc = getJson("/api/v1/portal", mine).get("documents").get(0).get("id").asString();
        setUpBooks(); // a second client of the same firm
        String other = portalLogin(clientId);
        assertThat(getJson("/api/v1/portal", other).get("documents")).isEmpty();
        mvc.perform(authed(get("/api/v1/portal/documents/" + doc + "/download"), other)).andExpect(status().isNotFound());

        // every read address of the application, found from the running server, so a new unprotected one fails here
        List<String> open = new java.util.ArrayList<>();
        for (var info : requestMappingHandlerMapping.getHandlerMethods().keySet()) {
            if (!info.getMethodsCondition().getMethods().toString().contains("GET")) continue;
            for (String p : info.getPatternValues()) {
                if (!p.startsWith("/api/v1/") || p.startsWith("/api/v1/portal") || p.startsWith("/api/v1/auth/") || p.startsWith("/api/v1/reference") || p.startsWith("/api/v1/notifications") || p.startsWith("/api/v1/openapi")) continue;
                String u = p.replaceAll("\\{(clientId|id)}", firstClient).replaceAll("\\{[^}]+}", firstClient);
                int code = mvc.perform(authed(p.endsWith("audit-logs") ? get(u) : get(u).param("clientId", firstClient).param("asOf", "2026-09-30").param("from", "2026-04-01").param("to", "2026-09-30").param("period", "2026-06").param("tax", "TDS").param("startYear", "2026")
                        .param("accountId", firstClient).param("partyId", firstClient).param("format", "PDF").param("kind", p.endsWith("ageing") || p.endsWith("settlements") ? "RECEIVABLE" : "EINVOICE").param("date", "2026-06-01").param("financialYear", "2026-27").param("report", "TRIAL_BALANCE").param("type", "SALES"), mine))
                        .andReturn().getResponse().getStatus();
                if (code != 403) open.add(p + " " + code);
            }
        }
        assertThat(open).isEmpty();
        send("/api/v1/accounting/journals/" + firstClient + "/submit", mine, Map.of(), 403);

        String user = db.queryForObject("select id::text from users where client_id=?::uuid", String.class, firstClient);
        mvc.perform(authed(put("/api/v1/users/" + user), admin()).content(body(Map.of("fullName", "X", "active", true, "roles", List.of("PARTNER"), "version", 0)))).andExpect(status().isBadRequest());
        assertThatThrownBy(() -> db.update("insert into user_roles (user_id, role_id) select ?::uuid, id from roles where code='PARTNER'", user)).hasMessageContaining("cannot be mixed");
        assertThat(getJson("/api/v1/users?size=100", admin()).toString()).doesNotContain(user);
        send("/api/v1/client-access/" + firstClient + "/logins/" + user, firstAccountant, Map.of("active", false), 200);
        mvc.perform(authed(get("/api/v1/portal"), mine)).andExpect(status().isUnauthorized());
    }
}
