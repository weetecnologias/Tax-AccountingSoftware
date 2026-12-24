package com.taxpilot;

public final class TestGstin {
    private TestGstin() {
    }

    /** Valid GSTIN (with check digit) for a state code and PAN. */
    public static String of(String state, String pan) {
        return AccountingTestSupport.gstin(state, pan);
    }
}
