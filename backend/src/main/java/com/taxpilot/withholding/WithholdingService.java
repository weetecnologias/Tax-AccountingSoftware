package com.taxpilot.withholding;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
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
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.gst.GstLedgers;
import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** TDS deducted and TCS collected: calculation from the rules, accounting entry, and the quarterly statement working. */
@Service
public class WithholdingService implements FilingCalculator {

    public record EntryRequest(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "TDS|TCS") String tax, @NotNull UUID partyId, @NotBlank String ruleCode, @NotNull LocalDate eventDate,
                               @NotBlank String amount) {
    }

    public record Preview(String section, String rate, String taxedAmount, String taxAmount, String net, String reason, boolean panAvailable, boolean individual, String paidThisYear,
                          boolean provisional, String ruleName, int ruleVersion) {
    }

    public record Entry(UUID id, UUID partyId, String party, String pan, String ruleCode, String section, LocalDate eventDate, String amount, String taxedAmount, String rate, String taxAmount,
                        String note, UUID challanId, String challanNo, UUID journalId, String journalStatus) {
    }

    private final JdbcTemplate jdbc;
    private final RuleService rules;
    private final ClientService clients;
    private final JournalService journals;
    private final AuditService audit;

    public WithholdingService(JdbcTemplate jdbc, RuleService rules, ClientService clients, JournalService journals, AuditService audit) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.clients = clients;
        this.journals = journals;
        this.audit = audit;
    }

    private record Calc(RuleVersion rule, RuleMath.Withholding w, BigDecimal amount, BigDecimal ytd, boolean pan, boolean individual, String party) {
    }

    private Calc calculate(EntryRequest r) {
        clients.find(r.clientId());
        if (!r.ruleCode().startsWith(r.tax() + ".") || r.ruleCode().equals("TDS.LATE")) throw ApiException.field("ruleCode", "Choose the nature of payment");
        BigDecimal amount = Money.parse(r.amount(), "amount");
        if (amount.signum() <= 0) throw ApiException.field("amount", "Enter an amount above zero");
        Map<String, Object> p = jdbc.queryForList("select name, coalesce(pan, substring(gstin from 3 for 10)) pan from parties where id=? and client_id=?", r.partyId(), r.clientId())
                .stream().findFirst().orElseThrow(() -> ApiException.field("partyId", "Customer or vendor not found"));
        String pan = (String) p.get("pan");
        boolean individual = pan != null && (pan.charAt(3) == 'P' || pan.charAt(3) == 'H');
        LocalDate from = fyStart(r.eventDate());
        Map<String, Object> y = jdbc.queryForMap("select coalesce(sum(amount),0) a, coalesce(sum(amount),0)-coalesce(sum(taxed_amount),0) u from withholding_entries where client_id=? and party_id=? and rule_code=? and event_date between ? and ?",
                r.clientId(), r.partyId(), r.ruleCode(), from, from.plusYears(1).minusDays(1));
        RuleVersion rule = rules.resolve(r.ruleCode(), r.eventDate());
        BigDecimal ytd = (BigDecimal) y.get("a");
        return new Calc(rule, RuleMath.withhold(rule, amount, ytd, ((BigDecimal) y.get("u")).max(BigDecimal.ZERO), individual, pan != null), amount, ytd, pan != null, individual, (String) p.get("name"));
    }

    @Transactional(readOnly = true)
    public Preview preview(EntryRequest r) {
        Calc c = calculate(r);
        BigDecimal net = r.tax().equals("TDS") ? c.amount.subtract(c.w.tax()) : c.amount.add(c.w.tax());
        return new Preview(c.rule.text("section"), c.w.rate().stripTrailingZeros().toPlainString(), Money.str(c.w.base()), Money.str(c.w.tax()), Money.str(net), c.w.reason(), c.pan, c.individual,
                Money.str(c.ytd), c.rule.provisional(), c.rule.name(), c.rule.versionNo());
    }

    /** Saves the entry even below the limit, because later payments count it towards the yearly total. */
    @Transactional
    public Entry create(EntryRequest r) {
        Calc c = calculate(r);
        rules.requireApproved(c.rule);
        if (r.eventDate().isAfter(LocalDate.now())) throw ApiException.field("eventDate", "The date cannot be in the future");
        UUID id = UUID.randomUUID(), journal = null;
        if (c.w.tax().signum() > 0) {
            String tax = Money.str(c.w.tax()), text = r.tax() + " " + c.rule.text("section") + ", " + c.party;
            UUID payable = GstLedgers.account(jdbc, r.clientId(), "2130");
            List<JournalLineRequest> lines = r.tax().equals("TDS")
                    ? List.of(new JournalLineRequest(GstLedgers.account(jdbc, r.clientId(), "2110"), tax, null, text, r.partyId()), new JournalLineRequest(payable, null, tax, text))
                    : List.of(new JournalLineRequest(GstLedgers.account(jdbc, r.clientId(), "1130"), tax, null, text, r.partyId()), new JournalLineRequest(payable, null, tax, text));
            journal = journals.create(new JournalRequest(r.clientId(), r.eventDate(), JournalEntry.Type.GENERAL, text + " on Rs. " + Money.str(c.w.base()), null, lines, null), "wh-" + id).journal().id();
        }
        jdbc.update("""
                insert into withholding_entries (id, organisation_id, client_id, tax, party_id, rule_code, rule_version_id, section, individual, pan_available, event_date, amount, taxed_amount, rate, tax_amount,
                  note, journal_id, created_by) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", id, Organisations.current(), r.clientId(), r.tax(), r.partyId(), r.ruleCode(), c.rule.id(),
                c.rule.text("section"), c.individual, c.pan, r.eventDate(), c.amount, c.w.base(), c.w.rate(), c.w.tax(), c.w.reason(), journal, CurrentUser.require().id());
        rules.recordUse(r.clientId(), "WITHHOLDING", id, r.tax() + " " + c.party, r.eventDate(), true, c.rule);
        audit.record("WITHHOLDING_RECORDED", "WITHHOLDING", id, r.clientId(), Map.of("tax", r.tax(), "section", c.rule.text("section"), "amount", Money.str(c.amount), "deducted", Money.str(c.w.tax())));
        return list(r.clientId(), r.tax(), r.eventDate(), r.eventDate()).stream().filter(e -> e.id().equals(id)).findFirst().orElseThrow();
    }

    @Transactional
    public void delete(UUID id) {
        Map<String, Object> e = jdbc.queryForList("select w.*, j.status js from withholding_entries w left join journal_entries j on j.id=w.journal_id where w.id=? for update of w", id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Entry"));
        if (e.get("challan_id") != null) throw ApiException.conflict("PAID", "This tax is already deposited and cannot be removed");
        if ("POSTED".equals(e.get("js"))) throw ApiException.conflict("POSTED", "Its journal is posted. Reverse the journal instead.");
        if (e.get("journal_id") != null && !"CANCELLED".equals(e.get("js"))) journals.cancel((UUID) e.get("journal_id"));
        jdbc.update("delete from rule_usages where entity_type='WITHHOLDING' and entity_id=?", id);
        jdbc.update("delete from withholding_entries where id=?", id);
        audit.record("WITHHOLDING_DELETED", "WITHHOLDING", id, (UUID) e.get("client_id"), Map.of("amount", e.get("amount").toString()));
    }

    @Transactional(readOnly = true)
    public List<Entry> list(UUID clientId, String tax, LocalDate from, LocalDate to) {
        return jdbc.query("""
                select w.*, p.name, coalesce(p.pan, substring(p.gstin from 3 for 10)) pan, c.reference_no, j.status js from withholding_entries w join parties p on p.id=w.party_id
                left join tax_challans c on c.id=w.challan_id left join journal_entries j on j.id=w.journal_id
                where w.client_id=? and w.tax=? and w.event_date between ? and ? order by w.event_date, p.name""", (rs, i) -> entry(rs), clientId, tax, from, to);
    }

    private static Entry entry(ResultSet rs) throws SQLException {
        return new Entry(rs.getObject("id", UUID.class), rs.getObject("party_id", UUID.class), rs.getString("name"), rs.getString("pan"), rs.getString("rule_code"), rs.getString("section"),
                rs.getObject("event_date", LocalDate.class), Money.str(rs.getBigDecimal("amount")), Money.str(rs.getBigDecimal("taxed_amount")), rs.getBigDecimal("rate").stripTrailingZeros().toPlainString(),
                Money.str(rs.getBigDecimal("tax_amount")), rs.getString("note"), rs.getObject("challan_id", UUID.class), rs.getString("reference_no"), rs.getObject("journal_id", UUID.class), rs.getString("js"));
    }

    static LocalDate fyStart(LocalDate d) {
        return LocalDate.of(d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1, 4, 1);
    }

    // ------------------------------------------------------------ quarterly statement

    @Override
    public boolean supports(String type) {
        return type.equals("TDS_STATEMENT") || type.equals("TCS_STATEMENT");
    }

    @Override
    public boolean needsRegistration() {
        return false;
    }

    @Override
    public String calendarPrefix(String type) {
        return type.replace('_', '.');
    }

    @Override
    public Result compute(Scope s) {
        Result r = new Result();
        String tax = s.type().substring(0, 3);
        String tan = jdbc.queryForObject("select tan from clients where id=?", String.class, s.clientId());
        if (tan == null) r.blockers().add("Add the client's TAN to the client record");
        RuleVersion late = rules.resolve("TDS.LATE", s.to()), due = rules.resolve("DUE.TDS.PAYMENT", s.to()), stmt = rules.resolve("DUE." + tax + ".STATEMENT", s.to());
        r.rules().addAll(List.of(late, due, stmt));
        record Item(Entry e, LocalDate paidOn, UUID version) {
        }
        List<Item> items = jdbc.query("""
                select w.*, p.name, coalesce(p.pan, substring(p.gstin from 3 for 10)) pan, c.reference_no, c.paid_on, j.status js from withholding_entries w join parties p on p.id=w.party_id
                left join tax_challans c on c.id=w.challan_id left join journal_entries j on j.id=w.journal_id
                where w.client_id=? and w.tax=? and w.event_date between ? and ? and w.tax_amount > 0 order by w.section, p.name, w.event_date""",
                (rs, i) -> new Item(entry(rs), rs.getObject("paid_on", LocalDate.class), rs.getObject("rule_version_id", UUID.class)), s.clientId(), tax, s.from(), s.to());
        BigDecimal amount = Money.ZERO, deducted = Money.ZERO, interest = Money.ZERO;
        List<List<String>> rows = new ArrayList<>();
        Map<String, BigDecimal[]> party = new LinkedHashMap<>();
        for (Item it : items) {
            Entry e = it.e;
            BigDecimal t = new BigDecimal(e.taxAmount());
            amount = amount.add(new BigDecimal(e.amount()));
            deducted = deducted.add(t);
            LocalDate dueOn = RuleMath.dueDate(due, YearMonth.from(e.eventDate()).atEndOfMonth());
            BigDecimal i = Money.ZERO;
            if (it.paidOn != null && it.paidOn.isAfter(dueOn)) { // each month or part of a month from the date of deduction
                long months = ChronoUnit.MONTHS.between(YearMonth.from(e.eventDate()), YearMonth.from(it.paidOn)) + 1;
                i = t.multiply(late.num("latePaymentMonthly")).multiply(BigDecimal.valueOf(months)).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            }
            interest = interest.add(i);
            rows.add(List.of(e.party(), e.pan() == null ? "Not available" : e.pan(), e.section(), e.eventDate().toString(), e.amount(), e.rate(), e.taxAmount(), e.challanNo() == null ? "Not paid" : e.challanNo(), Money.str(i)));
            BigDecimal[] sum = party.computeIfAbsent(e.party() + "|" + (e.pan() == null ? "" : e.pan()), k -> new BigDecimal[]{Money.ZERO, Money.ZERO});
            sum[0] = sum[0].add(new BigDecimal(e.amount()));
            sum[1] = sum[1].add(t);
        }
        long unpaid = items.stream().filter(i -> i.paidOn == null).count(), noPan = items.stream().filter(i -> i.e.pan() == null).count();
        if (unpaid > 0) r.blockers().add(unpaid + " deduction(s) are not linked to a paid challan");
        if (noPan > 0) r.warnings().add(noPan + " deduction(s) have no PAN: the higher rate was used");
        String oldNew = s.to().isBefore(LocalDate.of(2026, 4, 1)) ? (tax.equals("TDS") ? "26Q" : "27EQ") : rules.resolve(tax.equals("TDS") ? "TDS.CONTRACTOR" : "TCS.SCRAP", s.to()).text("form");
        r.section("Deductions", "Party|PAN|Section|Date|#Amount|#Rate %|#Tax|Challan|#Interest for late payment", rows, "Statement form " + oldNew);
        r.section("Challans", "Challan|BSR code|Paid on|#Total", jdbc.query("""
                select distinct c.reference_no, c.bsr_code, c.paid_on, c.total from tax_challans c join withholding_entries w on w.challan_id=c.id where w.client_id=? and w.tax=? and w.event_date between ? and ? order by 3""",
                (rs, i) -> List.of(rs.getString(1), rs.getString(2) == null ? "" : rs.getString(2), rs.getString(3), Money.str(rs.getBigDecimal(4))), s.clientId(), tax, s.from(), s.to()), null);
        r.section("Totals per party (compare with the certificates downloaded from TRACES)", "Party|PAN|#Amount|#Tax", party.entrySet().stream()
                .map(e -> List.of(e.getKey().split("\\|", -1)[0], e.getKey().split("\\|", -1)[1], Money.str(e.getValue()[0]), Money.str(e.getValue()[1]))).toList(), null);
        LocalDate dueOn = RuleMath.dueDate(stmt, s.to());
        BigDecimal fee = Money.ZERO;
        if (!s.text("filingDate").isEmpty()) {
            long days = Math.max(0, ChronoUnit.DAYS.between(dueOn, LocalDate.parse(s.text("filingDate"))));
            fee = late.num("lateStatementPerDay").multiply(BigDecimal.valueOf(days)).min(deducted).setScale(2);
        }
        r.figure("Amount paid or credited", amount).figure(tax + " total", deducted).figure("Interest for late payment", interest).figure("Late statement fee", fee);
        r.warnings().add("Due on " + dueOn + ". The official file (.fvu) must be created with the department's utility from these figures.");
        if (tax.equals("TDS")) r.warnings().add("Salaries and payments to non-residents need separate statements that are not prepared here");
        return r.with(Map.of("tax", Money.str(deducted), "form", oldNew));
    }

    @RestController
    @RequestMapping("/api/v1/withholding")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        private final WithholdingService service;

        public Controller(WithholdingService service) {
            this.service = service;
        }

        @GetMapping
        public List<Entry> list(@RequestParam UUID clientId, @RequestParam String tax, @RequestParam LocalDate from, @RequestParam LocalDate to) {
            return service.list(clientId, tax, from, to);
        }

        @PostMapping("/preview")
        public Preview preview(@Valid @RequestBody EntryRequest r) {
            return service.preview(r);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Entry create(@Valid @RequestBody EntryRequest r) {
            return service.create(r);
        }

        @DeleteMapping("/{id}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void delete(@PathVariable UUID id) {
            service.delete(id);
        }
    }
}
