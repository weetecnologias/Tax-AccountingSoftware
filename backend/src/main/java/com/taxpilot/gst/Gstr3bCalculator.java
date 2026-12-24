package com.taxpilot.gst;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.AccountingDtos.JournalLineRequest;
import com.taxpilot.accounting.AccountingDtos.JournalRequest;
import com.taxpilot.accounting.JournalEntry;
import com.taxpilot.accounting.JournalService;
import com.taxpilot.accounting.Money;
import com.taxpilot.common.Organisations;
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.gst.GstData.Line;
import com.taxpilot.gst.GstData.Tax;
import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Monthly or quarterly summary (GSTR-3B). Credit is taken only for purchase invoices that appear in an imported GSTR-2B
 * (s.16(2)(aa)), are not blocked, were not claimed before, and are within the s.16(4) time limit.
 */
@Component
public class Gstr3bCalculator implements FilingCalculator {

    private final GstData data;
    private final RuleService rules;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final JournalService journals;
    private final CommonCredit common;

    public Gstr3bCalculator(GstData data, RuleService rules, JdbcTemplate jdbc, JsonMapper json, JournalService journals, CommonCredit common) {
        this.common = common;
        this.data = data;
        this.rules = rules;
        this.jdbc = jdbc;
        this.json = json;
        this.journals = journals;
    }

    @Override
    public boolean supports(String type) {
        return "GSTR3B".equals(type);
    }

    @Override
    public boolean needsRegistration() {
        return true;
    }

    @Override
    public String calendarPrefix(String type) {
        return "GSTR3B.";
    }

    record Credit(UUID invoiceId, String number, String party, Tax tax) {
    }

    private record Purchase(UUID id, String number, LocalDate date, String party, boolean rcm, Tax tax, String eligibility, String reason, boolean inTwoB,
                            String ims, boolean itcAvailable) {
    }

    static RuleVersion dueRule(JdbcTemplate jdbc, RuleService rules, UUID reg, LocalDate from, LocalDate to) {
        if (ChronoUnit.MONTHS.between(from, to.plusDays(1)) <= 1) return rules.resolve("DUE.GSTR3B.MONTHLY", to);
        String state = jdbc.queryForObject("select state_code from gst_registrations where id = ?", String.class, reg);
        return rules.resolve("DUE.GSTR3B.QUARTERLY." + (List.of("22", "23", "24", "26", "27", "29", "30", "31", "32", "33", "34", "35", "36", "37").contains(state) ? "A" : "B"), to);
    }

    @Override
    public Result compute(Scope s) {
        Result r = new Result();
        RuleVersion itcRule = rules.resolve("GST.ITC", s.to()), due = dueRule(jdbc, rules, s.gstRegistrationId(), s.from(), s.to());
        RuleVersion interest = rules.resolve("GST.INTEREST", s.to()), fee = rules.resolve("GST.LATE_FEE", s.to()), rates = rules.resolve("GST.RATES", s.to());
        r.rules().addAll(List.of(itcRule, due, interest, fee, rates));

        // 3.1 outward supplies
        List<Line> out = data.lines(s.gstRegistrationId(), s.from(), s.to(), true);
        Tax taxable = GstData.sum(out.stream().filter(l -> l.rate().signum() > 0 && !l.zeroRated())), zeroRated = GstData.sum(out.stream().filter(Line::zeroRated));
        BigDecimal nil = GstData.sum(out.stream().filter(Line::nil)).taxable(), otherExempt = s.amount("otherExempt");
        List<Line> in = data.lines(s.gstRegistrationId(), s.from(), s.to(), false);
        Tax rcm = GstData.sum(in.stream().filter(Line::reverseCharge));
        r.section("3.1 Outward supplies and reverse charge", "Nature|#Taxable value|#IGST|#CGST|#SGST", List.of(
                row("(a) Taxable supplies", taxable), row("(b) Zero-rated supplies: exports and SEZ", zeroRated), row("(c) Nil rated and exempt", new Tax(nil, Money.ZERO, Money.ZERO, Money.ZERO)),
                row("(d) Inward supplies under reverse charge", rcm)), "Non-GST supplies (e) are not recorded separately in the books. Check them before filing.");
        Map<String, Tax> unregistered = new java.util.TreeMap<>();
        out.stream().filter(l -> l.gstin() == null && l.inter() && l.rate().signum() > 0 && !l.zeroRated()).forEach(l -> unregistered.merge(l.pos(), l.tax().times(l.sign()), Tax::plus));
        r.section("3.2 Inter-state supplies to unregistered persons", "Place of supply|#Taxable value|#IGST", unregistered.entrySet().stream()
                .map(e -> List.of(Gstr1Calculator.state(e.getKey()), Money.str(e.getValue().taxable()), Money.str(e.getValue().igst()))).toList(), null);

        // 4 input tax credit
        LocalDate dueDate = RuleMath.dueDate(due, s.to());
        Tax blocked = Tax.ZERO, normal = Tax.ZERO, waiting = Tax.ZERO, lapsed = Tax.ZERO, rcmCredit = Tax.ZERO;
        List<UUID> claimed = new ArrayList<>();
        List<List<String>> notClaimed = new ArrayList<>();
        for (Purchase p : purchases(s)) {
            int fyEnd = p.date.getMonthValue() >= 4 ? p.date.getYear() + 1 : p.date.getYear();
            LocalDate cutoff = LocalDate.of(fyEnd, itcRule.integer("claimCutoffMonth"), itcRule.integer("claimCutoffDay"));
            String why;
            if (!"ELIGIBLE".equals(p.eligibility)) {
                blocked = blocked.plus(p.tax);
                why = "Not eligible: " + p.reason;
            } else if (dueDate.isAfter(cutoff)) {
                lapsed = lapsed.plus(p.tax);
                why = "Time limit passed on " + cutoff;
            } else if (p.rcm) {
                rcmCredit = rcmCredit.plus(p.tax);
                claimed.add(p.id);
                continue;
            } else if (!p.inTwoB) {
                waiting = waiting.plus(p.tax);
                why = "Not in any imported GSTR-2B";
            } else if (!p.itcAvailable) {
                blocked = blocked.plus(p.tax);
                why = "GSTR-2B marks the credit as not available";
            } else if ("REJECT".equals(p.ims) || "PENDING".equals(p.ims)) {
                waiting = waiting.plus(p.tax);
                why = "Marked " + p.ims.toLowerCase() + " in IMS";
            } else {
                normal = normal.plus(p.tax);
                claimed.add(p.id);
                continue;
            }
            notClaimed.add(List.of(p.party, p.number, p.date.format(Gstr1Calculator.DMY), Money.str(p.tax.igst()), Money.str(p.tax.cgst()), Money.str(p.tax.sgst()), why));
        }
        Tax debitNotes = GstData.sum(in.stream().filter(l -> l.note() && !l.reverseCharge())).times(-1);
        Tax reversal = heads(s, "reversal"), reclaim = heads(s, "reclaim");
        Map<String, Object> v = new LinkedHashMap<>();
        BigDecimal exempt = nil.add(otherExempt), turnover = taxable.taxable().add(zeroRated.taxable()).add(exempt);
        v.put("turnover", Map.of("exempt", Money.str(exempt), "total", Money.str(turnover)));
        Tax shared = common.reversal(s, rules.resolve(CommonCredit.RULE, s.to()), claimed, exempt, turnover, r, v);
        Tax net = normal.plus(rcmCredit).plus(reclaim).minus(debitNotes).minus(reversal).minus(shared);
        r.section("4. Input tax credit", "Particulars|#IGST|#CGST|#SGST", List.of(itc("(A)(3) Reverse charge", rcmCredit), itc("(A)(5) All other credit in GSTR-2B", normal.plus(reclaim)),
                itc("(B) Reversed: supplier credits through our debit notes", debitNotes), itc("(B)(1) Reversed: rules 42 and 43 (worked out)", shared), itc("(B) Reversed: rule 37 and others (entered)", reversal), itc("(C) Net credit", net),
                itc("(D) Not claimed: blocked or not available", blocked), itc("Not claimed: awaiting GSTR-2B or IMS", waiting), itc("Not claimed: time limit passed", lapsed)), null);
        r.section("Credit not taken this period", "Supplier|Invoice|Date|#IGST|#CGST|#SGST|Reason", notClaimed, null);

        // 6.1 set-off: IGST credit first, then CGST and SGST credit against their own head and IGST
        Tax opening = opening(s);
        BigDecimal[] credit = {opening.igst().add(net.igst()), opening.cgst().add(net.cgst()), opening.sgst().add(net.sgst())};
        BigDecimal[] owed = {taxable.igst().add(zeroRated.igst()), taxable.cgst(), taxable.sgst()};
        BigDecimal[] adjust = new BigDecimal[3]; // negative credit or liability is carried as a payable or credit
        for (int i = 0; i < 3; i++) {
            adjust[i] = Money.ZERO;
            if (credit[i].signum() < 0) { owed[i] = owed[i].subtract(credit[i]); credit[i] = Money.ZERO; }
            if (owed[i].signum() < 0) { credit[i] = credit[i].subtract(owed[i]); adjust[i] = owed[i].negate(); owed[i] = Money.ZERO; }
        }
        BigDecimal[] liability = owed.clone();
        SetOff off = setOff(owed, credit);
        String[] names = {"IGST", "CGST", "SGST"};
        List<List<String>> pay = new ArrayList<>();
        BigDecimal[] rcmTax = {rcm.igst(), rcm.cgst(), rcm.sgst()}, cash = new BigDecimal[3];
        BigDecimal cashTax = Money.ZERO;
        for (int i = 0; i < 3; i++) {
            cash[i] = owed[i].add(rcmTax[i].max(BigDecimal.ZERO)).setScale(2);
            cashTax = cashTax.add(cash[i]);
            pay.add(List.of(names[i], Money.str(liability[i]), Money.str(off.used[i][0]), Money.str(off.used[i][1]), Money.str(off.used[i][2]), Money.str(rcmTax[i]), Money.str(cash[i])));
        }
        r.section("6.1 Payment of tax", "Head|#Liability|#Paid from IGST credit|#From CGST credit|#From SGST credit|#Reverse charge (cash)|#Payable in cash", pay, null);

        // interest and late fee when filed after the due date
        BigDecimal interestAmt = Money.ZERO, lateFee = Money.ZERO;
        long days = 0;
        if (!s.text("filingDate").isEmpty()) days = Math.max(0, ChronoUnit.DAYS.between(dueDate, LocalDate.parse(s.text("filingDate"))));
        if (days > 0) {
            interestAmt = cashTax.multiply(interest.num("latePayment")).multiply(BigDecimal.valueOf(days)).divide(new BigDecimal("36500"), 2, RoundingMode.HALF_UP);
            boolean nilReturn = out.isEmpty() && in.isEmpty();
            BigDecimal previousTurnover = jdbc.queryForList("select previous_turnover from client_tax_profiles where client_id = ? and previous_turnover is not null", BigDecimal.class, s.clientId()).stream().findFirst().orElse(null);
            if (previousTurnover == null && !nilReturn) r.warnings().add("Previous year turnover is not recorded, so the highest late fee cap was used");
            String cap = nilReturn ? "capNil" : previousTurnover == null || previousTurnover.compareTo(new BigDecimal("50000000")) > 0 ? "capAbove5Cr" : previousTurnover.compareTo(new BigDecimal("15000000")) > 0 ? "capUpTo5Cr" : "capUpTo1_5Cr";
            lateFee = fee.num(nilReturn ? "perDayNil" : "perDay").multiply(BigDecimal.valueOf(days)).min(fee.num(cap)).setScale(2);
        } else if (LocalDate.now().isAfter(dueDate) && s.text("filingDate").isEmpty()) {
            r.warnings().add("The due date " + dueDate.format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy", java.util.Locale.ENGLISH)) + " has passed. Enter the planned filing date to compute interest and late fee.");
        }
        r.section("Interest and late fee", "Due date|#Days late|#Interest|#Late fee (CGST + SGST)", List.of(List.of(dueDate.toString(), String.valueOf(days), Money.str(interestAmt), Money.str(lateFee))), null);
        r.section("Credit balance", "Head|#Opening|#Added|#Closing", List.of(
                List.of("IGST", Money.str(opening.igst()), Money.str(net.igst()), Money.str(credit[0])), List.of("CGST", Money.str(opening.cgst()), Money.str(net.cgst()), Money.str(credit[1])),
                List.of("SGST", Money.str(opening.sgst()), Money.str(net.sgst()), Money.str(credit[2]))), null);
        r.figure("Output tax", taxable.tax().add(zeroRated.tax())).figure("Credit used", off.total()).figure("Payable in cash", cashTax).figure("Interest and late fee", interestAmt.add(lateFee))
                .figure("Credit carried forward", credit[0].add(credit[1]).add(credit[2]));

        // checks
        Long imported = jdbc.queryForObject("select count(*) from gst_inward_docs where gst_registration_id = ? and period_end = ?", Long.class, s.gstRegistrationId(), s.to());
        if (imported == 0) r.warnings().add("GSTR-2B for this period is not imported, so purchases of this period get no credit");
        String filed1 = jdbc.queryForList("select data->'values'->>'taxable' from tax_filings where gst_registration_id=? and filing_type='GSTR1' and period_end=? and status in ('APPROVED','FILED') order by revision_no desc limit 1",
                String.class, s.gstRegistrationId(), s.to()).stream().findFirst().orElse(null);
        if (filed1 == null) r.warnings().add("GSTR-1 for this period is not approved yet");
        else if (new BigDecimal(filed1).compareTo(taxable.taxable().add(zeroRated.taxable()).add(nil)) != 0) r.warnings().add("Outward supplies differ from the approved GSTR-1 (Rs. " + filed1 + ")");
        if (opening == null || s.text("openingSource").isEmpty() && previous(s) == null && opening.tax().signum() == 0) {
            r.warnings().add("There is no earlier GSTR-3B in TaxPilot. Enter the opening credit from the electronic credit ledger if there is any.");
        }

        v.put("claimed", claimed);
        v.put("closing", Map.of("igst", Money.str(credit[0]), "cgst", Money.str(credit[1]), "sgst", Money.str(credit[2])));
        v.put("cash", Map.of("igst", Money.str(cash[0]), "cgst", Money.str(cash[1]), "sgst", Money.str(cash[2])));
        v.put("used", List.of(strs(off.used[0]), strs(off.used[1]), strs(off.used[2])));
        v.put("rcm", Map.of("igst", Money.str(rcm.igst()), "cgst", Money.str(rcm.cgst()), "sgst", Money.str(rcm.sgst())));
        v.put("interest", Money.str(interestAmt));
        v.put("lateFee", Money.str(lateFee));
        v.put("outward", Map.of("taxable", Money.str(taxable.taxable()), "nil", Money.str(nil), "zeroRated", Money.str(zeroRated.taxable()), "igst", Money.str(taxable.igst().add(zeroRated.igst())), "cgst", Money.str(taxable.cgst()), "sgst", Money.str(taxable.sgst())));
        v.put("itc", Map.of("igst", Money.str(net.igst()), "cgst", Money.str(net.cgst()), "sgst", Money.str(net.sgst())));
        return r.with(v);
    }

    record SetOff(BigDecimal[][] used) { // used[liability head][credit head]
        BigDecimal total() {
            BigDecimal t = Money.ZERO;
            for (BigDecimal[] row : used) for (BigDecimal v : row) t = t.add(v);
            return t;
        }
    }

    /** Reduces both arrays in place. Heads are IGST, CGST, SGST (s.49, 49A, 49B and rule 88A). */
    static SetOff setOff(BigDecimal[] owed, BigDecimal[] credit) {
        BigDecimal[][] used = new BigDecimal[3][3];
        for (BigDecimal[] row : used) java.util.Arrays.fill(row, Money.ZERO);
        use(owed, credit, used, 0, 0, null);
        // Remaining IGST credit goes first where the head's own credit falls short, so that less cash is needed.
        for (int h = 1; h < 3; h++) use(owed, credit, used, h, 0, owed[h].subtract(credit[h]).max(BigDecimal.ZERO));
        for (int h = 1; h < 3; h++) use(owed, credit, used, h, 0, null);
        for (int h = 1; h < 3; h++) use(owed, credit, used, h, h, null);
        for (int h = 1; h < 3; h++) use(owed, credit, used, 0, h, null);
        return new SetOff(used);
    }

    private static void use(BigDecimal[] owed, BigDecimal[] credit, BigDecimal[][] used, int head, int from, BigDecimal limit) {
        BigDecimal v = owed[head].min(credit[from]);
        if (limit != null) v = v.min(limit);
        owed[head] = owed[head].subtract(v);
        credit[from] = credit[from].subtract(v);
        used[head][from] = used[head][from].add(v);
    }

    private static List<String> strs(BigDecimal[] v) {
        return java.util.Arrays.stream(v).map(Money::str).toList();
    }

    private static List<String> row(String label, Tax t) {
        return List.of(label, Money.str(t.taxable()), Money.str(t.igst()), Money.str(t.cgst()), Money.str(t.sgst()));
    }

    private static List<String> itc(String label, Tax t) {
        return List.of(label, Money.str(t.igst()), Money.str(t.cgst()), Money.str(t.sgst()));
    }

    private static Tax heads(Scope s, String prefix) {
        return new Tax(Money.ZERO, s.amount(prefix + "Igst"), s.amount(prefix + "Cgst"), s.amount(prefix + "Sgst"));
    }

    /** Opening credit typed by the user wins; otherwise the closing balance of the previous approved GSTR-3B. */
    private Tax opening(Scope s) {
        boolean typed = !s.text("openingIgst").isEmpty() || !s.text("openingCgst").isEmpty() || !s.text("openingSgst").isEmpty();
        JsonNode prev = previous(s);
        if (typed || prev == null) return heads(s, "opening");
        return new Tax(Money.ZERO, new BigDecimal(prev.path("igst").asString()), new BigDecimal(prev.path("cgst").asString()), new BigDecimal(prev.path("sgst").asString()));
    }

    private JsonNode previous(Scope s) {
        return jdbc.queryForList("select data->'values'->'closing' from tax_filings where gst_registration_id=? and filing_type='GSTR3B' and period_end < ? and status in ('APPROVED','FILED') order by period_end desc, revision_no desc limit 1",
                String.class, s.gstRegistrationId(), s.from()).stream().findFirst().map(json::readTree).orElse(null);
    }

    private List<Purchase> purchases(Scope s) {
        return jdbc.query("""
                select i.id, i.supplier_invoice_number, i.invoice_date, p.name, i.reverse_charge, i.taxable_total, i.igst_total, i.cgst_total, i.sgst_total,
                  coalesce(d.eligibility,'ELIGIBLE') eligibility, d.reason, b.id is not null in2b, coalesce(b.ims_action,'NONE') ims, coalesce(b.itc_available,true) avail
                from invoices i join parties p on p.id = i.party_id left join itc_decisions d on d.invoice_id = i.id
                left join lateral (select * from gst_inward_docs x where x.invoice_id = i.id and x.match_status in ('MATCHED','MISMATCH') and x.period_end <= ?
                  order by x.period_end limit 1) b on true
                where i.gst_registration_id = ? and i.invoice_type = 'PURCHASE' and i.status = 'POSTED' and i.invoice_date <= ?
                  and i.igst_total + i.cgst_total + i.sgst_total > 0 and (d.claimed_filing_id is null or d.claimed_filing_id = ?)
                order by i.invoice_date, i.supplier_invoice_number""", (rs, n) -> new Purchase(rs.getObject("id", UUID.class), rs.getString("supplier_invoice_number"),
                rs.getObject("invoice_date", LocalDate.class), rs.getString("name"), rs.getBoolean("reverse_charge"), new Tax(rs.getBigDecimal("taxable_total"),
                rs.getBigDecimal("igst_total"), rs.getBigDecimal("cgst_total"), rs.getBigDecimal("sgst_total")), rs.getString("eligibility"), rs.getString("reason"),
                rs.getBoolean("in2b"), rs.getString("ims"), rs.getBoolean("avail")), s.to(), s.gstRegistrationId(), s.to(), s.filingId());
    }

    @Override
    public void onApproved(Scope s, JsonNode values) {
        for (JsonNode id : values.path("claimed")) {
            jdbc.update("""
                    insert into itc_decisions (invoice_id, organisation_id, client_id, claimed_filing_id) values (?::uuid,?,?,?)
                    on conflict (invoice_id) do update set claimed_filing_id = excluded.claimed_filing_id""", id.asString(), Organisations.current(), s.clientId(), s.filingId());
        }
    }

    @Override
    public void onReopened(Scope s) {
        jdbc.update("update itc_decisions set claimed_filing_id = null where claimed_filing_id = ?", s.filingId());
    }

    /** Prepares the draft journal that sets the credit used against output tax. It still needs normal approval. */
    @Override
    public void onFiled(Scope s, JsonNode values, LocalDate filedOn) {
        String[] out = {"2123", "2121", "2122"}, in = {"1143", "1141", "1142"};
        List<JournalLineRequest> lines = new ArrayList<>();
        for (int c = 0; c < 3; c++) {
            BigDecimal d = Money.ZERO, k = Money.ZERO;
            for (int o = 0; o < 3; o++) {
                d = d.add(new BigDecimal(values.path("used").path(c).path(o).asString("0")));
                k = k.add(new BigDecimal(values.path("used").path(o).path(c).asString("0")));
            }
            if (d.signum() > 0) lines.add(new JournalLineRequest(account(s.clientId(), out[c]), Money.str(d), null, "Output tax set off"));
            if (k.signum() > 0) lines.add(new JournalLineRequest(account(s.clientId(), in[c]), null, Money.str(k), "Input credit used"));
        }
        // Credit lost under rules 42 and 43 becomes a cost.
        Tax lost = CommonCredit.heads(values.path("commonCredit").path("total"));
        if (lost.tax().signum() > 0) {
            lines.add(new JournalLineRequest(account(s.clientId(), "5590"), Money.str(lost.tax()), null, "GST credit reversed under rules 42 and 43"));
            BigDecimal[] h = {lost.igst(), lost.cgst(), lost.sgst()};
            for (int c = 0; c < 3; c++) if (h[c].signum() > 0) lines.add(new JournalLineRequest(account(s.clientId(), in[c]), null, Money.str(h[c]), "Credit reversed under rules 42 and 43"));
        }
        if (lines.isEmpty()) return;
        journals.create(new JournalRequest(s.clientId(), s.to(), JournalEntry.Type.GENERAL, "GST credit set off against output tax, GSTR-3B for period ending " + s.to(),
                "GSTR3B-" + s.to(), lines, null), "gstr3b-" + s.filingId());
    }

    private UUID account(UUID clientId, String code) {
        return GstLedgers.account(jdbc, clientId, code);
    }
}
