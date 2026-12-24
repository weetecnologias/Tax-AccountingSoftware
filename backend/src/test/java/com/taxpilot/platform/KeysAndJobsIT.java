package com.taxpilot.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import com.taxpilot.ApiTestSupport;
import com.taxpilot.common.Organisations;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.config.TaxpilotProperties;
import com.taxpilot.documents.storage.ObjectStorage;
import com.taxpilot.jobs.JobHandler;
import com.taxpilot.jobs.JobService;
import com.taxpilot.security.TenantContext;

import tools.jackson.databind.JsonNode;

@Import(KeysAndJobsIT.Flaky.class)
class KeysAndJobsIT extends ApiTestSupport {

    static final AtomicInteger RUNS = new AtomicInteger();

    @TestConfiguration
    static class Flaky {
        @Bean
        JobHandler flaky() {
            return new JobHandler() {
                public String type() {
                    return "TEST_FLAKY";
                }

                public Map<String, ?> run(Job job) {
                    if (RUNS.incrementAndGet() <= job.payload().get("failures").asInt()) throw new IllegalStateException("not yet");
                    return Map.of("runs", RUNS.get());
                }
            };
        }
    }

    @Autowired
    JobService jobs;
    @Autowired
    TenantContext tenants;
    @Autowired
    ObjectStorage storage;
    @Autowired
    FieldEncryptor now;

    private static void eventually(BooleanSupplier ok) throws InterruptedException {
        long end = System.currentTimeMillis() + 20_000;
        while (!ok.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("still waiting").isLessThan(end);
            Thread.sleep(100);
        }
    }

    private String state(UUID id) {
        return db.queryForObject("select status from jobs where id = ?", String.class, id);
    }

    @Test
    void failedWorkIsRetriedThenLeftForAPerson() throws Exception {
        RUNS.set(0);
        UUID id = jobs.enqueue(Organisations.DEFAULT_ID, null, null, "TEST_FLAKY", "Flaky", Map.of("failures", 2), 2);
        eventually(() -> db.queryForObject("select attempts from jobs where id = ?", Integer.class, id) == 1 && state(id).equals("QUEUED"));
        assertThat(db.queryForObject("select run_at > now() + interval '10 seconds' from jobs where id = ?", Boolean.class, id)).isTrue();
        db.update("update jobs set run_at = now() where id = ?", id);
        eventually(() -> state(id).equals("FAILED"));
        TestUser accountant = createUser("ACCOUNTANT");
        mvc.perform(authed(get("/api/v1/jobs"), accountant.token())).andExpect(status().isForbidden());
        mvc.perform(authed(get("/api/v1/jobs/" + id), accountant.token())).andExpect(status().isNotFound());
        assertThat(getJson("/api/v1/jobs?status=FAILED", admin()).toString()).contains("not yet");
        mvc.perform(authed(post("/api/v1/jobs/" + id + "/retry"), admin())).andExpect(status().isOk());
        eventually(() -> state(id).equals("DONE"));
        // A server that died mid-job: the lock runs out and the job is picked up again.
        db.update("update jobs set status = 'RUNNING', locked_until = now() - interval '1 minute' where id = ?", id);
        eventually(() -> state(id).equals("DONE") && RUNS.get() == 4);
    }

    @Test
    void everyEncryptedColumnIsCoveredByKeyRotation() {
        List<String> inDatabase = db.queryForList("select table_name || '.' || column_name from information_schema.columns where table_schema = 'public' and column_name like '%\\_encrypted'", String.class);
        assertThat(KeyRotation.COLUMNS.stream().map(c -> c[0] + "." + c[1])).containsExactlyInAnyOrderElementsOf(inDatabase);
    }

    @Test
    void rotationMovesEverythingToTheNewKeyWhileOldDataStaysReadable() throws Exception {
        String pan = randomPan('C');
        String id = read(mvc.perform(authed(post("/api/v1/clients"), admin()).content(body(clientBody(pan, "PRIVATE_LIMITED")))).andExpect(status().isCreated()).andReturn()).get("id").asString();
        TaxpilotProperties.Crypto test = new TaxpilotProperties.Crypto(Base64.getEncoder().encodeToString("a-second-key-of-32-bytes-in-size".getBytes()),
                "dGVzdC1vbmx5LWhtYWMta2V5LTMyLWJ5dGVzLWxvbmc=", 2, "1:dGVzdC1vbmx5LWVuY3J5cHRpb24ta2V5LTMyYnl0ZXM=");
        FieldEncryptor next = new FieldEncryptor(new TaxpilotProperties(null, test, null, null, null, null, null, null, null));
        String panNow = "select pan_encrypted from clients where id = ?::uuid";
        assertThat(next.decryptString(db.queryForObject(panNow, byte[].class, id))).isEqualTo(pan); // readable before rotation
        // Run on this client's row only by hand: other tests in this database keep using key 1.
        var job = new JobHandler.Job(UUID.randomUUID(), Organisations.DEFAULT_ID, null, null, null, 1, t -> { });
        Map<String, ?> done = new KeyRotation(db, tenants, next, storage).run(job);
        assertThat((Long) done.get("values")).isPositive();
        byte[] sealed = db.queryForObject(panNow, byte[].class, id);
        assertThat(sealed[0]).isEqualTo((byte) 2);
        assertThat(next.decryptString(sealed)).isEqualTo(pan);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> now.decryptString(sealed)).isInstanceOf(IllegalStateException.class);
        // Back to key 1, so that this application can read its data again.
        FieldEncryptor back = new FieldEncryptor(new TaxpilotProperties(null, new TaxpilotProperties.Crypto("dGVzdC1vbmx5LWVuY3J5cHRpb24ta2V5LTMyYnl0ZXM=", test.hmacKey(), 1,
                "2:" + test.encryptionKey()), null, null, null, null, null, null, null));
        new KeyRotation(db, tenants, back, storage).run(job);
        JsonNode shown = read(mvc.perform(authed(post("/api/v1/clients/" + id + "/reveal-pan"), admin())).andExpect(status().isOk()).andReturn());
        assertThat(shown.get("value").asString()).isEqualTo(pan);
        assertThat(getJson("/api/v1/platform/keys", admin()).get("valuesOnOldKeys").asLong()).isZero();
        assertThat(db.queryForObject("select count(*) from audit_logs where action = 'PAN_VIEWED' and entity_id = ?::uuid", Long.class, id)).isEqualTo(1);
    }

    @Test
    void sharedRateLimitCountsInTheDatabase() throws Exception {
        long before = db.queryForObject("select coalesce(sum(hits), 0) from rate_limits", Long.class);
        login(createUser("VIEWER").email(), USER_PASSWORD);
        assertThat(db.queryForObject("select coalesce(sum(hits), 0) from rate_limits", Long.class)).isGreaterThanOrEqualTo(before + 1);
    }
}
