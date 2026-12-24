package com.taxpilot.platform;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.Organisations;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.documents.storage.ObjectStorage;
import com.taxpilot.jobs.JobHandler;
import com.taxpilot.jobs.JobService;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;

/**
 * Re-encrypts everything under the current key after the key was changed. Old keys stay readable until this finishes, so the
 * application keeps working meanwhile. Each value is replaced only if nobody changed it in between.
 */
@Component
public class KeyRotation implements JobHandler {

    /** Every encrypted column. EncryptedColumnsIT fails when a new one is missing here. */
    static final List<String[]> COLUMNS = List.of(
            new String[]{"clients", "pan_encrypted", "id"},
            new String[]{"bank_accounts", "account_number_encrypted", "id"},
            new String[]{"employees", "pan_encrypted", "id"},
            new String[]{"tds_deductors", "pan_encrypted", "client_id"},
            new String[]{"users", "mfa_secret_encrypted", "id"},
            new String[]{"users", "mfa_pending_encrypted", "id"},
            new String[]{"bank_statement_uploads", "data_encrypted", "id"},
            new String[]{"platform_secrets", "value_encrypted", "name"});
    private static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final TenantContext tenants;
    private final FieldEncryptor encryptor;
    private final ObjectStorage storage;

    public KeyRotation(JdbcTemplate jdbc, TenantContext tenants, FieldEncryptor encryptor, ObjectStorage storage) {
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.encryptor = encryptor;
        this.storage = storage;
    }

    @Override
    public String type() {
        return "REENCRYPT";
    }

    @Override
    public Map<String, ?> run(Job job) {
        long values = 0, files = 0;
        for (String[] c : COLUMNS) values += column(c[0], c[1], c[2], job);
        String after = "";
        while (true) {
            String from = after;
            List<String> keys = tenants.asSystem(() -> jdbc.queryForList("select storage_key from documents where storage_key > ? order by storage_key limit ?", String.class, from, BATCH));
            if (keys.isEmpty()) break;
            for (String key : keys) {
                byte[] sealed = storage.get(key);
                if (encryptor.isCurrent(sealed)) continue;
                storage.put(key, encryptor.encrypt(encryptor.decrypt(sealed)));
                files++;
            }
            after = keys.getLast();
            job.progress().accept(values + " values and " + files + " files re-encrypted");
        }
        return Map.of("values", values, "files", files, "keyVersion", encryptor.currentVersion());
    }

    private long column(String table, String column, String pk, Job job) {
        record Item(Object id, byte[] sealed) {
        }
        long done = 0;
        while (true) {
            List<Item> items = tenants.asSystem(() -> jdbc.query("select " + pk + ", " + column + " from " + table + " where " + column
                    + " is not null and get_byte(" + column + ", 0) <> ? limit ?", (rs, i) -> new Item(rs.getObject(1), rs.getBytes(2)), encryptor.currentVersion(), BATCH));
            if (items.isEmpty()) return done;
            for (Item item : items) {
                byte[] fresh = encryptor.encrypt(encryptor.decrypt(item.sealed()));
                done += tenants.asSystem(() -> jdbc.update("update " + table + " set " + column + " = ? where " + pk + " = ? and " + column + " = ?", fresh, item.id(), item.sealed()));
            }
            job.progress().accept(table + ": " + done + " values re-encrypted");
        }
    }

    public record Status(int currentKeyVersion, List<Integer> readableKeyVersions, long valuesOnOldKeys, boolean finished) {
    }

    @RestController
    @RequestMapping("/api/v1/platform/keys")
    @PreAuthorize("hasAuthority('PLATFORM_KEYS')")
    static class Controller {
        private final JobService jobs;
        private final FieldEncryptor encryptor;
        private final JdbcTemplate jdbc;
        private final TenantContext tenants;
        private final AuditService audit;

        Controller(JobService jobs, FieldEncryptor encryptor, JdbcTemplate jdbc, TenantContext tenants, AuditService audit) {
            this.jobs = jobs;
            this.encryptor = encryptor;
            this.jdbc = jdbc;
            this.tenants = tenants;
            this.audit = audit;
        }

        @GetMapping
        public Status status() {
            long old = tenants.asSystem(() -> COLUMNS.stream().mapToLong(c -> jdbc.queryForObject("select count(*) from " + c[0] + " where " + c[1]
                    + " is not null and get_byte(" + c[1] + ", 0) <> ?", Long.class, encryptor.currentVersion())).sum());
            // Files carry no key number in the database. Only a finished run with this key proves that all of them were done.
            boolean finished = encryptor.versions().size() == 1 || tenants.asSystem(() -> jdbc.queryForObject("select exists (select 1 from jobs where type='REENCRYPT' and status='DONE' and result->>'keyVersion' = ?)"
                    + " and not exists (select 1 from jobs where type <> 'REENCRYPT' and status in ('QUEUED','RUNNING'))", Boolean.class, String.valueOf(encryptor.currentVersion())));
            return new Status(encryptor.currentVersion(), encryptor.versions(), old, finished);
        }

        @PostMapping("/re-encrypt")
        @ResponseStatus(HttpStatus.ACCEPTED)
        public Map<String, UUID> start() {
            CurrentUser me = CurrentUser.require();
            UUID id = jobs.enqueue(Organisations.current(), null, me.id(), "REENCRYPT", "Re-encrypt stored data with key " + encryptor.currentVersion(), Map.of(), 5);
            audit.record("REENCRYPTION_STARTED", "JOB", id, null, Map.of("keyVersion", encryptor.currentVersion()));
            return Map.of("jobId", id);
        }
    }
}
