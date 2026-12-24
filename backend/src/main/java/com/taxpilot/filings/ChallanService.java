package com.taxpilot.filings;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.AccountingDtos.JournalLineRequest;
import com.taxpilot.accounting.AccountingDtos.JournalRequest;
import com.taxpilot.accounting.JournalEntry;
import com.taxpilot.accounting.JournalService;
import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.gst.GstLedgers;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.work.WorkService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Records tax paid on the official portal or bank, prepares the accounting entry, and links TDS deductions. TaxPilot never moves money. */
@Service
public class ChallanService {

    /** Head → ledger of the standard chart. */
    private static final Map<String, Map<String, String>> LEDGERS = Map.of(
            "GST", Map.of("IGST", "2123", "CGST", "2121", "SGST", "2122", "REVERSE_CHARGE", "2125", "INTEREST", "5310", "LATE_FEE", "5530"),
            "TDS", Map.of("TAX", "2130", "INTEREST", "5310", "LATE_FEE", "5530"),
            "TCS", Map.of("TAX", "2130", "INTEREST", "5310", "LATE_FEE", "5530"),
            "INCOME_TAX", Map.of("ADVANCE_TAX", "1160", "SELF_ASSESSMENT", "1160", "INTEREST", "5310", "LATE_FEE", "5530"));

    public record ChallanRequest(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "GST|TDS|TCS|INCOME_TAX") String tax, UUID gstRegistrationId, @NotNull LocalDate periodEnd,
                                 @NotNull Map<String, String> heads, @NotNull LocalDate paidOn, @NotBlank @Size(max = 100) String referenceNo,
                                 @Pattern(regexp = "^$|^[0-9]{7}$", message = "BSR code has 7 digits") String bsrCode, @NotNull UUID bankAccountId, List<UUID> withholdingIds) {
    }

    public record Challan(UUID id, UUID clientId, String tax, UUID gstRegistrationId, LocalDate periodEnd, JsonNode heads, String total, LocalDate paidOn, String referenceNo,
                          String bsrCode, UUID journalId, String journalStatus) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final ClientService clients;
    private final JournalService journals;
    private final AuditService audit;
    private final WorkService work;

    public ChallanService(JdbcTemplate jdbc, JsonMapper json, ClientService clients, JournalService journals, AuditService audit, WorkService work) {
        this.jdbc = jdbc;
        this.json = json;
        this.clients = clients;
        this.journals = journals;
        this.audit = audit;
        this.work = work;
    }

    @Transactional
    public Challan record(ChallanRequest r) {
        clients.find(r.clientId());
        if (r.paidOn().isAfter(LocalDate.now())) throw ApiException.field("paidOn", "The payment date cannot be in the future");
        if (r.tax().equals("GST") && r.gstRegistrationId() == null) throw ApiException.field("gstRegistrationId", "Choose the GSTIN");
        if (jdbc.queryForObject("select count(*) from ledger_accounts where id=? and client_id=? and active and not is_group and account_type in ('ASSET','LIABILITY')", Long.class, r.bankAccountId(), r.clientId()) == 0) {
            throw ApiException.field("bankAccountId", "Choose the bank or cash ledger the payment was made from");
        }
        Map<String, String> ledgers = LEDGERS.get(r.tax()), heads = new LinkedHashMap<>();
        List<JournalLineRequest> lines = new ArrayList<>();
        BigDecimal total = Money.ZERO, taxPart = Money.ZERO;
        for (var h : r.heads().entrySet()) {
            if (h.getValue() == null || h.getValue().isBlank()) continue;
            String ledger = ledgers.get(h.getKey());
            if (ledger == null) throw ApiException.field("heads", "Unknown head " + h.getKey());
            BigDecimal v = Money.parse(h.getValue(), "heads." + h.getKey());
            if (v.signum() < 0) throw ApiException.field("heads." + h.getKey(), "Enter a positive amount");
            if (v.signum() == 0) continue;
            heads.put(h.getKey(), Money.str(v));
            total = total.add(v);
            if (h.getKey().equals("TAX")) taxPart = v;
            lines.add(new JournalLineRequest(GstLedgers.account(jdbc, r.clientId(), ledger), Money.str(v), null, h.getKey().toLowerCase().replace('_', ' ')));
        }
        if (total.signum() == 0) throw ApiException.field("heads", "Enter at least one amount");
        if (jdbc.queryForObject("select count(*) from tax_challans where client_id=? and tax=? and reference_no=?", Long.class, r.clientId(), r.tax(), r.referenceNo().trim()) > 0) {
            throw ApiException.conflict("DUPLICATE_CHALLAN", "This challan is already recorded");
        }
        List<UUID> deductions = r.withholdingIds() == null ? List.of() : r.withholdingIds().stream().distinct().toList();
        if (!deductions.isEmpty()) {
            Map<String, Object> d = jdbc.queryForMap("select count(*) n, coalesce(sum(tax_amount),0) t from withholding_entries where id = any(?) and client_id=? and tax=? and challan_id is null",
                    deductions.toArray(UUID[]::new), r.clientId(), r.tax());
            if ((Long) d.get("n") != deductions.size()) throw ApiException.field("withholdingIds", "Some deductions are already paid or belong to another client");
            BigDecimal extra = taxPart.subtract((BigDecimal) d.get("t")); // challans are paid in whole rupees, rounded up
            if (extra.signum() < 0 || extra.compareTo(BigDecimal.ONE) >= 0) throw ApiException.field("heads.TAX", "The selected deductions total Rs. " + Money.str((BigDecimal) d.get("t")));
        }
        lines.add(new JournalLineRequest(r.bankAccountId(), null, Money.str(total), "Challan " + r.referenceNo().trim()));
        UUID id = UUID.randomUUID();
        UUID journal = journals.create(new JournalRequest(r.clientId(), r.paidOn(), JournalEntry.Type.GENERAL, r.tax().replace('_', ' ') + " paid, challan " + r.referenceNo().trim(),
                r.referenceNo().trim(), lines, null), "challan-" + id).journal().id();
        jdbc.update("""
                insert into tax_challans (id, organisation_id, client_id, tax, gst_registration_id, period_end, heads, total, paid_on, reference_no, bsr_code, bank_account_id, journal_id, created_by)
                values (?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?)""", id, Organisations.current(), r.clientId(), r.tax(), r.gstRegistrationId(), r.periodEnd(), json.writeValueAsString(heads), total,
                r.paidOn(), r.referenceNo().trim(), r.bsrCode() == null || r.bsrCode().isBlank() ? null : r.bsrCode(), r.bankAccountId(), journal, CurrentUser.require().id());
        if (!deductions.isEmpty()) jdbc.update("update withholding_entries set challan_id=? where id = any(?)", id, deductions.toArray(UUID[]::new));
        if (r.tax().equals("TDS")) {
            LocalDate monthEnd = java.time.YearMonth.from(r.periodEnd()).atEndOfMonth();
            long unpaid = jdbc.queryForObject("select count(*) from withholding_entries where client_id=? and tax='TDS' and tax_amount>0 and challan_id is null and event_date between ? and ?",
                    Long.class, r.clientId(), monthEnd.withDayOfMonth(1), monthEnd);
            if (unpaid == 0) work.completeFiling(r.clientId(), "TDS.PAYMENT", null, monthEnd, r.paidOn(), r.referenceNo().trim());
        }
        audit.record("CHALLAN_RECORDED", "TAX_CHALLAN", id, r.clientId(), Map.of("tax", r.tax(), "total", Money.str(total), "reference", r.referenceNo().trim()));
        return list(r.clientId(), r.tax()).stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    @Transactional(readOnly = true)
    public List<Challan> list(UUID clientId, String tax) {
        return jdbc.query("select c.*, j.status js from tax_challans c left join journal_entries j on j.id=c.journal_id where c.client_id=? and (?::text is null or c.tax=?) order by c.paid_on desc", (rs, i) ->
                new Challan(rs.getObject("id", UUID.class), clientId, rs.getString("tax"), rs.getObject("gst_registration_id", UUID.class), rs.getObject("period_end", LocalDate.class),
                        json.readTree(rs.getString("heads")), Money.str(rs.getBigDecimal("total")), rs.getObject("paid_on", LocalDate.class), rs.getString("reference_no"), rs.getString("bsr_code"),
                        rs.getObject("journal_id", UUID.class), rs.getString("js")), clientId, tax, tax);
    }

    @RestController
    @RequestMapping("/api/v1/challans")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        private final ChallanService service;

        public Controller(ChallanService service) {
            this.service = service;
        }

        @GetMapping
        public List<Challan> list(@RequestParam UUID clientId, @RequestParam(required = false) String tax) {
            return service.list(clientId, tax);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Challan create(@Valid @RequestBody ChallanRequest r) {
            return service.record(r);
        }
    }
}
