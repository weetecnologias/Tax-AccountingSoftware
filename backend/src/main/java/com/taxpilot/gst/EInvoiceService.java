package com.taxpilot.gst;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.filings.FilingService;
import com.taxpilot.rules.RuleService;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.json.JsonMapper;

/** Upload files for the e-invoice (schema INV-01 v1.1) and e-way bill portals. The IRN and e-way bill number come only from those portals. */
@Service
public class EInvoiceService {

    private static final Pattern PIN = Pattern.compile("(?<![0-9])[1-9][0-9]{5}(?![0-9])");
    private static final DateTimeFormatter SLASH = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    public record PortalStatus(UUID invoiceId, boolean einvoiceExpected, boolean ewayExpected, List<String> problems, List<String> notes, String irn, String ackNo, LocalDate ackDate,
                               String ewayBillNo, LocalDate ewayValidUntil) {
    }

    public record PortalRefs(@jakarta.validation.constraints.Pattern(regexp = "^$|^[0-9a-f]{64}$", message = "An IRN has 64 characters (0-9, a-f)") String irn, @Size(max = 30) String ackNo,
                             LocalDate ackDate, @jakarta.validation.constraints.Pattern(regexp = "^$|^[0-9]{12}$", message = "An e-way bill number has 12 digits") String ewayBillNo, LocalDate ewayValidUntil) {
    }

    public record Transport(String vehicleNo, String transporterId, Integer distanceKm) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final RuleService rules;
    private final AuditService audit;

    public EInvoiceService(JdbcTemplate jdbc, JsonMapper json, RuleService rules, AuditService audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.rules = rules;
        this.audit = audit;
    }

    private Map<String, Object> load(UUID id) {
        return jdbc.queryForList("""
                select i.*, p.name buyer, p.gstin bgstin, p.address baddr, p.state_code bstate, g.gstin sgstin, g.principal_place saddr, g.state_code sstate, coalesce(g.trade_name, c.legal_name) seller, c.legal_name,
                  o.invoice_number ono, o.invoice_date odt, t.previous_turnover, r.irn, r.ack_no, r.ack_date, r.eway_bill_no, r.eway_valid_until
                from invoices i join parties p on p.id=i.party_id join clients c on c.id=i.client_id left join gst_registrations g on g.id=i.gst_registration_id left join invoices o on o.id=i.original_invoice_id
                left join client_tax_profiles t on t.client_id=i.client_id left join invoice_portal_refs r on r.invoice_id=i.id where i.id=?""", id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Invoice"));
    }

    @Transactional(readOnly = true)
    public PortalStatus status(UUID id) {
        Map<String, Object> i = load(id);
        LocalDate date = ((java.sql.Date) i.get("invoice_date")).toLocalDate();
        var limits = rules.resolve("GST.LIMITS", date);
        BigDecimal turnover = (BigDecimal) i.get("previous_turnover");
        boolean outward = List.of("SALES", "CREDIT_NOTE").contains(i.get("invoice_type"));
        List<String> problems = new ArrayList<>(), notes = new ArrayList<>();
        if (!outward || !"POSTED".equals(i.get("status"))) problems.add("Only posted sales invoices and credit notes can be exported");
        if (i.get("sgstin") == null) problems.add("The invoice has no GSTIN of the seller");
        if (pin((String) i.get("saddr")) == null) problems.add("Add the principal place with its PIN code to the client's GST registration");
        boolean export = "96".equals(i.get("place_of_supply"));
        if (export && i.get("baddr") == null) problems.add("Add the customer's address");
        if (!export && pin((String) i.get("baddr")) == null) problems.add("Add the customer's address with its PIN code");
        long noHsn = jdbc.queryForObject("select count(*) from invoice_lines where invoice_id=? and hsn_sac is null", Long.class, id);
        if (noHsn > 0) problems.add(noHsn + " line(s) have no HSN / SAC");
        if (i.get("bgstin") == null && !export) notes.add("E-invoices are for registered customers; this customer has no GSTIN");
        if (turnover == null) notes.add("Record the previous year's turnover in the tax profile to know whether e-invoicing applies");
        boolean goods = jdbc.queryForObject("select count(*) from invoice_lines where invoice_id=? and hsn_sac not like '99%'", Long.class, id) > 0;
        return new PortalStatus(id, outward && (i.get("bgstin") != null || export) && turnover != null && turnover.compareTo(limits.num("einvoiceTurnover")) > 0,
                outward && goods && ((BigDecimal) i.get("grand_total")).compareTo(limits.num("ewayBillValue")) > 0, problems, notes, (String) i.get("irn"), (String) i.get("ack_no"),
                date(i.get("ack_date")), (String) i.get("eway_bill_no"), date(i.get("eway_valid_until")));
    }

    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> file(UUID id, String kind, Transport t) {
        PortalStatus st = status(id);
        if (!st.problems().isEmpty()) throw ApiException.conflict("INCOMPLETE", String.join("; ", st.problems()));
        Map<String, Object> i = load(id);
        boolean eway = "EWAY".equals(kind);
        if (!eway && i.get("bgstin") == null && !"96".equals(i.get("place_of_supply"))) throw ApiException.conflict("NOT_REGISTERED", "E-invoices need a customer GSTIN");
        if (eway && (t.distanceKm() == null || t.distanceKm() < 1 || t.distanceKm() > 4000)) throw ApiException.field("distanceKm", "Enter the distance in kilometres (1 to 4000)");
        String vehicle = t.vehicleNo() == null ? "" : t.vehicleNo().toUpperCase().replaceAll("[^A-Z0-9]", "");
        if (eway && vehicle.isBlank() && (t.transporterId() == null || t.transporterId().isBlank())) throw ApiException.field("vehicleNo", "Enter the vehicle number or the transporter ID");
        List<Map<String, Object>> lines = jdbc.queryForList("select * from invoice_lines where invoice_id=? order by line_no", id);
        byte[] data = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(eway ? ewayBill(i, lines, vehicle, t) : List.of(einvoice(i, lines)));
        return FilingService.file((eway ? "eway-" : "einvoice-") + i.get("invoice_number") + ".json", "application/json", data);
    }

    private static Map<String, Object> einvoice(Map<String, Object> i, List<Map<String, Object>> lines) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("Version", "1.1");
        m.put("TranDtls", Map.of("TaxSch", "GST", "SupTyp", switch ((String) i.get("gst_treatment")) {
            case "EXPORT_WITH_TAX" -> "EXPWP";
            case "EXPORT_LUT" -> "EXPWOP";
            case "SEZ_WITH_TAX" -> "SEZWP";
            case "SEZ_LUT" -> "SEZWOP";
            case "DEEMED_EXPORT" -> "DEXP";
            default -> "B2B";
        }, "RegRev", "N", "IgstOnIntra", "N"));
        m.put("DocDtls", Map.of("Typ", "SALES".equals(i.get("invoice_type")) ? "INV" : "CRN", "No", i.get("invoice_number"), "Dt", date(i.get("invoice_date")).format(SLASH)));
        m.put("SellerDtls", party(i, "sgstin", "legal_name", "saddr", "sstate"));
        Map<String, Object> buyer = party(i, "bgstin", "buyer", "baddr", "bstate");
        buyer.put("Pos", i.get("place_of_supply"));
        if ("96".equals(i.get("place_of_supply"))) {
            buyer.put("Gstin", "URP");
            buyer.put("Pin", 999999);
            buyer.put("Stcd", "96");
        }
        m.put("BuyerDtls", buyer);
        if (i.get("shipping_bill_no") != null) m.put("ExpDtls", Map.of("ShipBNo", i.get("shipping_bill_no"), "ShipBDt", date(i.get("shipping_bill_date")).format(SLASH), "Port", i.get("port_code")));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            String hsn = (String) l.get("hsn_sac");
            boolean service = hsn.startsWith("99");
            BigDecimal taxable = (BigDecimal) l.get("taxable_value"), ig = (BigDecimal) l.get("igst"), cg = (BigDecimal) l.get("cgst"), sg = (BigDecimal) l.get("sgst");
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("SlNo", String.valueOf(l.get("line_no")));
            x.put("PrdDesc", l.get("description"));
            x.put("IsServc", service ? "Y" : "N");
            x.put("HsnCd", hsn);
            x.put("Qty", l.get("quantity"));
            x.put("Unit", "OTH");
            x.put("UnitPrice", l.get("unit_price"));
            x.put("TotAmt", taxable);
            x.put("AssAmt", taxable);
            x.put("GstRt", l.get("gst_rate"));
            x.put("IgstAmt", ig);
            x.put("CgstAmt", cg);
            x.put("SgstAmt", sg);
            x.put("TotItemVal", taxable.add(ig).add(cg).add(sg));
            items.add(x);
        }
        m.put("ItemList", items);
        BigDecimal sum = ((BigDecimal) i.get("taxable_total")).add((BigDecimal) i.get("igst_total")).add((BigDecimal) i.get("cgst_total")).add((BigDecimal) i.get("sgst_total"));
        m.put("ValDtls", Map.of("AssVal", i.get("taxable_total"), "IgstVal", i.get("igst_total"), "CgstVal", i.get("cgst_total"), "SgstVal", i.get("sgst_total"),
                "RndOffAmt", ((BigDecimal) i.get("grand_total")).subtract(sum), "TotInvVal", i.get("grand_total")));
        if (i.get("ono") != null) m.put("RefDtls", Map.of("PrecDocDtls", List.of(Map.of("InvNo", i.get("ono"), "InvDt", date(i.get("odt")).format(SLASH)))));
        return m;
    }

    private static Map<String, Object> party(Map<String, Object> i, String gstin, String name, String address, String state) {
        Map<String, Object> m = new LinkedHashMap<>();
        String a = ((String) i.get(address)).replaceAll("\\s+", " ").trim();
        String[] parts = a.split(",");
        m.put("Gstin", i.get(gstin));
        m.put("LglNm", i.get(name));
        m.put("Addr1", a.length() > 100 ? a.substring(0, 100) : a);
        m.put("Loc", parts.length > 1 ? parts[parts.length - 2].trim() : parts[0].trim());
        m.put("Pin", pin(a));
        m.put("Stcd", i.get(state));
        return m;
    }

    private static Map<String, Object> ewayBill(Map<String, Object> i, List<Map<String, Object>> lines, String vehicle, Transport t) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("userGstin", i.get("sgstin"));
        b.put("supplyType", "O");
        boolean export = "96".equals(i.get("place_of_supply"));
        b.put("subSupplyType", export ? 3 : 1);
        b.put("docType", "INV");
        b.put("docNo", i.get("invoice_number"));
        b.put("docDate", date(i.get("invoice_date")).format(SLASH));
        b.put("transType", 1);
        b.put("fromGstin", i.get("sgstin"));
        b.put("fromTrdName", i.get("seller"));
        b.put("fromAddr1", i.get("saddr"));
        b.put("fromPincode", pin((String) i.get("saddr")));
        b.put("fromStateCode", Integer.valueOf((String) i.get("sstate")));
        b.put("actualFromStateCode", Integer.valueOf((String) i.get("sstate")));
        b.put("toGstin", i.get("bgstin") == null ? "URP" : i.get("bgstin"));
        b.put("toTrdName", i.get("buyer"));
        b.put("toAddr1", i.get("baddr"));
        b.put("toPincode", export ? 999999 : pin((String) i.get("baddr")));
        b.put("toStateCode", Integer.valueOf((String) i.get("place_of_supply")));
        b.put("actualToStateCode", Integer.valueOf((String) (i.get("bstate") == null ? i.get("place_of_supply") : i.get("bstate"))));
        b.put("totalValue", i.get("taxable_total"));
        b.put("cgstValue", i.get("cgst_total"));
        b.put("sgstValue", i.get("sgst_total"));
        b.put("igstValue", i.get("igst_total"));
        b.put("cessValue", 0);
        b.put("totInvValue", i.get("grand_total"));
        b.put("transDistance", t.distanceKm());
        b.put("transporterId", t.transporterId() == null ? "" : t.transporterId().trim());
        if (!vehicle.isBlank()) {
            b.put("transMode", 1);
            b.put("vehicleNo", vehicle);
            b.put("vehicleType", "R");
        }
        b.put("itemList", lines.stream().map(l -> {
            Map<String, Object> x = new LinkedHashMap<>();
            boolean inter = ((BigDecimal) l.get("igst")).signum() > 0;
            BigDecimal rate = (BigDecimal) l.get("gst_rate"), half = rate.divide(new BigDecimal("2"));
            x.put("itemNo", l.get("line_no"));
            x.put("productName", l.get("description"));
            x.put("hsnCode", Integer.valueOf((String) l.get("hsn_sac")));
            x.put("quantity", l.get("quantity"));
            x.put("qtyUnit", "OTH");
            x.put("taxableAmount", l.get("taxable_value"));
            x.put("sgstRate", inter ? 0 : half);
            x.put("cgstRate", inter ? 0 : half);
            x.put("igstRate", inter ? rate : 0);
            x.put("cessRate", 0);
            return x;
        }).toList());
        return Map.of("version", "1.0.0621", "billLists", List.of(b));
    }

    @Transactional
    public PortalStatus save(UUID id, PortalRefs r) {
        PortalStatus st = status(id);
        if (!st.problems().isEmpty() && st.problems().getFirst().startsWith("Only posted")) throw ApiException.conflict("NOT_POSTED", st.problems().getFirst());
        String irn = blank(r.irn()), eway = blank(r.ewayBillNo());
        if (st.irn() != null && !st.irn().equals(irn)) throw ApiException.conflict("IRN_FIXED", "The IRN is already recorded and cannot be changed");
        jdbc.update("""
                insert into invoice_portal_refs (invoice_id, organisation_id, irn, ack_no, ack_date, eway_bill_no, eway_valid_until, updated_by) values (?,?,?,?,?,?,?,?)
                on conflict (invoice_id) do update set irn=excluded.irn, ack_no=excluded.ack_no, ack_date=excluded.ack_date, eway_bill_no=excluded.eway_bill_no,
                  eway_valid_until=excluded.eway_valid_until, updated_by=excluded.updated_by, updated_at=now()""", id, Organisations.current(), irn, blank(r.ackNo()), r.ackDate(), eway, r.ewayValidUntil(), CurrentUser.require().id());
        audit.record("INVOICE_PORTAL_NUMBERS", "INVOICE", id, (UUID) load(id).get("client_id"), Map.of("irn", String.valueOf(irn), "ewayBill", String.valueOf(eway)));
        return status(id);
    }

    private static Integer pin(String address) {
        if (address == null) return null;
        Matcher m = PIN.matcher(address);
        Integer last = null;
        while (m.find()) last = Integer.valueOf(m.group());
        return last;
    }

    private static LocalDate date(Object o) {
        return o == null ? null : ((java.sql.Date) o).toLocalDate();
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @RestController
    @RequestMapping("/api/v1/invoices/{id}/portal")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        private final EInvoiceService service;

        public Controller(EInvoiceService service) {
            this.service = service;
        }

        @GetMapping
        public PortalStatus status(@PathVariable UUID id) {
            return service.status(id);
        }

        @GetMapping("/file")
        public ResponseEntity<byte[]> file(@PathVariable UUID id, @RequestParam String kind, @RequestParam(required = false) String vehicleNo, @RequestParam(required = false) String transporterId,
                                           @RequestParam(required = false) Integer distanceKm) {
            return service.file(id, kind, new Transport(vehicleNo, transporterId, distanceKm));
        }

        @PutMapping
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public PortalStatus save(@PathVariable UUID id, @Valid @RequestBody PortalRefs r) {
            return service.save(id, r);
        }
    }
}
