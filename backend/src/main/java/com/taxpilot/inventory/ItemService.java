package com.taxpilot.inventory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.AccountType;
import com.taxpilot.accounting.AccountingDtos.AccountRequest;
import com.taxpilot.accounting.AccountingDtos.JournalLineRequest;
import com.taxpilot.accounting.AccountingDtos.JournalRequest;
import com.taxpilot.accounting.ChartOfAccountsService;
import com.taxpilot.accounting.JournalEntry;
import com.taxpilot.accounting.JournalService;
import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.gst.GstLedgers;
import com.taxpilot.invoicing.InvoiceService;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Items with their HSN and GST rate, stock at weighted average cost, and the closing stock entry. */
@Service
public class ItemService {

    private static final String STOCK_CHANGE = "5130";

    public record ItemRequest(@NotNull UUID clientId, @NotBlank @Size(max = 40) String code, @NotBlank @Size(max = 200) String name, @NotBlank @Pattern(regexp = "GOODS|SERVICE") String kind, @NotBlank @Size(max = 10) String unit,
                              @NotBlank @Pattern(regexp = "[0-9]{4,8}", message = "HSN/SAC must be 4 to 8 digits") String hsnSac, @NotBlank String gstRate, String salePrice, String purchasePrice, String openingQty,
                              String openingValue, String reorderLevel, Boolean active, Long version) {
    }

    public record Item(UUID id, String code, String name, String kind, String unit, String hsnSac, String gstRate, String salePrice, String purchasePrice, String openingQty, String openingValue, String reorderLevel, boolean active,
                       long version, boolean rateValid) {
    }

    public record RateChange(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "[0-9]{2,8}", message = "Enter 2 to 8 digits") String hsnPrefix, String fromRate, @NotBlank String toRate) {
    }

    public record StockLine(UUID itemId, String code, String name, String unit, String opening, String in, String out, String adjusted, String closing, String averageCost, String value, boolean low, boolean negative) {
    }

    public record Stock(LocalDate asOf, List<StockLine> lines, String totalValue, String bookValue, String difference) {
    }

    private record Move(UUID item, LocalDate on, int order, BigDecimal qty, BigDecimal value, boolean adjustment) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final InvoiceService invoices;
    private final ChartOfAccountsService chart;
    private final JournalService journals;
    private final AuditService audit;

    public ItemService(JdbcTemplate jdbc, ClientService clients, InvoiceService invoices, ChartOfAccountsService chart, JournalService journals, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.invoices = invoices;
        this.chart = chart;
        this.journals = journals;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Item> list(UUID clientId) {
        clients.find(clientId);
        List<BigDecimal> valid = validRates();
        return jdbc.query("select * from items where client_id=? order by active desc, name", (rs, i) -> {
            BigDecimal rate = rs.getBigDecimal("gst_rate");
            return new Item(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getString("kind"), rs.getString("unit"), rs.getString("hsn_sac"), plain(rate), money(rs.getBigDecimal("sale_price")),
                    money(rs.getBigDecimal("purchase_price")), plain(rs.getBigDecimal("opening_qty")), Money.str(rs.getBigDecimal("opening_value")), plain(rs.getBigDecimal("reorder_level")), rs.getBoolean("active"),
                    rs.getLong("version"), valid.stream().anyMatch(v -> v.compareTo(rate) == 0));
        }, clientId);
    }

    private List<BigDecimal> validRates() {
        return invoices.rates(LocalDate.now()).stream().map(r -> new BigDecimal(r.rate())).toList();
    }

    private BigDecimal rate(String raw, String field) {
        BigDecimal rate = number(raw, field, 3);
        if (rate == null || validRates().stream().noneMatch(v -> v.compareTo(rate) == 0)) throw ApiException.field(field, "This is not a GST rate in the current tax rules");
        return rate;
    }

    @Transactional
    public Item save(UUID id, ItemRequest r) {
        clients.findOpen(r.clientId());
        BigDecimal qty = zero(number(r.openingQty(), "openingQty", 3)), value = zero(number(r.openingValue(), "openingValue", 2)), rate = rate(r.gstRate(), "gstRate");
        BigDecimal sale = number(r.salePrice(), "salePrice", 2), buy = number(r.purchasePrice(), "purchasePrice", 2), reorder = number(r.reorderLevel(), "reorderLevel", 3);
        if (r.kind().equals("SERVICE") && qty.signum() > 0) throw ApiException.field("openingQty", "Services have no stock");
        if (qty.signum() == 0 && value.signum() > 0) throw ApiException.field("openingQty", "Enter the quantity for this value");
        boolean fresh = id == null;
        UUID key = fresh ? UUID.randomUUID() : id;
        try {
            if (fresh) {
                jdbc.update("insert into items (id, organisation_id, client_id, code, name, kind, unit, hsn_sac, gst_rate, sale_price, purchase_price, opening_qty, opening_value, reorder_level) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        key, Organisations.current(), r.clientId(), r.code().trim().toUpperCase(), r.name().trim(), r.kind(), r.unit().trim().toUpperCase(), r.hsnSac(), rate, sale, buy, qty, value, reorder);
            } else if (jdbc.update("update items set code=?, name=?, kind=?, unit=?, hsn_sac=?, gst_rate=?, sale_price=?, purchase_price=?, opening_qty=?, opening_value=?, reorder_level=?, active=?, version=version+1 where id=? and client_id=? and version=?",
                    r.code().trim().toUpperCase(), r.name().trim(), r.kind(), r.unit().trim().toUpperCase(), r.hsnSac(), rate, sale, buy, qty, value, reorder, r.active() == null || r.active(), key, r.clientId(),
                    r.version() == null ? -1 : r.version()) == 0) {
                throw ApiException.conflict("STALE_VERSION", "This item was changed by someone else. Reload and try again.");
            }
        } catch (DuplicateKeyException e) {
            throw ApiException.field("code", "This item code is already used");
        }
        audit.record(fresh ? "ITEM_ADDED" : "ITEM_UPDATED", "ITEM", key, r.clientId(), Map.of("code", r.code(), "gstRate", plain(rate)));
        return list(r.clientId()).stream().filter(i -> i.id().equals(key)).findFirst().orElseThrow();
    }

    /** After a rate amendment: moves every item under an HSN heading to the new rate in one step. */
    @Transactional
    public int changeRate(RateChange r) {
        clients.findOpen(r.clientId());
        BigDecimal to = rate(r.toRate(), "toRate"), from = number(r.fromRate(), "fromRate", 3);
        int n = jdbc.update("update items set gst_rate=?, version=version+1 where client_id=? and hsn_sac like ? and (?::numeric is null or gst_rate=?) and gst_rate<>?", to, r.clientId(), r.hsnPrefix() + "%", from, from, to);
        audit.record("ITEM_RATES_CHANGED", "CLIENT", r.clientId(), r.clientId(), Map.of("hsn", r.hsnPrefix(), "to", plain(to), "items", n));
        return n;
    }

    @Transactional
    public void adjust(UUID itemId, LocalDate on, String quantity, String reason) {
        Map<String, Object> item = jdbc.queryForList("select client_id, kind from items where id=?", itemId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Item"));
        if ("SERVICE".equals(item.get("kind"))) throw ApiException.field("quantity", "Services have no stock");
        if (on.isAfter(LocalDate.now())) throw ApiException.field("adjustedOn", "The date cannot be in the future");
        boolean less = quantity.trim().startsWith("-");
        BigDecimal q = number(less ? quantity.trim().substring(1) : quantity, "quantity", 3);
        if (q == null || q.signum() == 0) throw ApiException.field("quantity", "Enter a quantity, with a minus sign for a loss");
        UUID client = (UUID) item.get("client_id");
        jdbc.update("insert into stock_adjustments (organisation_id, client_id, item_id, adjusted_on, quantity, reason, created_by) values (?,?,?,?,?,?,?)", Organisations.current(), client, itemId, on, less ? q.negate() : q, reason.trim(),
                CurrentUser.require().id());
        audit.record("STOCK_ADJUSTED", "ITEM", itemId, client, Map.of("quantity", quantity.trim(), "reason", reason.trim()));
    }

    @Transactional(readOnly = true)
    public Stock stock(UUID clientId, LocalDate asOf) {
        clients.find(clientId);
        List<Move> moves = jdbc.query("""
                select * from (
                  select l.item_id, i.invoice_date d, case when i.invoice_type in ('PURCHASE','CREDIT_NOTE') then 0 else 2 end o,
                    case when i.invoice_type in ('PURCHASE','CREDIT_NOTE') then l.quantity else -l.quantity end q, case when i.invoice_type='PURCHASE' then l.taxable_value end v, false a
                  from invoice_lines l join invoices i on i.id=l.invoice_id where i.client_id=? and i.status='POSTED' and l.item_id is not null and i.invoice_date<=?
                  union all select item_id, adjusted_on, 1, quantity, null, true from stock_adjustments where client_id=? and adjusted_on<=?) m order by d, o""",
                (rs, i) -> new Move(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getInt(3), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBoolean(6)), clientId, asOf, clientId, asOf);
        List<StockLine> lines = new ArrayList<>();
        BigDecimal[] total = {Money.ZERO};
        jdbc.query("select * from items where client_id=? and kind='GOODS' order by name", rs -> {
            UUID id = rs.getObject("id", UUID.class);
            BigDecimal opening = rs.getBigDecimal("opening_qty"), qty = opening, value = rs.getBigDecimal("opening_value"), in = BigDecimal.ZERO, out = BigDecimal.ZERO, adj = BigDecimal.ZERO;
            BigDecimal average = qty.signum() > 0 ? value.divide(qty, 6, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            for (Move m : moves) {
                if (!m.item.equals(id)) continue;
                BigDecimal moved = m.value != null ? m.value : m.qty.multiply(average); // everything but a purchase moves at average cost
                qty = qty.add(m.qty);
                value = qty.signum() <= 0 ? BigDecimal.ZERO : value.add(moved);
                if (m.value != null && qty.signum() > 0) average = value.divide(qty, 6, RoundingMode.HALF_UP);
                if (m.adjustment) adj = adj.add(m.qty);
                else if (m.qty.signum() > 0) in = in.add(m.qty);
                else out = out.subtract(m.qty);
            }
            value = value.setScale(2, RoundingMode.HALF_UP);
            total[0] = total[0].add(value);
            BigDecimal reorder = rs.getBigDecimal("reorder_level");
            lines.add(new StockLine(id, rs.getString("code"), rs.getString("name"), rs.getString("unit"), plain(opening), plain(in), plain(out), plain(adj), plain(qty), Money.str(average.setScale(2, RoundingMode.HALF_UP)), Money.str(value),
                    reorder != null && qty.compareTo(reorder) <= 0, qty.signum() < 0));
        }, clientId);
        BigDecimal book = jdbc.queryForObject("""
                select coalesce(sum(l.debit-l.credit),0) from journal_entry_lines l join journal_entries j on j.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id
                where j.client_id=? and j.status in ('POSTED','REVERSED') and j.entry_date<=? and a.template_code='IN-STANDARD:1190'""", BigDecimal.class, clientId, asOf);
        return new Stock(asOf, lines, Money.str(total[0]), Money.str(book), Money.str(total[0].subtract(book)));
    }

    /** Draft journal that brings the inventory ledger to the value of stock on hand. */
    @Transactional
    public UUID closingEntry(UUID clientId, LocalDate asOf) {
        Stock s = stock(clientId, asOf);
        if (s.lines().stream().anyMatch(StockLine::negative)) throw ApiException.conflict("NEGATIVE_STOCK", "Some items have negative stock. Correct them first.");
        BigDecimal diff = new BigDecimal(s.difference());
        if (diff.signum() == 0) throw ApiException.conflict("NO_DIFFERENCE", "The books already show this stock value");
        UUID inventory = GstLedgers.account(jdbc, clientId, "1190");
        UUID change = jdbc.queryForList("select id from ledger_accounts where client_id=? and code=? and account_type='EXPENSE' and not is_group", UUID.class, clientId, STOCK_CHANGE).stream().findFirst().orElseGet(() -> {
            UUID parent = jdbc.queryForList("select id from ledger_accounts where client_id=? and template_code='IN-STANDARD:5100'", UUID.class, clientId).stream().findFirst().orElse(null);
            UUID id = chart.create(new AccountRequest(clientId, STOCK_CHANGE, "Change in Stock", AccountType.EXPENSE, null, parent, false, true, "Opening less closing stock", null, null)).id();
            return id;
        });
        String amount = Money.str(diff.abs());
        boolean more = diff.signum() > 0;
        return journals.create(new JournalRequest(clientId, asOf, JournalEntry.Type.GENERAL, "Stock on hand at " + asOf.format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy", java.util.Locale.ENGLISH)) + " as per item register", "STOCK-" + asOf,
                List.of(new JournalLineRequest(inventory, more ? amount : null, more ? null : amount, "Stock on hand"), new JournalLineRequest(change, more ? null : amount, more ? amount : null, "Change in stock")), null), null).journal().id();
    }

    private static BigDecimal number(String raw, String field, int scale) {
        if (raw == null || raw.isBlank()) return null;
        try {
            BigDecimal v = com.taxpilot.common.Numbers.parse(raw);
            if (v.signum() < 0) throw ApiException.field(field, "Enter zero or a positive number");
            if (v.stripTrailingZeros().scale() > scale || v.precision() > 16) throw ApiException.field(field, "Use at most " + scale + " decimals");
            return v;
        } catch (NumberFormatException e) {
            throw ApiException.field(field, "Enter a number");
        }
    }

    private static BigDecimal zero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.signum() == 0 ? "0" : v.stripTrailingZeros().toPlainString();
    }

    private static String money(BigDecimal v) {
        return v == null ? null : Money.str(v);
    }

    @RestController
    @RequestMapping("/api/v1/items")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public static class Controller {

        public record Adjustment(@NotNull LocalDate adjustedOn, @NotBlank String quantity, @NotBlank @Size(max = 300) String reason) {
        }

        public record Closing(@NotNull UUID clientId, @NotNull LocalDate asOf) {
        }

        private final ItemService service;

        public Controller(ItemService service) {
            this.service = service;
        }

        @GetMapping
        public List<Item> list(@RequestParam UUID clientId) {
            return service.list(clientId);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Item create(@Valid @RequestBody ItemRequest r) {
            return service.save(null, r);
        }

        @PutMapping("/{id}")
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Item update(@PathVariable UUID id, @Valid @RequestBody ItemRequest r) {
            return service.save(id, r);
        }

        @PostMapping("/rate-change")
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Map<String, Integer> rate(@Valid @RequestBody RateChange r) {
            return Map.of("changed", service.changeRate(r));
        }

        @PostMapping("/{id}/adjustments")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public void adjust(@PathVariable UUID id, @Valid @RequestBody Adjustment a) {
            service.adjust(id, a.adjustedOn(), a.quantity(), a.reason());
        }

        @GetMapping("/stock")
        public Stock stock(@RequestParam UUID clientId, @RequestParam LocalDate asOf) {
            return service.stock(clientId, asOf);
        }

        @PostMapping("/closing-entry")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Map<String, UUID> closing(@Valid @RequestBody Closing c) {
            return Map.of("journalId", service.closingEntry(c.clientId(), c.asOf()));
        }
    }
}
