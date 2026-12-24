package com.taxpilot.invoicing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.taxpilot.banking.BankStatementParser;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.validation.IndianIds;
import com.taxpilot.documents.FileTypeDetector;
import com.taxpilot.documents.TextReader;

/** Reads the main figures of a supplier's bill so a person can check them and save the draft. Nothing is saved here. */
@Service
public class BillReader {

    /** Fields that could not be read are null. {@code gstRate} is worked out from the tax and the taxable value. */
    public record Bill(String supplierGstin, UUID partyId, String partyName, String invoiceNumber, LocalDate invoiceDate, String taxable, String cgst, String sgst, String igst, String total, String gstRate,
                       boolean scanned, List<String> checks) {
    }

    private static final Pattern GSTIN = Pattern.compile("\\b\\d{2}[A-Z]{5}\\d{4}[A-Z][0-9A-Z]Z[0-9A-Z]\\b");
    private static final Pattern NUMBER = Pattern.compile("(?i)\\b(?:tax\\s+)?(?:invoice|bill|inv)\\s*(?:no|num|number|#)?\\s*[.:#-]*\\s*(?=[A-Z0-9/-]*\\d)([A-Z0-9][A-Z0-9/-]{0,15})\\b");
    private static final String DATE = "(\\d{1,2}[-/. ](?:\\d{1,2}|[A-Za-z]{3})[-/. ]\\d{2,4}|\\d{4}-\\d{2}-\\d{2})";
    private static final Pattern LABELLED_DATE = Pattern.compile("(?i)(?<!due )\\b(?:date|dated|dt)\\b\\s*[.:-]*\\s*" + DATE);
    private static final Pattern ANY_DATE = Pattern.compile("\\b" + DATE + "\\b");
    private static final Pattern AMOUNT = Pattern.compile("(?<![\\d.%])(\\d[\\d,]*\\.\\d{2})(?![\\d%])");

    private final TextReader reader;
    private final ClientService clients;
    private final JdbcTemplate jdbc;

    public BillReader(TextReader reader, ClientService clients, JdbcTemplate jdbc) {
        this.reader = reader;
        this.clients = clients;
        this.jdbc = jdbc;
    }

    /** Not in a transaction: reading a picture can take a minute and must not hold a database connection. */
    public Bill read(UUID clientId, MultipartFile file) {
        clients.findOpen(clientId);
        byte[] data;
        try {
            data = file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String type = FileTypeDetector.detect(FileTypeDetector.sanitiseFilename(file.getOriginalFilename()), data).orElse("");
        if (!Set.of("application/pdf", "image/png", "image/jpeg").contains(type)) throw ApiException.field("file", "Choose the bill as PDF, PNG or JPG");
        TextReader.Text text = reader.read(data, type);
        Set<String> own = jdbc.queryForList("select gstin from gst_registrations where client_id = ?", String.class, clientId).stream().collect(Collectors.toSet());
        Bill b = extract(text.text(), own, text.scanned());
        if (b.supplierGstin() == null) return b;
        Map<String, Object> party = jdbc.queryForList("select id, name from parties where client_id = ? and gstin = ? and active and party_type in ('VENDOR','BOTH') limit 1", clientId, b.supplierGstin()).stream().findFirst().orElse(null);
        if (party == null) {
            List<String> checks = new ArrayList<>(b.checks());
            checks.add("No vendor has the GSTIN " + b.supplierGstin() + " yet. Add the vendor first, or choose one.");
            return new Bill(b.supplierGstin(), null, null, b.invoiceNumber(), b.invoiceDate(), b.taxable(), b.cgst(), b.sgst(), b.igst(), b.total(), b.gstRate(), b.scanned(), checks);
        }
        return new Bill(b.supplierGstin(), (UUID) party.get("id"), (String) party.get("name"), b.invoiceNumber(), b.invoiceDate(), b.taxable(), b.cgst(), b.sgst(), b.igst(), b.total(), b.gstRate(), b.scanned(), b.checks());
    }

    static Bill extract(String text, Set<String> ownGstins, boolean scanned) {
        List<String> checks = new ArrayList<>();
        String supplier = GSTIN.matcher(text.toUpperCase(Locale.ROOT)).results().map(m -> m.group()).filter(IndianIds::isValidGstin).filter(g -> !ownGstins.contains(g)).findFirst().orElse(null);
        String number = NUMBER.matcher(text).results().map(m -> m.group(1).toUpperCase(Locale.ROOT)).filter(n -> BankStatementParser.parseDate(n) == null).findFirst().orElse(null);
        LocalDate date = date(LABELLED_DATE, text);
        if (date == null) date = date(ANY_DATE, text);

        BigDecimal cgst = null, sgst = null, igst = null, taxable = null, total = null;
        for (String raw : text.split("\\R")) {
            String line = raw.toUpperCase(Locale.ROOT);
            List<BigDecimal> amounts = AMOUNT.matcher(raw).results().map(m -> new BigDecimal(m.group(1).replace(",", ""))).toList();
            if (amounts.isEmpty()) continue;
            BigDecimal last = amounts.getLast();
            boolean c = line.contains("CGST"), s = line.contains("SGST") || line.contains("UTGST"), i = line.contains("IGST");
            if (c && !s && !i) cgst = last;
            else if (s && !c && !i) sgst = last;
            else if (i && !c && !s) igst = last;
            else if (c || s || i) continue;
            else if (line.matches(".*\\b(TAXABLE|SUB\\s*-?TOTAL|BASIC AMOUNT).*")) taxable = last;
            else if (line.matches(".*\\b(GRAND TOTAL|INVOICE TOTAL|INVOICE VALUE|TOTAL AMOUNT|AMOUNT PAYABLE|NET PAYABLE|TOTAL)\\b.*") && (total == null || last.compareTo(total) > 0)) total = last;
        }
        BigDecimal tax = nz(cgst).add(nz(sgst)).add(nz(igst));
        if (taxable == null && total != null && tax.signum() > 0) taxable = total.subtract(tax);
        String rate = null;
        if (taxable != null && taxable.signum() > 0) {
            BigDecimal r = tax.multiply(BigDecimal.valueOf(100)).divide(taxable, 2, RoundingMode.HALF_UP);
            // Snap to a round rate when the difference is only paise rounding on the bill.
            BigDecimal round = r.multiply(BigDecimal.valueOf(4)).setScale(0, RoundingMode.HALF_UP).divide(BigDecimal.valueOf(4));
            boolean fits = taxable.multiply(round).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP).subtract(tax).abs().compareTo(BigDecimal.ONE) <= 0;
            if (fits) rate = round.stripTrailingZeros().toPlainString();
            else checks.add("The tax is not one rate of the taxable value, so the bill may have several rates. Enter the lines one by one.");
        }
        if (cgst != null && sgst != null && cgst.compareTo(sgst) != 0) checks.add("CGST and SGST differ");
        if (taxable != null && total != null && taxable.add(tax).subtract(total).abs().compareTo(BigDecimal.ONE) > 0) checks.add("Taxable value and tax do not add up to the total on the bill");
        if (supplier == null) checks.add("No supplier GSTIN was found");
        if (number == null) checks.add("No invoice number was found");
        if (date == null) checks.add("No invoice date was found");
        if (taxable == null) checks.add("No taxable value was found");
        return new Bill(supplier, null, null, number, date, str(taxable), str(cgst), str(sgst), str(igst), str(total), rate, scanned, checks);
    }

    private static LocalDate date(Pattern p, String text) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            LocalDate d = BankStatementParser.parseDate(m.group(1).trim());
            if (d != null && !d.isAfter(LocalDate.now().plusDays(1)) && d.getYear() > 2000) return d;
        }
        return null;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String str(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    @RestController
    @RequestMapping("/api/v1/invoices")
    static class Controller {
        private final BillReader service;

        Controller(BillReader service) {
            this.service = service;
        }

        @PostMapping(path = "/read-bill", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        Bill read(@RequestPart("file") MultipartFile file, @RequestParam UUID clientId) {
            return service.read(clientId, file);
        }
    }
}
