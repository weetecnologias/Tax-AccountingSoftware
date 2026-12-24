package com.taxpilot.assets;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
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
import org.springframework.web.bind.annotation.PutMapping;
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
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/** Fixed asset register with income tax blocks (written down value) and Companies Act depreciation (straight line). */
@Service
public class AssetService implements FilingCalculator {

    public record AssetRequest(@NotNull UUID clientId, @NotBlank @Size(max = 200) String name, @NotBlank String block, @NotBlank String cost, @NotNull LocalDate acquiredOn,
                               @NotNull LocalDate putToUseOn, String usefulLifeYears) {
    }

    public record DisposalRequest(@NotNull LocalDate disposedOn, @NotBlank String disposalValue) {
    }

    public record OpeningRequest(@NotNull UUID clientId, int startYear, @NotNull Map<String, String> blocks) {
    }

    public record Asset(UUID id, String name, String block, String cost, LocalDate acquiredOn, LocalDate putToUseOn, String usefulLifeYears, LocalDate disposedOn, String disposalValue) {
    }

    private record A(String name, String block, BigDecimal cost, LocalDate use, BigDecimal life, LocalDate sold, BigDecimal value) {
    }

    /** One block for one year. */
    public record BlockYear(BigDecimal opening, BigDecimal full, BigDecimal half, BigDecimal sold, BigDecimal rate, BigDecimal depreciation, BigDecimal gain, BigDecimal closing) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final RuleService rules;
    private final JournalService journals;
    private final AuditService audit;

    public AssetService(JdbcTemplate jdbc, ClientService clients, RuleService rules, JournalService journals, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.rules = rules;
        this.journals = journals;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Asset> list(UUID clientId) {
        return jdbc.query("select * from fixed_assets where client_id=? order by acquired_on, name", (rs, i) -> new Asset(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("block"),
                Money.str(rs.getBigDecimal("cost")), rs.getObject("acquired_on", LocalDate.class), rs.getObject("put_to_use_on", LocalDate.class),
                rs.getBigDecimal("useful_life_years") == null ? null : rs.getBigDecimal("useful_life_years").stripTrailingZeros().toPlainString(), rs.getObject("disposed_on", LocalDate.class),
                rs.getBigDecimal("disposal_value") == null ? null : Money.str(rs.getBigDecimal("disposal_value"))), clientId);
    }

    @Transactional
    public Asset create(AssetRequest r) {
        clients.find(r.clientId());
        BigDecimal cost = Money.parse(r.cost(), "cost");
        if (cost.signum() <= 0) throw ApiException.field("cost", "Enter the cost");
        if (r.putToUseOn().isBefore(r.acquiredOn())) throw ApiException.field("putToUseOn", "The asset cannot be used before it is bought");
        if (rules.resolve("DEP.INCOME_TAX", r.putToUseOn()).item("block", r.block()).isEmpty()) throw ApiException.field("block", "Choose the block of assets");
        BigDecimal life = null;
        if (r.usefulLifeYears() != null && !r.usefulLifeYears().isBlank()) {
            life = Money.parse(r.usefulLifeYears(), "usefulLifeYears");
            if (life.signum() <= 0) throw ApiException.field("usefulLifeYears", "Enter the life in years");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("insert into fixed_assets (id, organisation_id, client_id, name, block, cost, acquired_on, put_to_use_on, useful_life_years, created_by) values (?,?,?,?,?,?,?,?,?,?)", id,
                Organisations.current(), r.clientId(), r.name().trim(), r.block(), cost, r.acquiredOn(), r.putToUseOn(), life, CurrentUser.require().id());
        audit.record("ASSET_ADDED", "FIXED_ASSET", id, r.clientId(), Map.of("name", r.name().trim(), "cost", Money.str(cost)));
        return one(r.clientId(), id);
    }

    @Transactional
    public Asset dispose(UUID id, DisposalRequest r) {
        Map<String, Object> a = row(id);
        BigDecimal value = Money.parse(r.disposalValue(), "disposalValue");
        if (value.signum() < 0) throw ApiException.field("disposalValue", "Enter zero or a positive amount");
        if (r.disposedOn().isBefore(((java.sql.Date) a.get("put_to_use_on")).toLocalDate())) throw ApiException.field("disposedOn", "The sale date is before the asset was used");
        jdbc.update("update fixed_assets set disposed_on=?, disposal_value=? where id=?", r.disposedOn(), value, id);
        audit.record("ASSET_DISPOSED", "FIXED_ASSET", id, (UUID) a.get("client_id"), Map.of("on", r.disposedOn().toString(), "value", Money.str(value)));
        return one((UUID) a.get("client_id"), id);
    }

    @Transactional
    public void delete(UUID id) {
        Map<String, Object> a = row(id);
        UUID client = (UUID) a.get("client_id");
        if (jdbc.queryForObject("select count(*) from tax_filings where client_id=? and filing_type='DEPRECIATION' and status='APPROVED' and period_end >= ?", Long.class, client, a.get("put_to_use_on")) > 0) {
            throw ApiException.conflict("IN_USE", "An approved depreciation schedule includes this asset. Record a disposal instead.");
        }
        jdbc.update("delete from fixed_assets where id=?", id);
        audit.record("ASSET_DELETED", "FIXED_ASSET", id, client, Map.of("name", a.get("name")));
    }

    @Transactional
    public Map<String, String> openings(OpeningRequest r) {
        clients.find(r.clientId());
        jdbc.update("delete from asset_block_openings where client_id=? and start_year=?", r.clientId(), r.startYear());
        r.blocks().forEach((b, v) -> {
            if (v == null || v.isBlank()) return;
            BigDecimal amount = Money.parse(v, "blocks." + b);
            if (amount.signum() < 0) throw ApiException.field("blocks." + b, "Enter zero or a positive amount");
            jdbc.update("insert into asset_block_openings (client_id, organisation_id, start_year, block, opening_wdv) values (?,?,?,?,?)", r.clientId(), Organisations.current(), r.startYear(), b, amount);
        });
        audit.record("BLOCK_OPENINGS_SET", "CLIENT", r.clientId(), r.clientId(), Map.of("year", r.startYear()));
        return getOpenings(r.clientId(), r.startYear());
    }

    @Transactional(readOnly = true)
    public Map<String, String> getOpenings(UUID clientId, int year) {
        Map<String, String> m = new LinkedHashMap<>();
        jdbc.query("select block, opening_wdv from asset_block_openings where client_id=? and start_year=? order by block", rs -> { m.put(rs.getString(1), Money.str(rs.getBigDecimal(2))); }, clientId, year);
        return m;
    }

    private Asset one(UUID client, UUID id) {
        return list(client).stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.queryForList("select * from fixed_assets where id=?", id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Asset"));
    }

    private List<A> assets(UUID clientId) {
        return jdbc.query("select * from fixed_assets where client_id=? order by put_to_use_on, name", (rs, i) -> new A(rs.getString("name"), rs.getString("block"), rs.getBigDecimal("cost"),
                rs.getObject("put_to_use_on", LocalDate.class), rs.getBigDecimal("useful_life_years"), rs.getObject("disposed_on", LocalDate.class), rs.getBigDecimal("disposal_value")), clientId);
    }

    /** Income tax blocks for a year, rolled forward from the latest entered opening balances (or the first asset). */
    public Map<String, BlockYear> blocks(UUID clientId, int startYear, List<RuleVersion> used) {
        List<A> all = assets(clientId);
        Integer base = jdbc.queryForObject("select max(start_year) from asset_block_openings where client_id=? and start_year<=?", Integer.class, clientId, startYear);
        Map<String, BigDecimal> wdv = new LinkedHashMap<>();
        if (base != null) jdbc.query("select block, opening_wdv from asset_block_openings where client_id=? and start_year=?", rs -> { wdv.put(rs.getString(1), rs.getBigDecimal(2)); }, clientId, base);
        int from = base != null ? base : all.stream().mapToInt(a -> fy(a.use)).min().orElse(startYear);
        Map<String, BlockYear> year = new LinkedHashMap<>();
        for (int y = Math.min(from, startYear); y <= startYear; y++) {
            LocalDate end = LocalDate.of(y + 1, 3, 31);
            RuleVersion rule = rules.resolve("DEP.INCOME_TAX", end);
            if (y == startYear) used.add(rule);
            int limit = rule.integer("halfRateBelowDays");
            year = new LinkedHashMap<>();
            for (JsonNode b : rule.rows("items")) {
                String code = b.path("block").asString();
                BigDecimal opening = wdv.getOrDefault(code, Money.ZERO), full = Money.ZERO, half = Money.ZERO, sold = Money.ZERO, rate = new BigDecimal(b.path("rate").asString());
                for (A a : all) {
                    if (!a.block.equals(code)) continue;
                    if (fy(a.use) == y) {
                        if (ChronoUnit.DAYS.between(a.use, end) + 1 >= limit) full = full.add(a.cost);
                        else half = half.add(a.cost);
                    }
                    if (a.sold != null && fy(a.sold) == y) sold = sold.add(a.value);
                }
                if (opening.signum() == 0 && full.signum() == 0 && half.signum() == 0 && sold.signum() == 0) continue;
                BigDecimal net = opening.add(full).add(half).subtract(sold);
                BigDecimal gain = net.signum() < 0 ? net.negate() : Money.ZERO;
                net = net.max(Money.ZERO);
                BigDecimal atHalf = half.min(net), dep = pct(net.subtract(atHalf), rate).add(pct(atHalf, rate.divide(new BigDecimal("2"))));
                year.put(code, new BlockYear(opening, full, half, sold, rate, dep, gain, net.subtract(dep)));
                wdv.put(code, net.subtract(dep));
            }
        }
        return year;
    }

    private static BigDecimal pct(BigDecimal v, BigDecimal rate) {
        return v.multiply(rate).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
    }

    private static int fy(LocalDate d) {
        return d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1;
    }

    // ------------------------------------------------------------ yearly schedule

    @Override
    public boolean supports(String type) {
        return type.equals("DEPRECIATION");
    }

    @Override
    public boolean needsRegistration() {
        return false;
    }

    @Override
    public boolean fileable() {
        return false;
    }

    @Override
    public Result compute(Scope s) {
        if (s.from().getMonthValue() != 4 || s.from().getDayOfMonth() != 1 || !s.to().equals(s.from().plusYears(1).minusDays(1))) throw ApiException.field("periodEnd", "Choose a full financial year");
        Result r = new Result();
        List<List<String>> rows = new ArrayList<>();
        BigDecimal it = Money.ZERO, gain = Money.ZERO;
        for (var e : blocks(s.clientId(), s.from().getYear(), r.rules()).entrySet()) {
            BlockYear b = e.getValue();
            it = it.add(b.depreciation);
            gain = gain.add(b.gain);
            rows.add(List.of(e.getKey().replace('_', ' '), Money.str(b.opening), Money.str(b.full), Money.str(b.half), Money.str(b.sold), b.rate.toPlainString(), Money.str(b.depreciation), Money.str(b.closing)));
        }
        r.section("Income tax: blocks of assets", "Block|#Opening WDV|#Added, full rate|#Added, half rate|#Sold|#Rate %|#Depreciation|#Closing WDV", rows, null);
        RuleVersion ca = rules.resolve("DEP.COMPANIES_ACT", s.to());
        r.rules().add(ca);
        BigDecimal residual = ca.num("residualPercent"), book = Money.ZERO;
        List<List<String>> lines = new ArrayList<>();
        for (A a : assets(s.clientId())) {
            if (a.use.isAfter(s.to()) || (a.sold != null && a.sold.isBefore(s.from()))) continue;
            BigDecimal life = a.life != null ? a.life : new BigDecimal(ca.item("block", a.block).orElseThrow(() -> ApiException.conflict("RULE_INCOMPLETE", "No useful life for " + a.block)).path("years").asString());
            BigDecimal depreciable = a.cost.subtract(pct(a.cost, residual));
            BigDecimal before = accumulated(depreciable, life, a.use, s.from().minusDays(1)), after = accumulated(depreciable, life, a.use, a.sold != null && !a.sold.isAfter(s.to()) ? a.sold : s.to());
            BigDecimal dep = after.subtract(before);
            book = book.add(dep);
            lines.add(List.of(a.name, Money.str(a.cost), life.stripTrailingZeros().toPlainString(), Money.str(before), Money.str(dep), a.sold != null && !a.sold.isAfter(s.to()) ? "0.00" : Money.str(a.cost.subtract(after))));
            if (a.sold != null && !a.sold.isAfter(s.to())) {
                r.warnings().add(a.name + " was sold: post the sale with a " + (a.value.compareTo(a.cost.subtract(after)) >= 0 ? "profit" : "loss") + " of Rs. " + Money.str(a.value.subtract(a.cost.subtract(after)).abs()));
            }
        }
        r.section("Books: straight line (Companies Act, Schedule II)", "Asset|#Cost|#Life, years|#Depreciation before|#This year|#Net value", lines, null);
        r.figure("Depreciation for income tax", it).figure("Depreciation for the books", book);
        if (gain.signum() > 0) r.warnings().add("A block fell below zero: short-term capital gain of Rs. " + Money.str(gain) + " arises under income tax");
        if (lines.isEmpty() && rows.isEmpty()) r.warnings().add("There are no fixed assets for this year");
        return r.with(Map.of("incomeTax", Money.str(it), "books", Money.str(book), "blockGain", Money.str(gain)));
    }

    private static BigDecimal accumulated(BigDecimal depreciable, BigDecimal life, LocalDate from, LocalDate to) {
        if (to.isBefore(from)) return Money.ZERO;
        BigDecimal days = BigDecimal.valueOf(ChronoUnit.DAYS.between(from, to) + 1);
        return depreciable.multiply(days).divide(life.multiply(new BigDecimal("365.25")), 2, RoundingMode.HALF_UP).min(depreciable);
    }

    @Override
    public void onApproved(Scope s, JsonNode values) {
        BigDecimal v = new BigDecimal(values.path("books").asString("0"));
        if (v.signum() == 0) return;
        String amount = Money.str(v);
        journals.create(new JournalRequest(s.clientId(), s.to(), JournalEntry.Type.GENERAL, "Depreciation for the year ended " + s.to(), "DEP-" + s.to(),
                List.of(new JournalLineRequest(GstLedgers.account(jdbc, s.clientId(), "5400"), amount, null, "Depreciation"), new JournalLineRequest(GstLedgers.account(jdbc, s.clientId(), "1220"), null, amount, "Depreciation")),
                null), null);
    }

    @Override
    public void onReopened(Scope s) {
        for (Map<String, Object> j : jdbc.queryForList("select id, status from journal_entries where client_id=? and reference=? and status not in ('CANCELLED','REVERSED')", s.clientId(), "DEP-" + s.to())) {
            if ("POSTED".equals(j.get("status"))) throw ApiException.conflict("JOURNAL_POSTED", "The depreciation journal is posted. Reverse it before reopening the schedule.");
            journals.cancel((UUID) j.get("id"));
        }
    }

    @RestController
    @RequestMapping("/api/v1/assets")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        private final AssetService service;

        public Controller(AssetService service) {
            this.service = service;
        }

        @GetMapping
        public List<Asset> list(@RequestParam UUID clientId) {
            return service.list(clientId);
        }

        @GetMapping("/openings")
        public Map<String, String> openings(@RequestParam UUID clientId, @RequestParam int startYear) {
            return service.getOpenings(clientId, startYear);
        }

        @PutMapping("/openings")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Map<String, String> setOpenings(@Valid @RequestBody OpeningRequest r) {
            return service.openings(r);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Asset create(@Valid @RequestBody AssetRequest r) {
            return service.create(r);
        }

        @PostMapping("/{id}/dispose")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Asset dispose(@PathVariable UUID id, @Valid @RequestBody DisposalRequest r) {
            return service.dispose(id, r);
        }

        @DeleteMapping("/{id}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void delete(@PathVariable UUID id) {
            service.delete(id);
        }
    }
}
