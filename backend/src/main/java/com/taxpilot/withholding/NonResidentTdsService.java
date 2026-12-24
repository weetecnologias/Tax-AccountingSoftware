package com.taxpilot.withholding;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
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

import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.withholding.WithholdingService.Entry;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Tax on payments to non-residents: the lower of the Act rate and the treaty rate, with the conditions for each. */
@Service
public class NonResidentTdsService {

    /** Names of the payee's status in the order of the department's codes 1 to 10. */
    private static final List<String> PAYEE = List.of("COMPANY", "INDIVIDUAL", "INDIVIDUAL", "INDIVIDUAL", "AOP_COMPANIES", "COOPERATIVE", "FIRM", "INDIVIDUAL", "INDIVIDUAL", "INDIVIDUAL");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    public record Country(int code, String name) {
    }

    public record ProfileRequest(@NotNull @Min(1) @Max(10) Integer statusCode, @NotNull Integer countryCode, Boolean oldRegime, LocalDate residencyValidTo, @Size(max = 40) String form41Reference, @Size(max = 25) String foreignTaxId,
                                 @Size(max = 150) String address, @Size(max = 75) String email, @Size(max = 15) String phone) {
    }

    public record Profile(UUID partyId, String party, String pan, int statusCode, int countryCode, String country, boolean oldRegime, LocalDate residencyValidTo, String form41Reference, String foreignTaxId, String address, String email, String phone) {
    }

    /** @param treatyRate rate in the tax treaty for this income; blank when no treaty is claimed */
    public record PaymentRequest(@NotNull UUID clientId, @NotNull UUID partyId, @NotBlank String ruleCode, @NotNull LocalDate eventDate, @NotBlank String amount, String treatyRate, @Size(max = 60) String treatyArticle, Boolean grossUp,
                                 @Size(max = 26) String form145Reference) {
    }

    public record Preview(String section, String actRate, String treatyRate, String rate, String basis, String taxableAmount, String taxAmount, String net, String reason, String remittanceForm, boolean provisional) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final RuleService rules;
    private final WithholdingService withholding;
    private final AuditService audit;
    private final List<Country> countries;

    public NonResidentTdsService(JdbcTemplate jdbc, ClientService clients, RuleService rules, WithholdingService withholding, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.rules = rules;
        this.withholding = withholding;
        this.audit = audit;
        try {
            countries = new ClassPathResource("tds/countries.txt").getContentAsString(StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank())
                    .map(l -> new Country(Integer.parseInt(l.substring(0, l.indexOf(' '))), l.substring(l.indexOf(' ') + 1).trim())).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Transactional(readOnly = true)
    public List<Profile> profiles(UUID clientId) {
        clients.find(clientId);
        Map<Integer, String> names = new HashMap<>();
        countries.forEach(c -> names.put(c.code, c.name));
        return jdbc.query("select n.*, p.name, p.pan from non_resident_payees n join parties p on p.id = n.party_id where n.client_id = ? order by lower(p.name)", (rs, i) -> new Profile(rs.getObject("party_id", UUID.class), rs.getString("name"),
                rs.getString("pan"), rs.getInt("status_code"), rs.getInt("country_code"), names.get(rs.getInt("country_code")), rs.getBoolean("old_regime"), rs.getObject("residency_valid_to", LocalDate.class), rs.getString("form41_reference"),
                rs.getString("foreign_tax_id"), rs.getString("address"), rs.getString("email"), rs.getString("phone")), clientId);
    }

    @Transactional
    public Profile saveProfile(UUID partyId, ProfileRequest r) {
        UUID client = jdbc.queryForList("select client_id from parties where id = ?", UUID.class, partyId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Party"));
        clients.findOpen(client);
        if (countries.stream().noneMatch(c -> c.code == r.countryCode())) throw ApiException.field("countryCode", "Choose the country");
        jdbc.update("""
                insert into non_resident_payees (party_id, organisation_id, client_id, status_code, country_code, old_regime, residency_valid_to, form41_reference, foreign_tax_id, address, email, phone) values (?,?,?,?,?,?,?,?,?,?,?,?)
                on conflict (party_id) do update set status_code=excluded.status_code, country_code=excluded.country_code, old_regime=excluded.old_regime, residency_valid_to=excluded.residency_valid_to, form41_reference=excluded.form41_reference,
                  foreign_tax_id=excluded.foreign_tax_id, address=excluded.address, email=excluded.email, phone=excluded.phone, updated_at=now()""", partyId, Organisations.current(), client, r.statusCode(), r.countryCode(), Boolean.TRUE.equals(r.oldRegime()),
                r.residencyValidTo(), blank(r.form41Reference()), blank(r.foreignTaxId()), blank(r.address()), blank(r.email()), blank(r.phone()));
        audit.record("NON_RESIDENT_SAVED", "PARTY", partyId, client, Map.of("country", r.countryCode()));
        return profiles(client).stream().filter(p -> p.partyId.equals(partyId)).findFirst().orElseThrow();
    }

    private record Calc(Profile payee, RuleVersion rule, RuleVersion settings, RuleVersion surcharge, RuleVersion cess, BigDecimal act, BigDecimal treaty, BigDecimal rate, String basis, BigDecimal base, BigDecimal tax, String reason, String remittance) {
    }

    private Calc calculate(PaymentRequest r) {
        Profile p = profiles(r.clientId()).stream().filter(x -> x.partyId.equals(r.partyId())).findFirst().orElseThrow(() -> ApiException.field("partyId", "Add the payee's country and status first"));
        if (!r.ruleCode().startsWith("TDS.NR.") || r.ruleCode().equals("TDS.NR.SETTINGS") || r.ruleCode().equals("TDS.NR.SURCHARGE")) throw ApiException.field("ruleCode", "Choose the nature of payment");
        BigDecimal amount = Money.parse(r.amount(), "amount");
        if (amount.signum() <= 0) throw ApiException.field("amount", "Enter an amount above zero");
        LocalDate on = r.eventDate(), from = WithholdingService.fyStart(on);
        RuleVersion rule = rules.resolve(r.ruleCode(), on), settings = rules.resolve("TDS.NR.SETTINGS", on), surcharges = rules.resolve("TDS.NR.SURCHARGE", on), cess = rules.resolve("IT.CESS", on);
        BigDecimal year = jdbc.queryForObject("select coalesce(sum(amount),0) from withholding_entries where party_id=? and kind='NON_RESIDENT' and event_date between ? and ?", BigDecimal.class, r.partyId(), from, from.plusYears(1).minusDays(1)).add(amount);
        String payee = PAYEE.get(p.statusCode - 1);
        // Dividends and gains of individuals have a ceiling and do not count towards the two highest steps of other income
        BigDecimal ceiling = payee.equals("INDIVIDUAL") ? rule.optNum("surchargeMax").orElse(null) : null, steep = year;
        if (payee.equals("INDIVIDUAL") && ceiling == null) steep = year.subtract(jdbc.queryForObject("""
                select coalesce(sum(w.amount),0) from withholding_entries w join tax_rule_versions v on v.id=w.rule_version_id where w.party_id=? and w.kind='NON_RESIDENT' and w.event_date between ? and ? and coalesce(v.parameters->>'surchargeMax','')<>''""",
                BigDecimal.class, r.partyId(), from, from.plusYears(1).minusDays(1)));
        BigDecimal extra = BigDecimal.ZERO;
        for (var row : surcharges.rows("items")) {
            BigDecimal step = new BigDecimal(row.path(p.oldRegime ? "rate" : "newRegimeRate").asString("0"));
            if (row.path("payee").asString().equals(payee) && (step.compareTo(new BigDecimal("15")) > 0 ? steep : year).compareTo(new BigDecimal(row.path("above").asString())) > 0) extra = step;
        }
        if (ceiling != null) extra = extra.min(ceiling);
        BigDecimal factor = HUNDRED.add(extra).multiply(HUNDRED.add(cess.num("rate"))).divide(new BigDecimal("10000"), 6, RoundingMode.HALF_UP);
        BigDecimal act = rule.num(payee.equals("COMPANY") ? "rateCompany" : "rateOther").multiply(factor).setScale(3, RoundingMode.HALF_UP), treaty = null, rate = act;
        String basis = "A", reason = "Rate of the Act with surcharge " + extra.stripTrailingZeros().toPlainString() + "% and cess " + cess.text("rate") + "%";
        if (blank(r.treatyRate()) != null) {
            treaty = percent(r.treatyRate());
            if ("yes".equals(settings.text("surchargeOnTreaty"))) treaty = treaty.multiply(factor).setScale(3, RoundingMode.HALF_UP);
            if (p.residencyValidTo == null || p.residencyValidTo.isBefore(on) || p.form41Reference == null) reason += ". The treaty rate cannot be used without a residency certificate valid on this date and Form 41";
            else if (treaty.compareTo(act) < 0) {
                rate = treaty;
                basis = "B";
                reason = "Treaty rate" + (blank(r.treatyArticle()) == null ? "" : ", " + r.treatyArticle().trim());
            }
        }
        boolean details = p.address != null && p.email != null && p.phone != null && p.foreignTaxId != null;
        if (p.pan == null && !("yes".equals(rule.text("noPanRelief")) && details)) {
            BigDecimal floor = settings.num("noPanRate");
            if ("yes".equals(settings.text("surchargeOnNoPan"))) floor = floor.multiply(factor).setScale(3, RoundingMode.HALF_UP);
            if (floor.compareTo(rate) > 0) {
                rate = floor;
                basis = "A";
                reason = "Higher rate: no PAN, and address, email, phone and foreign tax number are not all recorded";
            }
        }
        BigDecimal base = amount;
        if (Boolean.TRUE.equals(r.grossUp())) { // the payer bears the tax, so the amount typed is what the payee receives
            base = amount.multiply(HUNDRED).divide(HUNDRED.subtract(rate), 2, RoundingMode.HALF_UP);
            reason += ". Grossed up from Rs. " + Money.str(amount) + ": book the expense at Rs. " + Money.str(base);
        }
        BigDecimal tax = base.multiply(rate).divide(HUNDRED, 0, RoundingMode.HALF_UP).setScale(2);
        String form = year.compareTo(settings.num("remittanceLimit")) <= 0 ? "Form 145, Part A" : "Form 145, Part C with an accountant's Form 146, or Part B with an officer's order";
        return new Calc(p, rule, settings, surcharges, cess, act, treaty, rate, basis, base, tax, reason, form);
    }

    /** A method, because a field read through Spring's wrapper of this class is always empty. */
    public List<Country> countries() {
        return countries;
    }

    private static BigDecimal percent(String v) {
        try {
            BigDecimal x = com.taxpilot.common.Numbers.parse(v);
            if (x.signum() < 0 || x.compareTo(HUNDRED) >= 0) throw new NumberFormatException();
            return x.setScale(3, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw ApiException.field("treatyRate", "Enter a percentage, for example 10");
        }
    }

    @Transactional(readOnly = true)
    public Preview preview(PaymentRequest r) {
        Calc c = calculate(r);
        return new Preview(c.rule.text("section"), plain(c.act), c.treaty == null ? null : plain(c.treaty), plain(c.rate), c.basis.equals("B") ? "Treaty" : "Act", Money.str(c.base), Money.str(c.tax), Money.str(c.base.subtract(c.tax)), c.reason,
                c.remittance, c.rule.provisional() || c.settings.provisional() || c.surcharge.provisional() || c.cess.provisional());
    }

    @Transactional
    public Entry record(PaymentRequest r) {
        Calc c = calculate(r);
        if (r.form145Reference() != null && !r.form145Reference().isBlank() && r.form145Reference().trim().length() != 26) throw ApiException.field("form145Reference", "The acknowledgement has 26 characters");
        Map<String, Object> d = new HashMap<>(Map.of("basis", c.basis, "grossUp", Boolean.TRUE.equals(r.grossUp()) ? "Y" : "N", "form145", r.form145Reference() == null ? "" : r.form145Reference().trim()));
        if (c.basis.equals("B")) d.put("treatyArticle", r.treatyArticle() == null ? "" : r.treatyArticle().trim());
        if (c.reason.startsWith("Higher rate")) d.put("flag", "C");
        return withholding.save(new WithholdingService.NewEntry("NON_RESIDENT", r.clientId(), r.partyId(), null, c.payee.party, c.rule, c.payee.statusCode == 2, c.payee.pan != null, r.eventDate(), c.base, c.base, c.rate, c.tax, c.reason, "2110", d),
                c.settings, c.surcharge, c.cess);
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    @RestController
    @RequestMapping("/api/v1/withholding")
    @PreAuthorize("hasAuthority('TAX_READ')")
    static class Controller {
        private final NonResidentTdsService service;

        Controller(NonResidentTdsService service) {
            this.service = service;
        }

        @GetMapping("/countries")
        List<Country> countries() {
            return service.countries();
        }

        @GetMapping("/non-residents")
        List<Profile> profiles(@RequestParam UUID clientId) {
            return service.profiles(clientId);
        }

        @PutMapping("/non-residents/{partyId}")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        Profile save(@PathVariable UUID partyId, @Valid @RequestBody ProfileRequest r) {
            return service.saveProfile(partyId, r);
        }

        @PostMapping("/non-residents/preview")
        Preview preview(@Valid @RequestBody PaymentRequest r) {
            return service.preview(r);
        }

        @PostMapping("/non-residents/payments")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        Entry record(@Valid @RequestBody PaymentRequest r) {
            return service.record(r);
        }
    }
}
