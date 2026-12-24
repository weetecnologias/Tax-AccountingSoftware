package com.taxpilot.banking;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.documents.FileTypeDetector;
import com.taxpilot.documents.TextReader;
import com.taxpilot.jobs.JobService;
import com.taxpilot.security.CurrentUser;

import tools.jackson.databind.json.JsonMapper;

/** Everything between choosing a statement file and having its rows: preview, column layout, and background import of long files. */
@Service
public class StatementUploads {

    /** {@code jobId} is set, and {@code statement} is not, when the file is long and continues in the background. */
    public record UploadResult(ReconciliationService.ImportDto statement, int autoMatched, UUID jobId) {
    }

    /** {@code recognised}: the file can be imported as it is. */
    public record Preview(List<List<String>> rows, int totalRows, BankStatementParser.Layout layout, boolean recognised, boolean saved, List<String> dateFormats) {
    }

    private final ReconciliationService imports;
    private final JobService jobs;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final FieldEncryptor encryptor;
    private final AuditService audit;
    private final TextReader texts;
    private final int backgroundRows;

    public StatementUploads(ReconciliationService imports, @org.springframework.context.annotation.Lazy JobService jobs, JdbcTemplate jdbc, JsonMapper json, FieldEncryptor encryptor, AuditService audit, TextReader texts,
                            @Value("${taxpilot.bank.background-rows:2000}") int backgroundRows) {
        this.imports = imports;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.json = json;
        this.encryptor = encryptor;
        this.audit = audit;
        this.texts = texts;
        this.backgroundRows = backgroundRows;
    }

    @Transactional(readOnly = true)
    public Preview preview(UUID clientId, UUID ledgerId, MultipartFile file) {
        imports.bankLedger(clientId, ledgerId);
        List<List<String>> table = BankStatementParser.table(name(file), bytes(file), texts);
        BankStatementParser.Layout saved = savedLayout(ledgerId);
        boolean fits = saved != null && saved.firstRow(table) >= 0;
        BankStatementParser.Layout guess = fits ? saved : BankStatementParser.guess(table);
        boolean recognised = fits || BankStatementParser.recognises(table);
        return new Preview(table.stream().limit(40).toList(), table.size(), guess, recognised, fits, BankStatementParser.DATE_CHOICES);
    }

    @Transactional
    public UploadResult upload(UUID clientId, UUID ledgerId, MultipartFile file, BankStatementParser.Layout layout, boolean remember) {
        String name = name(file);
        byte[] data = bytes(file);
        imports.bankLedger(clientId, ledgerId);
        List<List<String>> table = BankStatementParser.table(name, data, texts);
        BankStatementParser.Layout use = layout;
        if (use == null) {
            BankStatementParser.Layout saved = savedLayout(ledgerId);
            if (saved != null && saved.firstRow(table) >= 0) use = saved;
        } else if (remember) {
            BankStatementParser.Layout keep = use.withHeaderFrom(table);
            jdbc.update("insert into bank_statement_layouts (ledger_account_id, organisation_id, client_id, layout, updated_by) values (?,?,?,?::jsonb,?) on conflict (ledger_account_id) do update set layout=excluded.layout, updated_by=excluded.updated_by, updated_at=now()",
                    ledgerId, Organisations.current(), clientId, json.writeValueAsString(keep), CurrentUser.require().id());
            audit.record("BANK_LAYOUT_SAVED", "LEDGER_ACCOUNT", ledgerId, clientId, Map.of("columns", keep.columns().size()));
        }
        if (table.size() <= backgroundRows) {
            ReconciliationService.ImportResult r = imports.importTable(clientId, ledgerId, name, data, table, use);
            return new UploadResult(r.statement(), r.autoMatched(), null);
        }
        imports.checkNew(ledgerId, data);
        UUID id = UUID.randomUUID();
        jdbc.update("insert into bank_statement_uploads (id, organisation_id, client_id, ledger_account_id, filename, data_encrypted, layout) values (?,?,?,?,?,?,?::jsonb)", id, Organisations.current(), clientId, ledgerId, name,
                encryptor.encrypt(data), use == null ? null : json.writeValueAsString(use));
        UUID job = jobs.enqueue(Organisations.current(), clientId, CurrentUser.require().id(), StatementImportJob.TYPE, "Import bank statement " + name, Map.of("uploadId", id), 3);
        return new UploadResult(null, 0, job);
    }

    /** The import and the removal of the stored file succeed or fail together. */
    @Transactional
    public Map<String, ?> importStored(UUID uploadId) {
        record Stored(UUID client, UUID ledger, String name, byte[] data, String layout) {
        }
        Stored s = jdbc.query("select * from bank_statement_uploads where id = ? for update", (rs, i) -> new Stored(rs.getObject("client_id", UUID.class), rs.getObject("ledger_account_id", UUID.class),
                rs.getString("filename"), encryptor.decrypt(rs.getBytes("data_encrypted")), rs.getString("layout")), uploadId).stream().findFirst()
                .orElseThrow(() -> ApiException.conflict("ALREADY_IMPORTED", "This upload was already dealt with"));
        BankStatementParser.Layout layout = s.layout() == null ? null : json.readValue(s.layout(), BankStatementParser.Layout.class);
        ReconciliationService.ImportResult r = imports.importTable(s.client(), s.ledger(), s.name(), s.data(), BankStatementParser.table(s.name(), s.data(), texts), layout);
        jdbc.update("delete from bank_statement_uploads where id = ?", uploadId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("statementId", r.statement().id());
        out.put("transactions", r.statement().lineCount());
        out.put("autoMatched", r.autoMatched());
        out.put("warnings", r.statement().warnings().stream().limit(20).toList());
        return out;
    }

    private BankStatementParser.Layout savedLayout(UUID ledgerId) {
        return jdbc.queryForList("select layout from bank_statement_layouts where ledger_account_id = ?", String.class, ledgerId).stream().findFirst().map(s -> json.readValue(s, BankStatementParser.Layout.class)).orElse(null);
    }

    private static String name(MultipartFile file) {
        if (file == null || file.isEmpty()) throw ApiException.field("file", "Choose a statement file");
        if (file.getSize() > 10L * 1024 * 1024) throw ApiException.field("file", "Statements are limited to 10 MB");
        return FileTypeDetector.sanitiseFilename(file.getOriginalFilename());
    }

    private static byte[] bytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
