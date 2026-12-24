package com.taxpilot.incometax;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Lines from AIS, Form 26AS and TDS certificates, typed in or imported from CSV. */
@Service
public class TaxStatementService {

    private static final String HEADER = "category,payer,payer_tan,amount,tax_deducted";
    private static final List<String> CATEGORIES = List.of("SALARY", "INTEREST", "DIVIDEND", "RENT", "PROFESSIONAL", "CONTRACT", "COMMISSION", "SALE_OF_SECURITIES", "SALE_OF_PROPERTY", "BUSINESS_RECEIPTS", "OTHER");

    public record LineRequest(@NotNull UUID clientId, int startYear, @NotBlank @Pattern(regexp = "AIS|26AS|FORM16|FORM16A") String source, @NotBlank String category, @NotBlank @Size(max = 200) String payer,
                              @Pattern(regexp = "^$|^[A-Z]{4}[0-9]{5}[A-Z]$", message = "TAN looks like MUMA12345B") String payerTan, @NotBlank String amount, String taxDeducted) {
    }

    public record Line(UUID id, String source, String category, String payer, String payerTan, String amount, String taxDeducted, String remark, boolean accepted) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final AuditService audit;

    public TaxStatementService(JdbcTemplate jdbc, ClientService clients, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Line> list(UUID clientId, int startYear) {
        return jdbc.query("select * from tax_statement_lines where client_id=? and start_year=? order by source, category, payer", (rs, i) -> new Line(rs.getObject("id", UUID.class), rs.getString("source"),
                rs.getString("category"), rs.getString("payer"), rs.getString("payer_tan"), Money.str(rs.getBigDecimal("amount")), Money.str(rs.getBigDecimal("tax_deducted")), rs.getString("remark"), rs.getBoolean("accepted")), clientId, startYear);
    }

    @Transactional
    public List<Line> add(LineRequest r) {
        clients.find(r.clientId());
        insert(r.clientId(), r.startYear(), r.source(), r.category(), r.payer(), r.payerTan(), r.amount(), r.taxDeducted());
        audit.record("TAX_STATEMENT_LINE_ADDED", "CLIENT", r.clientId(), r.clientId(), Map.of("source", r.source(), "category", r.category()));
        return list(r.clientId(), r.startYear());
    }

    private void insert(UUID client, int year, String source, String category, String payer, String tan, String amount, String tax) {
        if (year < 2017 || year > 2100) throw ApiException.field("startYear", "Choose the financial year");
        if (!CATEGORIES.contains(category)) throw ApiException.field("category", "Use one of " + String.join(", ", CATEGORIES));
        BigDecimal a = Money.parse(amount, "amount"), t = tax == null || tax.isBlank() ? Money.ZERO : Money.parse(tax, "taxDeducted");
        if (a.signum() < 0 || t.signum() < 0 || t.compareTo(a) > 0) throw ApiException.field("taxDeducted", "Tax cannot exceed the amount");
        jdbc.update("insert into tax_statement_lines (organisation_id, client_id, start_year, source, category, payer, payer_tan, amount, tax_deducted) values (?,?,?,?,?,?,?,?,?)", Organisations.current(), client, year, source, category,
                payer.trim(), tan == null || tan.isBlank() ? null : tan, a, t);
    }

    /** Replaces all lines of one source for the year. */
    @Transactional
    public List<Line> importCsv(UUID clientId, int startYear, String source, MultipartFile file) {
        clients.find(clientId);
        if (!List.of("AIS", "26AS", "FORM16", "FORM16A").contains(source)) throw ApiException.field("source", "Choose the statement");
        String[] rows;
        try {
            rows = new String(file.getBytes(), StandardCharsets.UTF_8).replace("\uFEFF", "").strip().split("\\R");
        } catch (IOException e) {
            throw ApiException.badRequest("UNREADABLE", "The file could not be read");
        }
        if (!rows[0].replace(" ", "").equalsIgnoreCase(HEADER)) throw ApiException.badRequest("BAD_FILE", "The first line must be: " + HEADER);
        jdbc.update("delete from tax_statement_lines where client_id=? and start_year=? and source=?", clientId, startYear, source);
        for (int i = 1; i < rows.length; i++) {
            if (rows[i].isBlank()) continue;
            String[] c = rows[i].split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);
            if (c.length != 5) throw ApiException.badRequest("BAD_ROW", "Line " + (i + 1) + " needs 5 columns");
            for (int k = 0; k < 5; k++) c[k] = c[k].strip().replaceAll("^\"|\"$", "");
            try {
                insert(clientId, startYear, source, c[0].toUpperCase().replace(' ', '_'), c[1], c[2].toUpperCase(), c[3], c[4]);
            } catch (ApiException e) {
                throw ApiException.badRequest("BAD_ROW", "Line " + (i + 1) + ": " + e.getMessage());
            }
        }
        audit.record("TAX_STATEMENT_IMPORTED", "CLIENT", clientId, clientId, Map.of("source", source, "year", startYear, "lines", rows.length - 1));
        return list(clientId, startYear);
    }

    @Transactional
    public void review(UUID id, boolean accepted, String remark) {
        if (!accepted && (remark == null || remark.isBlank())) throw ApiException.field("remark", "Say why this line is not accepted");
        if (jdbc.update("update tax_statement_lines set accepted=?, remark=? where id=?", accepted, remark == null || remark.isBlank() ? null : remark.trim(), id) == 0) throw ApiException.notFound("Statement line");
    }

    @Transactional
    public void delete(UUID id) {
        if (jdbc.update("delete from tax_statement_lines where id=?", id) == 0) throw ApiException.notFound("Statement line");
    }

    @RestController
    @RequestMapping("/api/v1/tax-statements")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        public record Review(boolean accepted, @Size(max = 300) String remark) {
        }

        private final TaxStatementService service;

        public Controller(TaxStatementService service) {
            this.service = service;
        }

        @GetMapping
        public List<Line> list(@RequestParam UUID clientId, @RequestParam int startYear) {
            return service.list(clientId, startYear);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public List<Line> add(@Valid @RequestBody LineRequest r) {
            return service.add(r);
        }

        @PostMapping("/import")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public List<Line> importCsv(@RequestParam UUID clientId, @RequestParam int startYear, @RequestParam String source, @RequestParam MultipartFile file) {
            return service.importCsv(clientId, startYear, source, file);
        }

        @PutMapping("/{id}/review")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void review(@PathVariable UUID id, @Valid @RequestBody Review r) {
            service.review(id, r.accepted(), r.remark());
        }

        @DeleteMapping("/{id}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void delete(@PathVariable UUID id) {
            service.delete(id);
        }
    }
}
