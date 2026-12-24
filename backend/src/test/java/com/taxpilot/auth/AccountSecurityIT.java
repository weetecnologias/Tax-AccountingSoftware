package com.taxpilot.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import com.taxpilot.ApiTestSupport;

import tools.jackson.databind.JsonNode;

/** Two-step sign-in and password reset, with a small real SMTP server receiving the messages. */
class AccountSecurityIT extends ApiTestSupport {

    private static final BlockingQueue<String> MAILS = new LinkedBlockingQueue<>();
    private static final ServerSocket SMTP = smtp();

    @DynamicPropertySource
    static void mail(DynamicPropertyRegistry r) {
        r.add("taxpilot.mail.host", () -> "127.0.0.1");
        r.add("taxpilot.mail.port", SMTP::getLocalPort);
        r.add("taxpilot.mail.starttls", () -> "false");
        r.add("taxpilot.mail.from", () -> "taxpilot@test.local");
        r.add("taxpilot.public-url", () -> "https://books.test.local/");
    }

    private ResultActions signIn(TestUser u, String code) throws Exception {
        Map<String, Object> b = new HashMap<>(Map.of("email", u.email(), "password", USER_PASSWORD));
        if (code != null) b.put("code", code);
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(body(b)));
    }

    private static String codeNow(String secret, int offset) {
        return Totp.code(secret, Instant.now().getEpochSecond() / 30 + offset);
    }

    /** Returns [secret, recovery code, ...]. */
    private JsonNode[] enable(TestUser u) throws Exception {
        JsonNode begun = read(mvc.perform(authed(post("/api/v1/auth/mfa/begin"), u.token()).content(body(Map.of("password", USER_PASSWORD)))).andExpect(status().isOk()).andReturn());
        String secret = begun.get("secret").asString();
        assertThat(begun.get("otpauthUri").asString()).startsWith("otpauth://totp/").contains(secret);
        mvc.perform(authed(post("/api/v1/auth/mfa/confirm"), u.token()).content(body(Map.of("code", "000000")))).andExpect(status().isBadRequest());
        JsonNode done = read(mvc.perform(authed(post("/api/v1/auth/mfa/confirm"), u.token()).content(body(Map.of("code", codeNow(secret, -1))))).andExpect(status().isOk()).andReturn());
        assertThat(done.get("recoveryCodes")).hasSize(10);
        return new JsonNode[]{begun, done};
    }

    @Test
    void codesFollowTheStandard() {
        // RFC 6238 appendix B, SHA-1, last 6 digits; the secret is "12345678901234567890" in base 32.
        String secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
        assertThat(Totp.code(secret, 59 / 30)).isEqualTo("287082");
        assertThat(Totp.code(secret, 1111111109L / 30)).isEqualTo("081804");
        assertThat(Totp.code(secret, 20000000000L / 30)).isEqualTo("353130");
    }

    @Test
    void secondStepGuardsSignInAndCodesWorkOnce() throws Exception {
        TestUser u = createUser("ACCOUNTANT");
        mvc.perform(authed(post("/api/v1/auth/mfa/begin"), u.token()).content(body(Map.of("password", "wrong")))).andExpect(status().isBadRequest());
        JsonNode[] set = enable(u);
        String secret = set[0].get("secret").asString();
        signIn(u, null).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("MFA_REQUIRED"));
        signIn(u, "123456").andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        String code = codeNow(secret, 0);
        signIn(u, code).andExpect(status().isOk()).andExpect(jsonPath("$.user.mfaEnabled").value(true));
        signIn(u, code).andExpect(status().isUnauthorized()); // the same code again
        String recovery = set[1].get("recoveryCodes").get(3).asString();
        signIn(u, recovery.toUpperCase()).andExpect(status().isOk());
        signIn(u, recovery).andExpect(status().isUnauthorized());
        // The secret is stored encrypted, never as text.
        byte[] stored = db.queryForObject("select mfa_secret_encrypted from users where email = ?", byte[].class, u.email());
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(secret);
        // An administrator can clear it for someone who lost the phone.
        mvc.perform(authed(post("/api/v1/users/" + u.id() + "/reset-mfa"), u.token())).andExpect(status().isForbidden());
        mvc.perform(authed(post("/api/v1/users/" + u.id() + "/reset-mfa"), admin())).andExpect(status().isNoContent());
        signIn(u, null).andExpect(status().isOk());
    }

    @Test
    void wrongCodesLockTheAccount() throws Exception {
        TestUser u = createUser("ACCOUNTANT");
        String secret = enable(u)[0].get("secret").asString();
        for (int i = 0; i < 5; i++) signIn(u, "11111" + i).andExpect(status().isUnauthorized());
        signIn(u, codeNow(secret, 1)).andExpect(status().isUnauthorized());
        assertThat(db.queryForObject("select locked_until > now() from users where email = ?", Boolean.class, u.email())).isTrue();
    }

    @Test
    void guessingInsideASessionLocksTheAccountToo() throws Exception {
        TestUser u = createUser("ACCOUNTANT");
        for (int i = 0; i < 5; i++) mvc.perform(authed(post("/api/v1/auth/mfa/disable"), u.token()).content(body(Map.of("password", "Wrong-guess-" + i, "code", "111111")))).andExpect(status().isBadRequest());
        mvc.perform(authed(post("/api/v1/auth/mfa/begin"), u.token()).content(body(Map.of("password", USER_PASSWORD)))).andExpect(status().isTooManyRequests());
        mvc.perform(authed(post("/api/v1/auth/change-password"), u.token()).content(body(Map.of("currentPassword", USER_PASSWORD, "newPassword", "Another-Password-9")))).andExpect(status().isTooManyRequests());
        signIn(u, null).andExpect(status().isUnauthorized());
    }

    @Test
    void firmCanRequireTheSecondStepForApprovers() throws Exception {
        TestUser partner = createUser("PARTNER");
        TestUser accountant = createUser("ACCOUNTANT");
        try {
            JsonNode s = getJson("/api/v1/settings/organisation", admin());
            Map<String, Object> req = new HashMap<>(Map.of("displayName", s.get("displayName").asString(), "allowSelfApproval", s.get("allowSelfApproval").asBoolean(),
                    "version", s.get("version").asLong(), "mfaPolicy", "PRIVILEGED"));
            mvc.perform(authed(put("/api/v1/settings/organisation"), admin()).content(body(req))).andExpect(status().isOk());
            String token = read(signIn(partner, null).andExpect(status().isOk()).andExpect(jsonPath("$.user.mfaSetupRequired").value(true)).andReturn()).get("accessToken").asString();
            mvc.perform(authed(get("/api/v1/clients"), token)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MFA_SETUP_REQUIRED"));
            JsonNode[] set = enable(partner.with(token));
            String fresh = set[1].get("session").get("accessToken").asString();
            mvc.perform(authed(get("/api/v1/clients"), fresh)).andExpect(status().isOk());
            mvc.perform(authed(post("/api/v1/auth/mfa/disable"), fresh).content(body(Map.of("password", USER_PASSWORD, "code", codeNow(set[0].get("secret").asString(), 0)))))
                    .andExpect(status().isConflict());
            signIn(accountant, null).andExpect(jsonPath("$.user.mfaSetupRequired").value(false));
        } finally {
            db.update("update organisation_settings set mfa_policy = 'OPTIONAL'");
        }
    }

    @Test
    void forgottenPasswordIsResetThroughAnEmailedLinkOnce() throws Exception {
        TestUser u = createUser("ACCOUNTANT");
        MAILS.clear();
        mvc.perform(post("/api/v1/auth/forgot-password").contentType(MediaType.APPLICATION_JSON).content(body(Map.of("email", "nobody@test.local")))).andExpect(status().isAccepted());
        mvc.perform(post("/api/v1/auth/forgot-password").contentType(MediaType.APPLICATION_JSON).content(body(Map.of("email", u.email())))).andExpect(status().isAccepted());
        // Until it is sent the message is encrypted in the queue; afterwards it is gone.
        assertThat(db.queryForList("select payload::text from jobs where type = 'EMAIL'", String.class)).noneMatch(p -> p.contains("reset-password") || p.contains(u.email()));
        String message = MAILS.poll(20, TimeUnit.SECONDS);
        assertThat(message).isNotNull().contains(u.email()).contains("https://books.test.local/reset-password#");
        String token = message.replace("=\n", "").replaceAll("(?s).*reset-password#([A-Za-z0-9_-]{43}).*", "$1");
        assertThat(token).hasSize(43);
        Map<String, String> reset = Map.of("token", token, "newPassword", "BrandNewPass99");
        mvc.perform(post("/api/v1/auth/reset-password").contentType(MediaType.APPLICATION_JSON).content(body(Map.of("token", token, "newPassword", "short")))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/auth/reset-password").contentType(MediaType.APPLICATION_JSON).content(body(reset))).andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/auth/reset-password").contentType(MediaType.APPLICATION_JSON).content(body(reset))).andExpect(status().isBadRequest());
        mvc.perform(authed(get("/api/v1/auth/me"), u.token())).andExpect(status().isUnauthorized()); // open sessions ended
        login(u.email(), "BrandNewPass99");
        assertThat(MAILS.poll(3, TimeUnit.SECONDS)).isNull(); // nothing was sent to the unknown address
    }

    private static ServerSocket smtp() {
        try {
            ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try (var s = server.accept(); var in = new BufferedReader(new InputStreamReader(s.getInputStream())); var out = s.getOutputStream()) {
                        out.write("220 test\r\n".getBytes());
                        StringBuilder mail = new StringBuilder();
                        String line;
                        boolean data = false;
                        while ((line = in.readLine()) != null) {
                            if (data) {
                                if (line.equals(".")) {
                                    data = false;
                                    MAILS.add(mail.toString());
                                    out.write("250 ok\r\n".getBytes());
                                } else mail.append(line).append('\n');
                                continue;
                            }
                            if (line.startsWith("DATA")) {
                                data = true;
                                out.write("354 go\r\n".getBytes());
                            } else if (line.startsWith("QUIT")) {
                                out.write("221 bye\r\n".getBytes());
                                break;
                            } else out.write("250 ok\r\n".getBytes());
                        }
                    } catch (IOException e) {
                        // next connection
                    }
                }
            });
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
