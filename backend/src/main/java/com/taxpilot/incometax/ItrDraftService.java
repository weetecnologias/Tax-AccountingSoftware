package com.taxpilot.incometax;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.Client;
import com.taxpilot.clients.ClientRecordService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.validation.IndianStates;
import com.taxpilot.filings.FilingService;
import com.taxpilot.filings.FilingService.FilingDto;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Draft of ITR-1 or ITR-4 in the department's own file layout, with a list of what is still missing. It is not an upload
 * file: that needs a software ID issued by the department, and the method for its digest is not published.
 */
@Service
public class ItrDraftService {

    public record Draft(String form, String assessmentYear, boolean readyForUpload, List<String> missing, List<String> schemaProblems, List<String> emptyFields, Object file) {
    }

    private static final Map<String, String> TDS_SECTION = Map.of("INTEREST", "94A", "DIVIDEND", "194", "RENT", "4-IB", "PROFESSIONAL", "94J-B", "CONTRACT", "94C", "COMMISSION", "4H");

    private final JdbcTemplate jdbc;
    private final FilingService filings;
    private final ClientService clients;
    private final ClientRecordService records;
    private final AuditService audit;
    private final JsonMapper json;
    private final String softwareId;

    public ItrDraftService(JdbcTemplate jdbc, FilingService filings, ClientService clients, ClientRecordService records, AuditService audit, JsonMapper json, @Value("${taxpilot.itr.software-id:}") String softwareId) {
        this.jdbc = jdbc;
        this.filings = filings;
        this.clients = clients;
        this.records = records;
        this.audit = audit;
        this.json = json;
        this.softwareId = softwareId;
    }

    @Transactional
    public Draft draft(UUID filingId) {
        FilingDto f = filings.get(filingId);
        JsonNode v = f.data().path("values"), d = v.path("itr"), in = json.valueToTree(f.inputs());
        String form = v.path("form").asString("");
        int ay = f.periodEnd().getYear();
        if (!f.type().equals("INCOME_TAX") || d.isMissingNode()) throw ApiException.conflict("NO_DRAFT", "A draft file is prepared for ITR-1 and ITR-4 only");
        ItrSchema schema = ItrSchema.load(json, form, ay);
        if (schema == null) throw ApiException.conflict("NO_SCHEMA", "The department's file layout for assessment year " + ay + "-" + (ay + 1) % 100 + " is not in TaxPilot yet");
        List<String> missing = new ArrayList<>();
        Map<String, Object> file = new Builder(schema, form, ay, clients.find(f.clientId()), d, in, missing).build();
        Map<Boolean, List<String>> found = schema.check(json.valueToTree(file)).stream().collect(Collectors.partitioningBy(p -> p.endsWith(": missing")));
        audit.record("ITR_DRAFT_VIEWED", "TAX_FILING", filingId, f.clientId(), Map.of("form", form));
        return new Draft(form, ay + "-" + (ay + 1) % 100, false, missing, found.get(false), found.get(true).stream().map(p -> p.replace(": missing", "")).toList(), file);
    }

    private final class Builder {
        final ItrSchema schema;
        final String form;
        final int ay;
        final Client client;
        final JsonNode d;
        final JsonNode in;
        final List<String> missing;
        final boolean four;

        Builder(ItrSchema schema, String form, int ay, Client client, JsonNode d, JsonNode in, List<String> missing) {
            this.schema = schema;
            this.form = form;
            this.ay = ay;
            this.client = client;
            this.d = d;
            this.in = in;
            this.missing = missing;
            this.four = form.equals("ITR-4");
        }

        Map<String, Object> build() {
            boolean old = d.path("regime").asString().equals("OLD");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("CreationInfo", map("SWVersionNo", "1.0", "SWCreatedBy", need(softwareId, "Software ID issued by the Income Tax Department"), "JSONCreatedBy", softwareId.isBlank() ? null : softwareId, "JSONCreationDate", LocalDate.now().toString(),
                    "IntermediaryCity", need(text("verifyPlace"), "Place of signing"), "Digest", "-"));
            r.put(four ? "Form_ITR4" : "Form_ITR1", map("FormName", form, "Description", four ? "For presumptive income from business and profession" : "For individuals having income from salary, house property and other sources", "AssessmentYear", String.valueOf(ay),
                    "SchemaVer", "Ver1.0", "FormVer", "Ver1.0"));
            String pan = clients.revealPan(client.getId()), name = client.getLegalName() == null || client.getLegalName().isBlank() ? client.getDisplayName() : client.getLegalName();
            r.put("PersonalInfo", personal(pan, name));
            LocalDate due = LocalDate.of(ay, four ? 8 : 7, 31);
            Map<String, Object> status = map("ReturnFileSec", d.path("onTime").asString().equals("true") ? 11 : 12, "AsseseeRepFlg", "N", "ItrFilingDueDate", due.toString());
            if (!four) status.put("OptOutNewTaxRegime", old ? "Y" : "N");
            else {
                status.put("Form10IEAEarlierAYOldRegime", "N");
                if (old) missing.add("Details of Form 10-IEA, which is needed for the old regime");
            }
            r.put("FilingStatus", status);
            r.put(four ? "IncomeDeductions" : "ITR1_IncomeDeductions", income(old));
            r.put(four ? "TaxComputation" : "ITR1_TaxComputation", tax());
            BigDecimal self = val("self"), adv = val("advance"), tds = val("tds"), balance = val("balance");
            r.put("TaxPaid", map("TaxesPaid", map("AdvanceTax", whole(adv), "TDS", whole(tds), "TCS", 0L, "SelfAssessmentTax", whole(self), "TotalTaxesPaid", whole(adv) + whole(tds) + whole(self)), "BalTaxPayable", whole(balance.max(BigDecimal.ZERO))));
            r.put("Refund", map("RefundDue", whole(balance.negate().max(BigDecimal.ZERO)), "BankAccountDtls", banks()));
            if (four) r.put("ScheduleBP", business());
            if (val("LTCG_EQUITY").signum() > 0) missing.add("Sale value and cost of the listed shares sold");
            deducted(r);
            payments(r);
            r.put("Verification", map("Declaration", map("AssesseeVerName", name, "FatherName", need(text("fatherName"), "Father's name"), "AssesseeVerPAN", pan), "Capacity", "S", "Place", blank(text("verifyPlace"))));
            return map("ITR", map(four ? "ITR4" : "ITR1", r));
        }

        private Map<String, Object> personal(String pan, String name) {
            String[] parts = name.trim().split("\\s+");
            boolean person = client.getEntityType() == com.taxpilot.clients.EntityType.INDIVIDUAL || client.getEntityType() == com.taxpilot.clients.EntityType.PROPRIETORSHIP;
            Map<String, Object> n = !person || parts.length == 1 ? map("SurNameOrOrgName", name) : map("FirstName", parts[0], "MiddleName", parts.length > 2 ? String.join(" ", List.of(parts).subList(1, parts.length - 1)) : null, "SurNameOrOrgName", parts[parts.length - 1]);
            Map<String, Object> a = jdbc.queryForList("select line1, line2, city, state_code, pincode from client_addresses where client_id = ? order by created_at limit 1", client.getId()).stream().findFirst().orElse(null);
            if (a == null) missing.add("Address");
            String digits = client.getPhone() == null ? "" : client.getPhone().replaceAll("\\D", "");
            String mobile = digits.length() > 10 ? digits.substring(digits.length() - 10) : digits;
            Map<String, Object> address = map("CountryCode", "91", "CountryCodeMobile", 91L, "MobileNo", need(mobile, "Mobile number") == null ? null : Long.parseLong(mobile), "EmailAddress", need(client.getEmail(), "Email"));
            if (a != null) {
                address.putAll(map("ResidenceNo", cut(a.get("line1"), 50), "LocalityOrArea", need(cut(a.get("line2"), 50), "Second line of the address (area)"), "CityOrTownOrDistrict", cut(a.get("city"), 50), "StateCode", state((String) a.get("state_code")),
                        "PinCode", Long.parseLong((String) a.get("pincode"))));
            }
            Map<String, Object> p = map("AssesseeName", n, "PAN", pan, "Address", address, "SecondaryAdd", "N", "DOB", client.getDateOfIncorporation() == null ? need("", "Date of birth") : client.getDateOfIncorporation().toString(),
                    "EmployerCategory", whole(amount("salary")) == 0 ? "NA" : need(text("employerCategory"), "Kind of employer"));
            if (four) p.put("Status", switch (client.getEntityType()) {
                case HUF -> "H";
                case PARTNERSHIP_FIRM -> "F";
                default -> "I";
            });
            return p;
        }

        /** The department has its own state codes; they are read from its schema. */
        private String state(String gst) {
            if ("26".equals(gst)) return "07";
            String wanted = key(IndianStates.name(gst));
            for (String part : schema.field("ITR", four ? "ITR4" : "ITR1", "PersonalInfo", "Address", "StateCode").path("description").asString("").split(";")) {
                int dash = part.indexOf('-');
                if (dash > 0 && key(part.substring(dash + 1)).equals(wanted)) return part.substring(0, dash).trim();
            }
            return need("", "State code of the address");
        }

        private Map<String, Object> income(boolean old) {
            BigDecimal salary = amount("salary"), exempt = old ? amount("exemptAllowances") : BigDecimal.ZERO, professional = old ? amount("professionalTax") : BigDecimal.ZERO, standard = val("standardDeduction");
            Map<String, Object> m = new LinkedHashMap<>();
            if (four) m.put("IncomeFromBusinessProf", whole(val("BUSINESS")));
            m.putAll(map("GrossSalary", whole(salary), "Salary", whole(salary), "NetSalary", whole(salary.subtract(exempt).max(BigDecimal.ZERO)), "DeductionUs16", whole(standard.add(professional)), "DeductionUs16ia", whole(standard), "ProfessionalTaxUs16iii", whole(professional),
                    "IncomeFromSal", whole(val("SALARY")), "TotalIncomeChargeableUnHP", whole(val("HOUSE")), "IncomeOthSrc", whole(val("OTHER"))));
            if (exempt.signum() > 0) missing.add("Split of exempt allowances by section 10 clause");
            if (amount("rentReceived").signum() > 0 || old && amount("homeLoanInterest").signum() > 0) missing.add("Address, owner and tenant of the house property");
            List<Object> other = new ArrayList<>();
            for (String[] x : new String[][]{{"savingsInterest", "SAV"}, {"otherInterest", "IFD"}, {"dividend", "DIV"}, {"otherIncome", "OTH"}}) {
                if (amount(x[0]).signum() > 0) other.add(map("OthSrcNatureDesc", x[1], "OthSrcOthNatOfInc", x[1].equals("OTH") ? "Other income" : null, "OthSrcOthAmount", whole(amount(x[0]))));
            }
            if (!other.isEmpty()) m.put("OthersInc", map("OthersIncDtlsOthSrc", other));
            if (amount("dividend").signum() > 0) missing.add("Dividend received in each quarter");
            BigDecimal ded = val("deductions"), total = val("total"), long112 = val("LTCG_EQUITY");
            BigDecimal gross = val("SALARY").add(val("HOUSE")).add(val("BUSINESS")).add(val("OTHER"));
            m.putAll(map("GrossTotIncome", whole(gross), "GrossTotIncomeIncLTCG112A", whole(gross.add(long112)), "UsrDeductUndChapVIA", deductions(old, false, ded), "DeductUndChapVIA", deductions(old, true, ded), "TotalIncome", whole(total)));
            return m;
        }

        private Map<String, Object> deductions(boolean old, boolean limited, BigDecimal allowed) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : new String[]{"80C", "80CCC", "80CCDEmployeeOrSE", "80CCD1B", "80CCDEmployer", "80D", "80DD", "80DDB", "80E", "80EE", "80EEA", "80EEB", "80G", "80GG", "80GGA", "80GGC", "80U", "80TTA", "80TTB"}) {
                if (schema.field("ITR", four ? "ITR4" : "ITR1", four ? "IncomeDeductions" : "ITR1_IncomeDeductions", limited ? "DeductUndChapVIA" : "UsrDeductUndChapVIA", "Section" + k).isObject()) m.put("Section" + k, 0L);
            }
            m.put("Section80CCDEmployer", whole(amount("employerNps")));
            BigDecimal known = amount("employerNps");
            if (old) {
                boolean senior = !text("age").isEmpty();
                BigDecimal health = amount("d80D").add(amount("d80DParents")), savings = senior ? amount("savingsInterest").add(amount("otherInterest")) : amount("savingsInterest");
                Map<String, BigDecimal> given = Map.of("Section80C", amount("d80C"), "Section80CCD1B", amount("d80CCD1B"), "Section80D", health, senior ? "Section80TTB" : "Section80TTA", savings);
                for (var e : given.entrySet()) {
                    JsonNode max = schema.field("ITR", four ? "ITR4" : "ITR1", four ? "IncomeDeductions" : "ITR1_IncomeDeductions", "DeductUndChapVIA", e.getKey()).path("maximum");
                    BigDecimal v = limited ? e.getValue().min(max.decimalValue()) : e.getValue();
                    m.put(e.getKey(), whole(v));
                    known = known.add(v);
                }
                if (limited) {
                    if (amount("d80C").signum() > 0 || health.signum() > 0) missing.add("Policy, payment and account details for 80C and 80D");
                    if (known.compareTo(allowed) != 0) missing.add("Split of deductions by section: Rs. " + allowed.toPlainString() + " was allowed and Rs. " + known.toPlainString() + " is placed");
                }
            }
            m.put("AnyOthSec80CCH", 0L);
            m.put("TotalChapVIADeductions", whole(limited ? allowed : known));
            return m;
        }

        private Map<String, Object> tax() {
            long on = whole(val("normal").add(val("special"))), rebate = whole(val("rebate")), cess = whole(val("cess")), after = on - rebate, gross = after + cess;
            long a = whole(val("i234a")), b = whole(val("i234b")), c = whole(val("i234c")), fee = whole(val("fee"));
            if (val("surcharge").signum() > 0) missing.add("Surcharge: this form cannot carry it, so check which return applies");
            Map<String, Object> m = map("TotalTaxPayable", on, "Rebate87A", rebate, "TaxPayableOnRebate", after, "EducationCess", cess, "GrossTaxLiability", gross, "Section89", 0L, "NetTaxLiability", gross, "TotalIntrstPay", a + b + c + fee,
                    "IntrstPay", map("IntrstPayUs234A", a, "IntrstPayUs234B", b, "IntrstPayUs234C", c, "LateFilingFee234F", fee), "TotTaxPlusIntrstPay", gross + a + b + c + fee);
            if (!schema.field("ITR", four ? "ITR4" : "ITR1", four ? "TaxComputation" : "ITR1_TaxComputation", "TotalIntrstPay").isObject()) m.remove("TotalIntrstPay");
            return m;
        }

        private Map<String, Object> banks() {
            List<Object> list = new ArrayList<>();
            for (var b : jdbc.queryForList("select id, bank_name, ifsc, account_type from bank_accounts where client_id = ? and active order by created_at", client.getId())) {
                String type = switch ((String) b.get("account_type")) {
                    case "SAVINGS" -> "SB";
                    case "CURRENT" -> "CA";
                    case "OD", "CC" -> (String) b.get("account_type");
                    default -> null;
                };
                if (type != null) list.add(map("IFSCCode", b.get("ifsc"), "BankName", b.get("bank_name"), "BankAccountNo", records.revealBankAccount(client.getId(), (UUID) b.get("id")), "AccountType", type, "UseForRefund", list.isEmpty() ? "true" : "false"));
            }
            if (list.isEmpty()) missing.add("Bank account for the refund");
            return map("AddtnlBankDetails", list);
        }

        private Map<String, Object> business() {
            boolean profession = text("presumptiveSection").equals("44ADA");
            BigDecimal bank = amount("turnoverBank"), cash = amount("turnoverCash"), income = amount("presumptiveIncome");
            String code = need(text("businessCode"), "Business code from the department's list"), name = need(text("businessName"), "Name of the business");
            if (bank.add(cash).signum() == 0) missing.add("Turnover through banks and in cash");
            if (text("presumptiveSection").isEmpty()) missing.add("Section used for presumptive income (44AD or 44ADA)");
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Object> nature = map("NameOfBusiness", name, profession ? "CodeADA" : "CodeAD", code);
            if (profession) {
                m.put("NatOfBus44ADA", List.of(nature));
                m.put("PersumptiveInc44ADA", map("GrsReceipt", whole(bank.add(cash)), "GrsTrnOverBank44ADA", whole(bank), "GrsTotalTrnOverInCash44ADA", whole(cash), "TotPersumptiveInc44ADA", whole(income)));
            } else {
                m.put("NatOfBus44AD", List.of(nature));
                m.put("PersumptiveInc44AD", map("GrsTotalTrnOver", whole(bank.add(cash)), "GrsTrnOverBank", whole(bank), "GrsTotalTrnOverInCash", whole(cash), "TotPersumptiveInc44AD", whole(income)));
            }
            m.put("PersumptiveInc44AE", map("TotPersumInc44AE", 0L, "TotalPersumptiveInc", whole(income), "IncChargeableUnderBus", whole(val("BUSINESS"))));
            missing.add("Balances of the business at the year end (debtors, creditors, stock, cash)");
            return m;
        }

        private void deducted(Map<String, Object> r) {
            List<Object> salary = new ArrayList<>(), other = new ArrayList<>();
            long salaryTds = 0, otherTds = 0;
            for (var l : jdbc.queryForList("select source, category, payer, payer_tan, amount, tax_deducted from tax_statement_lines where client_id = ? and start_year = ? and accepted and source <> 'AIS' and tax_deducted > 0 "
                    + "and (source = '26AS' or not exists (select 1 from tax_statement_lines x where x.client_id = tax_statement_lines.client_id and x.start_year = tax_statement_lines.start_year and x.accepted and x.source = '26AS')) order by payer", client.getId(), ay - 1)) {
                long t = whole((BigDecimal) l.get("tax_deducted")), paid = whole((BigDecimal) l.get("amount"));
                Map<String, Object> who = map("TAN", need((String) l.get("payer_tan"), "TAN of " + l.get("payer")), "EmployerOrDeductorOrCollecterName", cut(l.get("payer"), 125));
                if (l.get("category").equals("SALARY")) {
                    salary.add(map("EmployerOrDeductorOrCollectDetl", who, "IncChrgSal", paid, "TotalTDSSal", t));
                    salaryTds += t;
                } else {
                    other.add(map("EmployerOrDeductorOrCollectDetl", who, "TDSSection", need(TDS_SECTION.get(l.get("category")), "TDS section for " + l.get("payer")), "AmtForTaxDeduct", paid, "DeductedYr", String.valueOf(ay - 1), "TotTDSOnAmtPaid", t, "ClaimOutOfTotTDSOnAmtPaid", t));
                    otherTds += t;
                }
            }
            if (!salary.isEmpty()) r.put("TDSonSalaries", map("TDSonSalary", salary, "TotalTDSonSalaries", salaryTds));
            if (!other.isEmpty()) r.put("TDSonOthThanSals", map("TDSonOthThanSal", other, "TotalTDSonOthThanSals", otherTds));
            if (salaryTds + otherTds != whole(val("tds"))) missing.add("Deductor details for the TDS claimed: the statement lines add up to Rs. " + (salaryTds + otherTds));
        }

        private void payments(Map<String, Object> r) {
            List<Object> list = new ArrayList<>();
            long total = 0;
            for (var c : jdbc.queryForList("select bsr_code, paid_on, reference_no, coalesce((heads->>'ADVANCE_TAX')::numeric,0) + coalesce((heads->>'SELF_ASSESSMENT')::numeric,0) amount from tax_challans where client_id = ? and tax = 'INCOME_TAX' and period_end = ? order by paid_on",
                    client.getId(), LocalDate.of(ay, 3, 31))) {
                String serial = String.valueOf(c.get("reference_no")).replaceAll("\\D", "");
                long amount = whole((BigDecimal) c.get("amount"));
                if (amount == 0) continue;
                list.add(map("BSRCode", need((String) c.get("bsr_code"), "BSR code of the challan paid on " + c.get("paid_on")), "DateDep", c.get("paid_on").toString(),
                        "SrlNoOfChaln", serial.isEmpty() || serial.length() > 5 ? longNeed("Challan serial number (up to 5 digits) for " + c.get("paid_on")) : Long.valueOf(serial), "Amt", amount));
                total += amount;
            }
            if (!list.isEmpty()) r.put(four ? "ScheduleIT" : "TaxPayments", map("TaxPayment", list, "TotalTaxPayments", total));
        }

        private Long longNeed(String what) {
            missing.add(what);
            return null;
        }

        private String need(String v, String what) {
            if (v != null && !v.isBlank()) return v;
            if (!missing.contains(what)) missing.add(what);
            return null;
        }

        private String text(String field) {
            return in.path(field).asString("").trim();
        }

        private BigDecimal amount(String field) {
            String t = text(field).replace(",", "");
            return t.isEmpty() ? BigDecimal.ZERO : new BigDecimal(t);
        }

        private BigDecimal val(String field) {
            return new BigDecimal(d.path(field).asString("0"));
        }
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
    }

    private static String blank(String v) {
        return v.isBlank() ? null : v;
    }

    private static String cut(Object v, int max) {
        return v == null ? null : v.toString().substring(0, Math.min(max, v.toString().length()));
    }

    private static long whole(BigDecimal v) {
        return v.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    /** Leaves out empty values, so that nothing unknown is filled in. */
    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) if (pairs[i + 1] != null) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    @RestController
    @RequestMapping("/api/v1/returns/{id}/itr-draft")
    static class Controller {
        private final ItrDraftService service;

        Controller(ItrDraftService service) {
            this.service = service;
        }

        @PostMapping
        @PreAuthorize("hasAuthority('TAX_WRITE') and hasAuthority('CLIENT_PII_READ')")
        Draft draft(@PathVariable UUID id) {
            return service.draft(id);
        }
    }
}
