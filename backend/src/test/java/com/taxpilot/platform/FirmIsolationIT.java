package com.taxpilot.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.taxpilot.ApiTestSupport;
import com.taxpilot.TestcontainersConfiguration;
import com.taxpilot.security.TenantContext;

import tools.jackson.databind.JsonNode;

/** One CA firm must never see, guess or change another firm's data, whichever route it tries. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class FirmIsolationIT extends ApiTestSupport {

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TenantContext tenants;

    record Firm(String id, String adminEmail, String token) {
    }

    private Firm firm(String name, int maxUsers, int maxClients) throws Exception {
        String email = "owner" + UUID.randomUUID().toString().substring(0, 8) + "@firm.test";
        JsonNode f = read(mvc.perform(authed(post("/api/v1/platform/firms"), admin()).content(body(Map.of("name", name,
                "contactEmail", email, "maxUsers", maxUsers, "maxClients", maxClients, "adminName", "Owner of " + name,
                "adminEmail", email, "adminTemporaryPassword", "TempPassword123")))).andExpect(status().isCreated()).andReturn());
        String temp = login(email, "TempPassword123");
        String token = read(mvc.perform(authed(post("/api/v1/auth/change-password"), temp)
                .content(body(Map.of("currentPassword", "TempPassword123", "newPassword", USER_PASSWORD))))
                .andExpect(status().isOk()).andReturn()).get("accessToken").asString();
        return new Firm(f.get("id").asString(), email, token);
    }

    private String client(Firm f, String pan) throws Exception {
        return read(mvc.perform(authed(post("/api/v1/clients"), f.token()).content(body(clientBody(pan, "PRIVATE_LIMITED"))))
                .andExpect(status().isCreated()).andReturn()).get("id").asString();
    }

    @Test
    void firmsCannotReachEachOthersData() throws Exception {
        Firm a = firm("Alpha & Co", 5, 5);
        Firm b = firm("Beta & Co", 5, 5);
        String pan = randomPan('C');
        String ca = client(a, pan);
        String cb = client(b, pan); // the same taxpayer may be served by two firms
        Map<String, Object> gst = Map.of("gstin", com.taxpilot.TestGstin.of("29", pan), "registrationType", "REGULAR",
                "effectiveDate", "2020-04-01", "filingFrequency", "MONTHLY");
        for (Firm f : List.of(a, b)) {
            mvc.perform(authed(post("/api/v1/clients/" + (f == a ? ca : cb) + "/gst-registrations"), f.token())
                    .content(body(gst))).andExpect(status().isCreated());
        }

        JsonNode list = getJson("/api/v1/clients", b.token());
        assertThat(list.get("totalItems").asLong()).isEqualTo(1);
        assertThat(list.get("items").get(0).get("id").asString()).isEqualTo(cb);
        for (String url : List.of("/api/v1/clients/" + ca, "/api/v1/clients/" + ca + "/gst-registrations",
                "/api/v1/clients/" + ca + "/contacts", "/api/v1/accounting/journals?clientId=" + ca,
                "/api/v1/accounting/chart-of-accounts?clientId=" + ca, "/api/v1/invoices?clientId=" + ca)) {
            int st = mvc.perform(authed(get(url), b.token())).andReturn().getResponse().getStatus();
            assertThat(st).as(url).isEqualTo(404);
        }
        mvc.perform(authed(post("/api/v1/accounting/chart-of-accounts/apply-template"), b.token())
                .content(body(Map.of("clientId", ca)))).andExpect(status().isNotFound());

        // The platform operator manages firms but sees none of their clients.
        assertThat(getJson("/api/v1/clients?size=100", admin()).toString()).doesNotContain(ca).doesNotContain(cb);
        mvc.perform(authed(get("/api/v1/clients/" + ca), admin())).andExpect(status().isNotFound());

        // Users, audit, settings.
        assertThat(getJson("/api/v1/users", b.token()).get("totalItems").asLong()).isEqualTo(1);
        assertThat(getJson("/api/v1/audit-logs?size=100", b.token()).toString()).doesNotContain(ca).doesNotContain(a.adminEmail())
                .contains("CLIENT_CREATED").contains("LOGIN");
        assertThat(getJson("/api/v1/settings/organisation", b.token()).get("displayName").asString()).isEqualTo("Beta & Co");
    }

    @Test
    void databaseItselfRefusesCrossFirmAccess() throws Exception {
        Firm a = firm("Gamma & Co", 5, 5);
        Firm b = firm("Delta & Co", 5, 5);
        UUID ca = UUID.fromString(client(a, randomPan('C')));
        UUID orgA = UUID.fromString(a.id());
        UUID orgB = UUID.fromString(b.id());
        // Raw SQL without any firm filter, run in firm B.
        tenants.inFirm(orgB, () -> {
            assertThat(jdbc.queryForObject("select count(*) from clients", Long.class)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from users where organisation_id <> app_org()", Long.class)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from organisations", Long.class)).isEqualTo(1);
            assertThat(jdbc.update("update clients set display_name = 'stolen' where id = ?", ca)).isZero();
            return null;
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tenants.inFirm(orgB, () -> jdbc.update(
                "insert into organisation_settings (organisation_id, display_name) values (?, 'x')", orgA)))
                .hasStackTraceContaining("row-level security");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tenants.inFirm(orgB, () -> jdbc.update(
                "update organisations set max_users = 9999"))).hasStackTraceContaining("permission denied");
        // Pooled connections do not keep a firm: system work still sees everything afterwards.
        assertThat(jdbc.queryForObject("select count(*) from clients where id = ?", Long.class, ca)).isEqualTo(1);
    }

    /** Fails when a later migration adds a firm or client table and forgets app_isolate(). */
    @Test
    void everyFirmTableHasRowLevelSecurity() {
        List<String> open = jdbc.queryForList("""
                select distinct c.relname from pg_class c join pg_attribute a on a.attrelid = c.oid
                where c.relnamespace = 'public'::regnamespace and c.relkind = 'r' and not a.attisdropped
                  and a.attname in ('organisation_id','client_id') and not c.relrowsecurity""", String.class);
        assertThat(open).isEmpty();
    }

    @Test
    void platformPowersStayWithThePlatform() throws Exception {
        Firm f = firm("Epsilon & Co", 2, 1);
        mvc.perform(authed(get("/api/v1/platform/firms"), f.token())).andExpect(status().isForbidden());
        assertThat(getJson("/api/v1/roles", f.token()).toString()).doesNotContain("PLATFORM_ADMIN").contains("ACCOUNTANT");
        assertThat(getJson("/api/v1/permissions", f.token()).toString()).doesNotContain("PLATFORM_FIRMS");
        Map<String, Object> user = new HashMap<>(Map.of("email", "x" + UUID.randomUUID() + "@firm.test", "fullName", "X",
                "temporaryPassword", "TempPassword123", "roles", List.of("PLATFORM_ADMIN")));
        mvc.perform(authed(post("/api/v1/users"), f.token()).content(body(user))).andExpect(status().isBadRequest());
        mvc.perform(authed(post("/api/v1/roles"), f.token()).content(body(Map.of("code", "SNEAKY", "name", "Sneaky",
                "permissions", List.of("PLATFORM_FIRMS"))))).andExpect(status().isBadRequest());
        // Built-in roles are shared, so no firm may change them.
        JsonNode viewer = null;
        for (JsonNode r : getJson("/api/v1/roles", f.token())) if (r.get("code").asString().equals("VIEWER")) viewer = r;
        mvc.perform(authed(put("/api/v1/roles/" + viewer.get("id").asString()), f.token()).content(body(Map.of("name", "V",
                "permissions", List.of("USER_WRITE"), "version", viewer.get("version").asLong()))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SYSTEM_ROLE"));

        // Limits.
        user.put("roles", List.of("ACCOUNTANT"));
        mvc.perform(authed(post("/api/v1/users"), f.token()).content(body(user))).andExpect(status().isCreated());
        user.put("email", "y" + UUID.randomUUID() + "@firm.test");
        mvc.perform(authed(post("/api/v1/users"), f.token()).content(body(user))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("USER_LIMIT"));
        client(f, randomPan('C'));
        mvc.perform(authed(post("/api/v1/clients"), f.token()).content(body(clientBody(randomPan('C'), "PRIVATE_LIMITED"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CLIENT_LIMIT"));
    }

    @Test
    void suspendingAFirmEndsAccessImmediately() throws Exception {
        Firm f = firm("Zeta & Co", 5, 5);
        mvc.perform(authed(post("/api/v1/platform/firms/" + f.id() + "/suspend"), admin())
                .content(body(Map.of("reason", "Unpaid")))).andExpect(status().isOk());
        mvc.perform(authed(get("/api/v1/clients"), f.token())).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                .content(body(Map.of("email", f.adminEmail(), "password", USER_PASSWORD)))).andExpect(status().isUnauthorized());
        mvc.perform(authed(post("/api/v1/platform/firms/" + f.id() + "/reactivate"), admin())).andExpect(status().isOk());
        assertThat(login(f.adminEmail(), USER_PASSWORD)).isNotBlank();
        UUID own = UUID.fromString("00000000-0000-0000-0000-000000000001");
        mvc.perform(authed(post("/api/v1/platform/firms/" + own + "/suspend"), admin())
                .content(body(Map.of("reason", "x")))).andExpect(status().isBadRequest());
    }
}
