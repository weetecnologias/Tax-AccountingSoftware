package com.taxpilot.banking;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import com.taxpilot.common.ApiException;
import com.taxpilot.documents.TextReader;

/**
 * Turns a bank statement export (CSV, XLS, XLSX) into normalised rows.
 * The header row is located by matching column names against aliases used by common Indian bank exports
 * (HDFC, ICICI, SBI, Axis, Kotak and similar), so column order and extra preamble rows do not matter.
 * Nothing is guessed silently: rows that cannot be read are reported as warnings.
 */
public final class BankStatementParser {

    public enum Format { HDFC, ICICI, SBI, AXIS, KOTAK, GENERIC, CUSTOM }

    public record Row(int rowNo, LocalDate date, LocalDate valueDate, String description, String reference,
                      BigDecimal withdrawal, BigDecimal deposit, BigDecimal balance) {
    }

    public record Result(Format format, List<Row> rows, BigDecimal openingBalance, BigDecimal closingBalance,
                         List<String> warnings) {
    }

    /**
     * How to read a statement whose headings are not known. {@code header} is the heading row (empty when the file has
     * none), {@code start} the first transaction row, {@code columns} maps each meaning to a column position.
     */
    public record Layout(List<String> header, int start, Map<Col, Integer> columns, String dateFormat, boolean negativeIsDeposit) {

        public Layout {
            header = header == null ? List.of() : header;
            columns = columns == null ? Map.of() : columns;
        }

        /** Where the transactions begin in this file, or -1 when its headings differ from the ones this layout was made for. */
        int firstRow(List<List<String>> table) {
            if (header.isEmpty()) return start < table.size() ? start : -1;
            for (int r = 0; r < Math.min(table.size(), 40); r++) if (table.get(r).stream().map(BankStatementParser::norm).toList().equals(header)) return r + 1;
            return -1;
        }

        Layout withHeaderFrom(List<List<String>> table) {
            boolean headed = start > 0 && start <= table.size() && BankStatementParser.rowDate(table.get(start - 1), this) == null && table.get(start - 1).stream().anyMatch(c -> !c.isBlank());
            return new Layout(headed ? table.get(start - 1).stream().map(BankStatementParser::norm).toList() : List.of(), start, columns, dateFormat, negativeIsDeposit);
        }

        void check() {
            if (!columns.containsKey(Col.DATE) || !columns.containsKey(Col.DESCRIPTION)) throw ApiException.field("layout", "Choose the date and description columns");
            if (!(columns.containsKey(Col.WITHDRAWAL) && columns.containsKey(Col.DEPOSIT)) && !columns.containsKey(Col.AMOUNT)) {
                throw ApiException.field("layout", "Choose the withdrawal and deposit columns, or a single amount column");
            }
            if (columns.values().stream().distinct().count() != columns.size()) throw ApiException.field("layout", "Each column can have one meaning only");
            if (start < 0 || columns.values().stream().anyMatch(c -> c < 0 || c > 200)) throw ApiException.field("layout", "That row or column is not in the file");
            if (dateFormat != null && !dateFormat.isBlank() && !DATE_CHOICES.contains(dateFormat)) throw ApiException.field("layout", "Choose a date format from the list");
        }
    }

    public static final List<String> DATE_CHOICES = List.of("dd/MM/yyyy", "dd/MM/yy", "MM/dd/yyyy", "MM/dd/yy", "dd-MM-yyyy", "dd-MM-yy", "MM-dd-yyyy", "yyyy-MM-dd", "yyyy/MM/dd", "yyyyMMdd", "ddMMyyyy", "dd.MM.yyyy", "dd MMM yyyy", "dd-MMM-yyyy", "dd-MMM-yy", "MMM dd, yyyy");

    public enum Col { DATE, VALUE_DATE, DESCRIPTION, REFERENCE, WITHDRAWAL, DEPOSIT, BALANCE, AMOUNT, DRCR }

    private static final int MAX_ROWS = 100_000;
    private static final Map<String, Col> ALIASES = new HashMap<>();

    static {
        alias(Col.DATE, "date", "txndate", "transactiondate", "trandate", "postingdate", "transactiondt", "txnpostingdate");
        alias(Col.VALUE_DATE, "valuedate", "valuedt", "valdate");
        alias(Col.DESCRIPTION, "narration", "description", "transactionremarks", "particulars", "remarks",
                "details", "transactiondetails", "transactiondescription");
        alias(Col.REFERENCE, "chqrefno", "chequenumber", "chqno", "refnochequeno", "chqrefnumber", "chequeno",
                "referenceno", "refno", "utrnumber", "chequerefno", "instrumentno", "chqnorefno");
        alias(Col.WITHDRAWAL, "withdrawalamt", "withdrawalamountinr", "withdrawal", "withdrawals", "debit",
                "debitamount", "dr", "withdrawalamount", "withdrawaldr", "debitamt", "debitinr");
        alias(Col.DEPOSIT, "depositamt", "depositamountinr", "deposit", "deposits", "credit", "creditamount", "cr",
                "depositamount", "depositcr", "creditamt", "creditinr");
        alias(Col.BALANCE, "closingbalance", "balance", "balanceinr", "bal", "availablebalance", "runningbalance",
                "balanceamt");
        alias(Col.AMOUNT, "amount", "transactionamount", "amountinr", "txnamount");
        alias(Col.DRCR, "drcr", "debitcredit", "crdr", "type", "drcrindicator");
    }

    private static void alias(Col col, String... names) {
        for (String n : names) ALIASES.put(n, col);
    }

    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            f("yyyy-MM-dd"), f("dd/MM/yyyy"), f("dd/MM/yy"), f("d/M/yyyy"), f("d/M/yy"), f("dd-MM-yyyy"),
            f("dd-MM-yy"), f("dd.MM.yyyy"), f("dd MMM yyyy"), f("d MMM yyyy"), f("dd-MMM-yyyy"), f("dd-MMM-yy"),
            f("d-MMM-yyyy"), f("dd MMM yy"), f("dd/MMM/yyyy"), f("MMM dd, yyyy"));

    private static DateTimeFormatter f(String pattern) {
        return new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern).toFormatter(Locale.ENGLISH);
    }

    private BankStatementParser() {
    }

    // ---------------------------------------------------------------- entry point

    static Result parse(String filename, byte[] data, TextReader texts) {
        return interpret(table(filename, data, texts));
    }

    /** The file as rows of text cells, before any meaning is given to them. */
    static List<List<String>> table(String filename, byte[] data, TextReader texts) {
        String ext = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        List<List<String>> table;
        if (ext.endsWith(".xlsx") || ext.endsWith(".xls")) {
            table = readWorkbook(data);
        } else if (ext.endsWith(".csv") || ext.endsWith(".txt")) {
            table = readCsv(decode(data));
            if (table.size() > MAX_ROWS) throw ApiException.field("file", "The file has more than " + MAX_ROWS + " rows. Split the statement by period.");
        } else if (ext.endsWith(".pdf")) {
            table = PdfStatementReader.read(data, texts);
        } else {
            throw ApiException.field("file", "Upload the statement as CSV, XLS, XLSX or PDF");
        }
        return table;
    }

    static boolean recognises(List<List<String>> table) {
        return headerRow(table) >= 0;
    }

    /** A starting point for the person who sets the columns: known headings where there are any. */
    static Layout guess(List<List<String>> table) {
        int known = headerRow(table);
        if (known >= 0) return new Layout(List.of(), known + 1, mapHeader(table.get(known)), null, false);
        int best = 0, width = 0;
        Map<Col, Integer> cols = Map.of();
        for (int r = 0; r < Math.min(table.size(), 40); r++) {
            Map<Col, Integer> found = aliases(table.get(r));
            if (found.size() > cols.size()) {
                cols = found;
                best = r + 1;
            } else if (cols.isEmpty() && table.get(r).stream().filter(c -> !c.isBlank()).count() > width) {
                width = (int) table.get(r).stream().filter(c -> !c.isBlank()).count();
                best = r + 1;
            }
        }
        return new Layout(List.of(), Math.min(best, Math.max(0, table.size() - 1)), cols, null, false);
    }

    private static int headerRow(List<List<String>> table) {
        for (int r = 0; r < Math.min(table.size(), 40); r++) if (mapHeader(table.get(r)) != null) return r;
        return -1;
    }

    private static LocalDate rowDate(List<String> cells, Layout layout) {
        return parseDate(cell(cells, layout.columns().get(Col.DATE)), layout.dateFormat());
    }

    // ---------------------------------------------------------------- interpretation

    static Result interpret(List<List<String>> table) {
        int headerRow = headerRow(table);
        if (headerRow < 0) {
            throw ApiException.field("file", "Could not find the transaction header row (expected columns such as "
                    + "Date, Narration/Description, Withdrawal/Debit, Deposit/Credit, Balance)");
        }
        return interpret(table, headerRow + 1, mapHeader(table.get(headerRow)), null, false, detect(table.get(headerRow)));
    }

    static Result interpret(List<List<String>> table, Layout layout) {
        if (layout == null) return interpret(table);
        layout.check();
        int start = layout.firstRow(table);
        if (start < 0) throw ApiException.field("file", "The headings of this file differ from the saved column layout. Set the columns again.");
        return interpret(table, start, layout.columns(), layout.dateFormat(), layout.negativeIsDeposit(), Format.CUSTOM);
    }

    private static Result interpret(List<List<String>> table, int firstRow, Map<Col, Integer> cols, String dateFormat, boolean negativeIsDeposit, Format format) {
        List<String> warnings = new ArrayList<>();
        List<Row> rows = new ArrayList<>();
        BigDecimal explicitOpening = null;
        for (int r = firstRow; r < table.size(); r++) {
            List<String> cells = table.get(r);
            if (cells.stream().allMatch(String::isBlank)) {
                if (!rows.isEmpty()) break; // a blank row after the transactions ends the table (summary follows)
                continue;
            }
            String rawDate = cell(cells, cols.get(Col.DATE));
            String desc = cell(cells, cols.get(Col.DESCRIPTION));
            LocalDate date = parseDate(rawDate, dateFormat);
            if (date == null) {
                if (rows.isEmpty() && (desc.toLowerCase(Locale.ROOT).contains("opening balance")
                        || rawDate.toLowerCase(Locale.ROOT).contains("opening balance"))) {
                    explicitOpening = parseAmount(cell(cells, cols.get(Col.BALANCE)));
                    continue;
                }
                // Banner rows such as "***" separators or summary blocks after the transactions.
                if (!rawDate.isBlank() && !rawDate.startsWith("*") && !rows.isEmpty()) {
                    warnings.add("Row " + (r + 1) + ": skipped (unreadable date '" + truncate(rawDate, 30) + "')");
                }
                continue;
            }
            BigDecimal wd;
            BigDecimal dep;
            if (cols.containsKey(Col.WITHDRAWAL) || cols.containsKey(Col.DEPOSIT)) {
                wd = nz(parseAmount(cell(cells, cols.get(Col.WITHDRAWAL))));
                dep = nz(parseAmount(cell(cells, cols.get(Col.DEPOSIT))));
            } else {
                BigDecimal amt = nz(parseAmount(cell(cells, cols.get(Col.AMOUNT))));
                String drcr = cell(cells, cols.get(Col.DRCR)).toUpperCase(Locale.ROOT);
                // Without a Dr/Cr column the sign decides.
                boolean debit = cols.containsKey(Col.DRCR) ? drcr.startsWith("D") || drcr.contains("DR") || drcr.contains("DEBIT") : amt.signum() < 0 != negativeIsDeposit;
                wd = debit ? amt.abs() : BigDecimal.ZERO;
                dep = debit ? BigDecimal.ZERO : amt.abs();
            }
            wd = wd.abs().setScale(2, RoundingMode.UNNECESSARY);
            dep = dep.abs().setScale(2, RoundingMode.UNNECESSARY);
            if (wd.signum() == 0 && dep.signum() == 0) {
                if (rows.isEmpty() && desc.toLowerCase(Locale.ROOT).contains("opening balance")) {
                    explicitOpening = parseAmount(cell(cells, cols.get(Col.BALANCE)));
                } else {
                    warnings.add("Row " + (r + 1) + ": skipped (no withdrawal or deposit amount)");
                }
                continue;
            }
            if (wd.signum() > 0 && dep.signum() > 0) {
                warnings.add("Row " + (r + 1) + ": skipped (both withdrawal and deposit present)");
                continue;
            }
            if (desc.isBlank()) desc = "(no description)";
            rows.add(new Row(r + 1, date, parseDate(cell(cells, cols.get(Col.VALUE_DATE)), dateFormat), truncate(desc, 500),
                    blankToNull(truncate(cell(cells, cols.get(Col.REFERENCE)), 100)), wd, dep,
                    parseAmount(cell(cells, cols.get(Col.BALANCE)))));
        }
        if (rows.isEmpty()) {
            throw ApiException.field("file", "No transactions were found in the statement");
        }
        // Some banks list newest first: normalise to chronological order.
        if (rows.getFirst().date().isAfter(rows.getLast().date())) {
            Collections.reverse(rows);
        }
        BigDecimal opening = explicitOpening;
        BigDecimal closing = rows.getLast().balance();
        Row first = rows.getFirst();
        if (opening == null && first.balance() != null) {
            opening = first.balance().subtract(first.deposit()).add(first.withdrawal());
        }
        int mismatches = 0;
        BigDecimal running = opening;
        for (Row row : rows) {
            if (running != null && row.balance() != null) {
                BigDecimal expected = running.add(row.deposit()).subtract(row.withdrawal());
                if (expected.compareTo(row.balance()) != 0) mismatches++;
                running = row.balance();
            } else {
                running = row.balance();
            }
        }
        if (mismatches > 0) {
            warnings.add(mismatches + " row(s) do not follow the running balance; check the file for missing or reordered rows");
        }
        return new Result(format, rows, opening, closing, warnings);
    }

    private static Map<Col, Integer> aliases(List<String> cells) {
        Map<Col, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < cells.size(); i++) {
            Col c = ALIASES.get(norm(cells.get(i)));
            if (c != null && !map.containsKey(c)) map.put(c, i);
        }
        return map;
    }

    /** Null unless the row holds enough known headings to read a statement. */
    private static Map<Col, Integer> mapHeader(List<String> cells) {
        Map<Col, Integer> map = aliases(cells);
        boolean amounts = map.containsKey(Col.WITHDRAWAL) && map.containsKey(Col.DEPOSIT)
                || map.containsKey(Col.AMOUNT) && map.containsKey(Col.DRCR);
        return map.containsKey(Col.DATE) && map.containsKey(Col.DESCRIPTION) && amounts ? map : null;
    }

    static Format detect(List<String> header) {
        Set<String> h = new java.util.HashSet<>();
        header.forEach(c -> h.add(norm(c)));
        if (h.contains("chqrefno") && h.contains("withdrawalamt")) return Format.HDFC;
        if (h.contains("transactionremarks")) return Format.ICICI;
        if (h.contains("txndate") && h.contains("refnochequeno")) return Format.SBI;
        if (h.contains("trandate") && h.contains("particulars")) return Format.AXIS;
        if (h.contains("drcr") && h.contains("chqrefno")) return Format.KOTAK;
        return Format.GENERIC;
    }

    // ---------------------------------------------------------------- value parsing

    static LocalDate parseDate(String raw, String format) {
        if (format == null || format.isBlank()) return parseDate(raw);
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        int space = s.indexOf(' ');
        if (space > 0 && s.substring(space + 1).matches("\\d{1,2}:\\d{2}.*")) s = s.substring(0, space);
        // Date cells of a spreadsheet arrive as yyyy-MM-dd whatever they looked like on screen.
        for (String pattern : List.of(format, "yyyy-MM-dd")) {
            try {
                // With separators, 1/4/2026 is as good as 01/04/2026.
                return LocalDate.parse(s, f(pattern.matches("[A-Za-z]+") ? pattern : pattern.replace("dd", "d").replaceAll("(?<!M)MM(?!M)", "M")));
            } catch (DateTimeParseException ignored) {
                // try next
            }
        }
        return null;
    }

    public static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        int space = s.indexOf(' ');
        // Strip a time component such as "01/04/2026 10:15:00".
        if (space > 0 && s.substring(space + 1).matches("\\d{1,2}:\\d{2}.*")) s = s.substring(0, space);
        for (DateTimeFormatter f : DATE_FORMATS) {
            try {
                LocalDate d = LocalDate.parse(s, f);
                if (d.getYear() < 100) d = d.plusYears(2000);
                return d;
            } catch (DateTimeParseException ignored) {
                // try next
            }
        }
        return null;
    }

    static BigDecimal parseAmount(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toUpperCase(Locale.ROOT).replace("INR", "").replace("RS.", "").replace("₹", "")
                .replace(",", "").replace(" ", "");
        if (s.isEmpty() || s.equals("-") || s.equals("--")) return null;
        boolean negative = false;
        if (s.startsWith("(") && s.endsWith(")")) {
            negative = true;
            s = s.substring(1, s.length() - 1);
        }
        if (s.endsWith("DR")) {
            negative = true;
            s = s.substring(0, s.length() - 2);
        } else if (s.endsWith("CR")) {
            s = s.substring(0, s.length() - 2);
        }
        try {
            BigDecimal v = com.taxpilot.common.Numbers.parse(s);
            if (v.stripTrailingZeros().scale() > 2) {
                throw ApiException.field("file", "Amount '" + truncate(raw, 30) + "' has more than two decimals");
            }
            v = v.setScale(2, RoundingMode.UNNECESSARY);
            return negative ? v.negate() : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- file readers

    static String decode(byte[] data) {
        int offset = data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, offset, data.length - offset)).toString();
        } catch (CharacterCodingException e) {
            return new String(data, offset, data.length - offset, Charset.forName("windows-1252"));
        }
    }

    /** RFC 4180 CSV with quoted fields, embedded commas, doubled quotes and CRLF/LF line endings. */
    static List<List<String>> readCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(field.toString().trim());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(field.toString().trim());
                field.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (!field.isEmpty() || !row.isEmpty()) {
            row.add(field.toString().trim());
            rows.add(row);
        }
        return rows;
    }

    static List<List<String>> readWorkbook(byte[] data) {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(data))) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter(Locale.ENGLISH);
            List<List<String>> rows = new ArrayList<>();
            int last = sheet.getLastRowNum();
            if (last > MAX_ROWS) throw ApiException.field("file", "The sheet has more than " + MAX_ROWS + " rows. Split the statement by period.");
            for (int r = 0; r <= last; r++) {
                org.apache.poi.ss.usermodel.Row row = sheet.getRow(r);
                List<String> cells = new ArrayList<>();
                if (row != null) {
                    for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                        cells.add(cellText(row.getCell(c), fmt));
                    }
                }
                rows.add(cells);
            }
            return rows;
        } catch (IOException | RuntimeException e) {
            if (e instanceof ApiException api) throw api;
            throw ApiException.field("file", "The spreadsheet could not be read. Save it again as XLSX or CSV.");
        }
    }

    private static String cellText(Cell cell, DataFormatter fmt) {
        if (cell == null) return "";
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        if (type == CellType.NUMERIC) {
            if (DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate().toString();
            }
            return BigDecimal.valueOf(cell.getNumericCellValue()).setScale(2, RoundingMode.HALF_UP).toPlainString();
        }
        return fmt.formatCellValue(cell).trim();
    }

    // ---------------------------------------------------------------- helpers

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static String cell(List<String> cells, Integer idx) {
        if (idx == null || idx >= cells.size()) return "";
        String v = cells.get(idx);
        return v == null ? "" : v.trim();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() || s.equals("0") ? null : s;
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
