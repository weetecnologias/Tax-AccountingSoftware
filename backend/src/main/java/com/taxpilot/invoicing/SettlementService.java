package com.taxpilot.invoicing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.invoicing.ReceivablesService.Kind;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** Links receipts and payments to the invoices they settle. The books do not change; ageing and open bills follow the links. */
@Service
public class SettlementService {

    public record BillAmount(UUID invoiceId, String amount) {
    }

    /** A receipt, payment or note on the party's account. */
    public record Entry(UUID lineId, UUID journalId, String entryNumber, LocalDate date, String narration, String amount, String allocated, String free, List<BillAmount> allocations) {
    }

    public record Bill(UUID invoiceId, String number, LocalDate date, LocalDate dueDate, String total, String settled, String open, boolean overdue) {
    }

    public record Position(UUID partyId, String partyName, Kind kind, List<Entry> entries, List<Bill> bills, String openBills, String unallocated) {
    }

    public record AllocateRequest(@NotNull UUID clientId, @NotNull UUID partyId, @NotNull Kind kind, @NotNull UUID lineId, @NotNull List<@Valid BillAmount> allocations) {
    }

    public record AutoRequest(@NotNull UUID clientId, @NotNull UUID partyId, @NotNull Kind kind) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final AuditService audit;

    public SettlementService(JdbcTemplate jdbc, ClientService clients, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.audit = audit;
    }

    private static final String LIVE = """
            e.status = 'POSTED' and e.entry_date <= ? and not exists (select 1 from journal_entries r where r.id = e.reversed_by_id and r.status = 'POSTED' and r.entry_date <= ?)
              and not exists (select 1 from journal_entries o where o.id = e.reversal_of_id)""";

    /** How much of each invoice is settled by links, or by its own credit or debit note, up to a date. */
    @Transactional(readOnly = true)
    public Map<UUID, BigDecimal> settled(UUID clientId, UUID partyId, Kind kind, LocalDate asOf) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        jdbc.query("select a.invoice_id, a.amount from settlement_allocations a join journal_entry_lines l on l.id = a.line_id join journal_entries e on e.id = l.journal_entry_id where a.client_id = ? and a.party_id = ? and " + LIVE,
                rs -> { out.merge(rs.getObject(1, UUID.class), Money.of(rs.getBigDecimal(2)), BigDecimal::add); }, clientId, partyId, asOf, asOf);
        jdbc.query("""
                select n.original_invoice_id, n.grand_total from invoices n where n.client_id = ? and n.party_id = ? and n.invoice_type = ? and n.status = 'POSTED' and n.invoice_date <= ?
                  and not exists (select 1 from settlement_allocations a join journal_entry_lines l on l.id = a.line_id where l.journal_entry_id = n.journal_entry_id)""",
                rs -> { out.merge(rs.getObject(1, UUID.class), Money.of(rs.getBigDecimal(2)), BigDecimal::add); }, clientId, partyId, kind == Kind.RECEIVABLE ? "CREDIT_NOTE" : "DEBIT_NOTE", asOf);
        return out;
    }

    @Transactional(readOnly = true)
    public Position position(UUID clientId, UUID partyId, Kind kind) {
        clients.find(clientId);
        String name = jdbc.queryForList("select name from parties where id = ? and client_id = ?", String.class, partyId, clientId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Customer or vendor"));
        LocalDate far = LocalDate.of(9999, 12, 31), today = LocalDate.now();
        Map<UUID, List<BillAmount>> links = new HashMap<>();
        jdbc.query("select line_id, invoice_id, amount from settlement_allocations where client_id = ? and party_id = ?",
                rs -> { links.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(new BillAmount(rs.getObject(2, UUID.class), Money.str(rs.getBigDecimal(3)))); }, clientId, partyId);
        BigDecimal[] free = {Money.ZERO}, openTotal = {Money.ZERO};
        String side = kind == Kind.RECEIVABLE ? "credit" : "debit";
        // Notes that settle their own invoice need no linking, so they are not offered.
        List<Entry> entries = jdbc.query("select l.id, e.id journal_id, e.entry_number, e.entry_date, e.narration, l." + side + " amount from journal_entry_lines l join journal_entries e on e.id = l.journal_entry_id "
                + "join ledger_accounts a on a.id = l.account_id where e.client_id = ? and l.party_id = ? and (a.template_code = ? or a.subtype = ?) and l." + side + " > 0 and " + LIVE
                + " and (exists (select 1 from settlement_allocations s where s.line_id = l.id) or not exists (select 1 from invoices n where n.journal_entry_id = e.id and n.original_invoice_id is not null)) order by e.entry_date desc, e.entry_number desc",
                (rs, i) -> {
                    UUID line = rs.getObject("id", UUID.class);
                    BigDecimal amount = Money.of(rs.getBigDecimal("amount")), used = links.getOrDefault(line, List.of()).stream().map(x -> new BigDecimal(x.amount())).reduce(Money.ZERO, BigDecimal::add);
                    free[0] = free[0].add(amount.subtract(used));
                    return new Entry(line, rs.getObject("journal_id", UUID.class), rs.getString("entry_number"), rs.getObject("entry_date", LocalDate.class), rs.getString("narration"), Money.str(amount), Money.str(used), Money.str(amount.subtract(used)), links.getOrDefault(line, List.of()));
                }, clientId, partyId, kind == Kind.RECEIVABLE ? "IN-STANDARD:1130" : "IN-STANDARD:2110", kind == Kind.RECEIVABLE ? "RECEIVABLE" : "PAYABLE", far, far);
        Map<UUID, BigDecimal> settled = settled(clientId, partyId, kind, far);
        List<Bill> bills = jdbc.query("""
                select id, coalesce(invoice_number, supplier_invoice_number) num, invoice_date, coalesce(due_date, invoice_date) due, grand_total from invoices
                where client_id = ? and party_id = ? and invoice_type = ? and status = 'POSTED' order by invoice_date, created_at""", (rs, i) -> {
            BigDecimal total = Money.of(rs.getBigDecimal("grand_total")), done = settled.getOrDefault(rs.getObject("id", UUID.class), Money.ZERO).min(total), open = total.subtract(done);
            openTotal[0] = openTotal[0].add(open);
            LocalDate due = rs.getObject("due", LocalDate.class);
            return new Bill(rs.getObject("id", UUID.class), rs.getString("num"), rs.getObject("invoice_date", LocalDate.class), due, Money.str(total), Money.str(done), Money.str(open), open.signum() > 0 && due.isBefore(today));
        }, clientId, partyId, kind == Kind.RECEIVABLE ? "SALES" : "PURCHASE");
        return new Position(partyId, name, kind, entries, bills, Money.str(openTotal[0]), Money.str(free[0]));
    }

    /** Replaces the links of one receipt or payment. */
    @Transactional
    public Position allocate(AllocateRequest r) {
        clients.findOpen(r.clientId());
        lock(r.partyId());
        Map<UUID, BigDecimal> wanted = new LinkedHashMap<>();
        for (BillAmount m : r.allocations()) {
            BigDecimal amount = m.amount() == null || m.amount().isBlank() ? Money.ZERO : Money.parse(m.amount(), "allocations");
            if (amount.signum() < 0) throw ApiException.field("allocations", "Enter positive amounts");
            if (amount.signum() > 0 && wanted.put(m.invoiceId(), amount) != null) throw ApiException.field("allocations", "The same invoice appears twice");
        }
        Position before = position(r.clientId(), r.partyId(), r.kind());
        Entry entry = before.entries().stream().filter(e -> e.lineId().equals(r.lineId())).findFirst().orElseThrow(() -> ApiException.notFound("Receipt or payment"));
        jdbc.update("delete from settlement_allocations where line_id = ? and client_id = ?", r.lineId(), r.clientId());
        Position now = position(r.clientId(), r.partyId(), r.kind());
        if (wanted.values().stream().reduce(Money.ZERO, BigDecimal::add).compareTo(new BigDecimal(entry.amount())) > 0) {
            throw ApiException.field("allocations", "The amounts add up to more than the entry's ₹" + entry.amount());
        }
        for (var w : wanted.entrySet()) {
            Bill bill = now.bills().stream().filter(b -> b.invoiceId().equals(w.getKey())).findFirst().orElseThrow(() -> ApiException.field("allocations", "One of the invoices does not belong to this party"));
            if (w.getValue().compareTo(new BigDecimal(bill.open())) > 0) throw ApiException.field("allocations", "Invoice " + bill.number() + " has only ₹" + bill.open() + " open");
            insert(r.clientId(), r.partyId(), r.lineId(), w.getKey(), w.getValue());
        }
        audit.record("SETTLEMENT_CHANGED", "PARTY", r.partyId(), r.clientId(), Map.of("entry", String.valueOf(entry.entryNumber()), "before", entry.allocations().size(), "after", wanted.size()));
        return position(r.clientId(), r.partyId(), r.kind());
    }

    /** Uses up what is not linked yet, oldest entries on the oldest open invoices. */
    @Transactional
    public Position oldestFirst(AutoRequest r) {
        clients.findOpen(r.clientId());
        lock(r.partyId());
        Position p = position(r.clientId(), r.partyId(), r.kind());
        Map<UUID, BigDecimal> open = new LinkedHashMap<>();
        p.bills().forEach(b -> open.put(b.invoiceId(), new BigDecimal(b.open())));
        int links = 0;
        for (Entry e : p.entries().reversed()) {
            BigDecimal free = new BigDecimal(e.free());
            for (UUID invoice : open.keySet()) {
                BigDecimal amount = free.min(open.get(invoice));
                if (amount.signum() <= 0) continue;
                insert(r.clientId(), r.partyId(), e.lineId(), invoice, amount);
                open.merge(invoice, amount.negate(), BigDecimal::add);
                free = free.subtract(amount);
                links++;
            }
        }
        audit.record("SETTLEMENT_OLDEST_FIRST", "PARTY", r.partyId(), r.clientId(), Map.of("links", links));
        return position(r.clientId(), r.partyId(), r.kind());
    }

    /** One change at a time per party, so two people cannot settle the same bill twice. */
    private void lock(UUID partyId) {
        if (jdbc.queryForList("select id from parties where id = ? for update", UUID.class, partyId).isEmpty()) throw ApiException.notFound("Customer or vendor");
    }

    private void insert(UUID clientId, UUID partyId, UUID line, UUID invoice, BigDecimal amount) {
        jdbc.update("""
                insert into settlement_allocations (organisation_id, client_id, party_id, line_id, invoice_id, amount, created_by) values (?,?,?,?,?,?,?)
                on conflict (line_id, invoice_id) do update set amount = settlement_allocations.amount + excluded.amount""", Organisations.current(), clientId, partyId, line, invoice, amount, CurrentUser.require().id());
    }

    @RestController
    @RequestMapping("/api/v1/accounting/settlements")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public static class Controller {
        private final SettlementService service;

        public Controller(SettlementService service) {
            this.service = service;
        }

        @GetMapping
        public Position get(@RequestParam UUID clientId, @RequestParam UUID partyId, @RequestParam Kind kind) {
            return service.position(clientId, partyId, kind);
        }

        @PutMapping
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Position allocate(@Valid @RequestBody AllocateRequest r) {
            return service.allocate(r);
        }

        @PostMapping("/oldest-first")
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Position oldestFirst(@Valid @RequestBody AutoRequest r) {
            return service.oldestFirst(r);
        }
    }
}
