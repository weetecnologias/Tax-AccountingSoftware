package com.taxpilot.banking;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;

import com.taxpilot.common.ApiException;

/**
 * Turns a text PDF statement into rows. A transaction starts with a date and ends with an amount and the running balance;
 * whether it is a deposit or a withdrawal follows from the change in balance, so no column positions are guessed.
 */
final class PdfStatementReader {

    private static final String AMOUNT = "\\(?-?[0-9][0-9,]*\\.[0-9]{2}\\)?(?:\\s?(?:CR|DR|Cr|Dr))?";
    private static final Pattern START = Pattern.compile("^(?:\\d{1,5}\\s+)?(\\d{1,2}[-/. ](?:\\d{1,2}|[A-Za-z]{3})[-/. ]\\d{2,4})\\s+(.*)$");
    private static final Pattern TAIL = Pattern.compile("^(.*?)\\s*(" + AMOUNT + ")\\s+(" + AMOUNT + ")$");
    private static final Pattern OPENING = Pattern.compile("(?i)(?:opening balance|balance b/?f|brought forward).*?(" + AMOUNT + ")\\s*$");

    private PdfStatementReader() {
    }

    static List<List<String>> read(byte[] data) {
        String text;
        try (PDDocument pdf = Loader.loadPDF(data)) {
            PDFTextStripper s = new PDFTextStripper();
            s.setSortByPosition(true);
            text = s.getText(pdf);
        } catch (InvalidPasswordException e) {
            throw ApiException.field("file", "This PDF needs a password. Save a copy without the password and upload that.");
        } catch (IOException e) {
            throw ApiException.field("file", "The PDF could not be read");
        }
        if (text.isBlank()) throw ApiException.field("file", "This PDF is a scanned picture without text. Download the statement as CSV or Excel from net banking.");
        return rows(text);
    }

    static List<List<String>> rows(String text) {
        List<List<String>> out = new ArrayList<>();
        out.add(List.of("Date", "Narration", "Withdrawal", "Deposit", "Balance"));
        BigDecimal balance = null;
        String date = null;
        StringBuilder words = new StringBuilder();
        for (String raw : text.split("\\R")) {
            String line = raw.strip().replaceAll("\\s+", " ");
            Matcher o = OPENING.matcher(line);
            if (balance == null && o.find()) {
                balance = BankStatementParser.parseAmount(o.group(1));
                continue;
            }
            Matcher m = START.matcher(line);
            String rest = line;
            if (m.matches() && BankStatementParser.parseDate(m.group(1)) != null) {
                date = m.group(1);
                words.setLength(0);
                rest = m.group(2).replaceFirst("^\\d{1,2}[-/.](?:\\d{1,2}|[A-Za-z]{3})[-/.]\\d{2,4}\\s+", ""); // value date
            } else if (date == null) {
                continue;
            }
            Matcher t = TAIL.matcher(rest);
            if (!t.matches()) {
                if (words.length() < 400) words.append(rest).append(' ');
                continue;
            }
            BigDecimal amount = BankStatementParser.parseAmount(t.group(2)).abs(), now = BankStatementParser.parseAmount(t.group(3));
            String upper = t.group(2).toUpperCase(Locale.ROOT);
            Boolean deposit = null;
            if (balance != null) {
                if (balance.add(amount).compareTo(now) == 0) deposit = true;
                else if (balance.subtract(amount).compareTo(now) == 0) deposit = false;
            } else if (upper.endsWith("CR")) deposit = true;
            else if (upper.endsWith("DR")) deposit = false;
            if (deposit == null) {
                throw ApiException.field("file", balance == null
                        ? "The opening balance was not found in this PDF, so the first entry cannot be read safely. Use the CSV or Excel statement."
                        : "The entry of " + date + " for " + t.group(2) + " does not agree with the running balance. Use the CSV or Excel statement.");
            }
            String a = amount.toPlainString();
            out.add(List.of(date, (words + t.group(1)).strip(), deposit ? "" : a, deposit ? a : "", now.toPlainString()));
            balance = now;
            date = null;
        }
        if (out.size() == 1) throw ApiException.field("file", "No transactions could be read from this PDF. Use the CSV or Excel statement.");
        return out;
    }
}
