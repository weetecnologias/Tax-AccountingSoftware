package com.taxpilot.withholding;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Text file of a quarterly statement in Protean's layout for tax years from 2026-27 (Forms 138, 140 and 144, layout 1.2). It is the input of
 * the File Validation Utility, which checks it and makes the .fvu file for upload. Field numbers are those of the published layout.
 */
final class TdsFile {

    record Deductor(String tan, String pan, String name, String category, String gstin, List<String> address, String gstState, String pin, String email, String phone, String person, String designation, String personPan, String personEmail,
                    String personPhone) {
    }

    record Payee(String pan, String name, String code, LocalDate paidOn, BigDecimal amount, BigDecimal tax, BigDecimal rate, String flag, NonResident abroad) {
    }

    record NonResident(int status, boolean oldRegime, String nature, int country, boolean grossUp, String basis, String form145, String address, String email, String phone, String taxId) {
    }

    record Challan(String serial, String bsr, LocalDate paidOn, BigDecimal tax, BigDecimal interest, BigDecimal fee, List<Payee> payees) {
    }

    /** GST state code to the state code of this layout. */
    private static final Map<String, String> STATES = Map.ofEntries(Map.entry("01", "14"), Map.entry("02", "13"), Map.entry("03", "26"), Map.entry("04", "06"), Map.entry("05", "34"), Map.entry("06", "12"), Map.entry("07", "09"), Map.entry("08", "27"),
            Map.entry("09", "31"), Map.entry("10", "05"), Map.entry("11", "28"), Map.entry("12", "03"), Map.entry("13", "23"), Map.entry("14", "20"), Map.entry("15", "22"), Map.entry("16", "30"), Map.entry("17", "21"), Map.entry("18", "04"), Map.entry("19", "32"),
            Map.entry("20", "35"), Map.entry("21", "24"), Map.entry("22", "33"), Map.entry("23", "18"), Map.entry("24", "11"), Map.entry("26", "07"), Map.entry("27", "19"), Map.entry("29", "15"), Map.entry("30", "10"), Map.entry("31", "17"), Map.entry("32", "16"),
            Map.entry("33", "29"), Map.entry("34", "25"), Map.entry("35", "01"), Map.entry("36", "36"), Map.entry("37", "02"), Map.entry("38", "37"));
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("ddMMyyyy");

    /** What stops the file from being made, in words for the user. */
    final TreeSet<String> missing = new TreeSet<>();
    private final StringBuilder out = new StringBuilder();
    private int line;

    private final class Rec {
        final String[] f;

        Rec(int size, String type) {
            f = new String[size];
            java.util.Arrays.fill(f, "");
            f[0] = String.valueOf(++line);
            f[1] = type;
        }

        Rec set(int number, Object value) {
            f[number - 1] = value == null ? "" : value.toString();
            return this;
        }

        Rec need(int number, String value, int max, String what) {
            String v = clean(value, max);
            if (v.isEmpty()) missing.add(what);
            return set(number, v);
        }

        void write() {
            out.append(String.join("^", f)).append("\r\n");
        }
    }

    /** @param form 138, 140 or 144 @param previousToken token of the earlier regular statement of this form, or null */
    byte[] build(String form, LocalDate from, LocalDate to, LocalDate created, Deductor d, List<Challan> challans, String previousToken) {
        int fy = from.getMonthValue() >= 4 ? from.getYear() : from.getYear() - 1;
        new Rec(18, "FH").set(3, "NS1").set(4, "R").set(5, created.format(DATE)).set(6, 1).set(7, "D").set(8, d.tan).set(9, 1).set(10, "TAXPILOT").write();

        Rec b = new Rec(72, "BH").set(3, 1).set(4, challans.size()).set(5, form).set(9, previousToken).need(13, d.tan, 10, "TAN of the client").need(15, d.pan, 10, "PAN of the client").set(16, "" + (fy + 1) + String.format("%02d", (fy + 2) % 100))
                .set(17, "" + fy + String.format("%02d", (fy + 1) % 100)).set(18, "Q" + ((from.getMonthValue() + 8) % 12 / 3 + 1)).need(19, d.name, 75, "Name of the client").set(20, "INDIA").set(32, d.category);
        address(b, 21, d.address);
        address(b, 35, d.address);
        String state = d.gstState == null ? null : STATES.get(d.gstState);
        b.need(26, state, 2, "State in the client's address").need(27, d.pin, 6, "PIN code in the client's address").need(28, d.email, 75, "Email of the client").set(29, 91).need(30, phone(d.phone), 10, "Phone number of the client")
                .need(33, d.person, 75, "Person responsible for TDS").need(34, d.designation, 20, "Designation of the person responsible").set(40, state).set(41, d.pin).need(42, d.personEmail, 75, "Email of the person responsible").set(43, "INDIA").set(44, 91)
                .need(45, phone(d.personPhone), 10, "Phone number of the person responsible").set(47, whole(challans.stream().map(c -> c.tax.add(c.interest).add(c.fee)).reduce(BigDecimal.ZERO, BigDecimal::add), "")).set(52, previousToken == null ? "N" : "Y")
                .need(59, d.personPan, 10, "PAN of the person responsible").set(69, d.gstin).write();
        if (challans.isEmpty()) missing.add("At least one deduction");
        int n = 0;
        for (Challan c : challans) {
            n++;
            String name = "challan " + c.serial;
            BigDecimal deducted = c.payees.stream().map(Payee::tax).reduce(BigDecimal.ZERO, BigDecimal::add);
            String serial = c.serial.replaceAll("\\D", "");
            if (serial.isEmpty() || serial.length() > 5) missing.add("Bank serial number of up to 5 digits for " + name);
            if (c.bsr == null || !c.bsr.matches("\\d{7}")) missing.add("BSR code of 7 digits for " + name);
            new Rec(30, "CD").set(3, 1).set(4, n).set(5, c.payees.size()).set(6, "N").set(8, whole(c.tax, name)).set(9, whole(c.interest, name)).set(10, whole(c.fee, name)).set(11, "0.00").set(12, whole(c.tax.add(c.interest).add(c.fee), name)).set(13, "C")
                    .set(15, c.bsr).set(17, serial).set(19, c.paidOn.format(DATE)).set(21, money(deducted)).set(22, money(deducted)).set(23, 200).set(24, whole(c.interest, name)).set(25, "0.00").write();
            int k = 0;
            for (Payee p : c.payees) payee(form, n, ++k, c, p);
        }
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private void payee(String form, int challan, int number, Challan c, Payee p) {
        if (p.code == null) missing.add("Payment code for " + p.name + ": add paymentCode to the tax rule");
        Rec r = new Rec(45, "DD").set(3, 1).set(4, number).set(5, challan).set(6, "O").set(8, p.pan == null ? "PANNOTAVBL" : p.pan).need(9, p.name, 75, "Name of a payee").set(15, p.code).set(18, "Y").set(19, p.paidOn.format(DATE)).set(20, money(p.amount))
                .set(24, money(p.tax)).set(25, money(p.tax)).set(27, p.paidOn.format(DATE)).set(32, p.flag);
        if (form.equals("138")) r.set(29, c.paidOn.format(DATE));
        else r.set(28, p.rate.setScale(4, RoundingMode.HALF_UP).toPlainString());
        NonResident a = p.abroad;
        if (a != null) {
            r.set(12, a.status).set(14, a.oldRegime ? "Y" : "N").set(16, a.nature).set(17, String.format("%02d", a.country)).set(21, a.grossUp ? "Y" : "N").set(30, a.basis).set(31, a.form145);
            if (p.pan == null) r.set(37, clean(a.address, 150)).set(38, clean(a.email, 75)).set(39, a.phone == null ? "" : a.phone.replaceAll("\\D", "")).set(41, clean(a.taxId, 25));
        }
        r.write();
    }

    /** Address lines of 25 characters: door, post office, road, area and, last, the district. */
    private void address(Rec r, int first, List<String> lines) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < lines.size() - 1; i++) {
            StringBuilder now = new StringBuilder();
            for (String word : clean(lines.get(i), 200).split(" ")) {
                if (now.length() + word.length() + 1 > 25 && !now.isEmpty()) {
                    parts.add(now.toString());
                    now.setLength(0);
                }
                now.append(now.isEmpty() ? "" : " ").append(word);
            }
            if (!now.isEmpty()) parts.add(now.toString());
        }
        if (parts.isEmpty()) missing.add("Address of the client");
        for (int i = 0; i < Math.min(4, parts.size()); i++) r.set(first + i, clean(parts.get(i), 25));
        if (!lines.isEmpty()) r.set(first + 4, clean(lines.getLast(), 25));
    }

    private String whole(BigDecimal v, String challan) {
        if (v.stripTrailingZeros().scale() > 0) missing.add("Whole rupees in " + (challan.isEmpty() ? "every challan" : challan));
        return money(v);
    }

    private static String money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String phone(String v) {
        String d = v == null ? "" : v.replaceAll("\\D", "");
        return d.length() > 10 ? d.substring(d.length() - 10) : d;
    }

    /** Plain capitals without the separator; the layout accepts only ASCII. */
    private static String clean(String v, int max) {
        if (v == null) return "";
        String t = Normalizer.normalize(v, Normalizer.Form.NFD).replaceAll("[^\\x20-\\x7E]", "").replace('^', ' ').replaceAll("\\s+", " ").trim();
        if (!t.contains("@")) t = t.toUpperCase();
        return t.length() > max ? t.substring(0, max).trim() : t;
    }
}
