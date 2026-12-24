package com.taxpilot.common;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** Numbers typed by people or read from files. */
public final class Numbers {

    private static final Pattern SANE = Pattern.compile("[-+]?\\d{0,20}(\\.\\d{0,15})?([eE][-+]?\\d{1,2})?");

    private Numbers() {
    }

    /** Refuses forms such as 1e-600000000, whose later rounding would keep the server busy for minutes. */
    public static BigDecimal parse(String text) {
        String t = text.trim();
        if (!SANE.matcher(t).matches()) throw new NumberFormatException("Not a plain number");
        return new BigDecimal(t);
    }
}
