package com.taxpilot.gst;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

import com.taxpilot.common.ApiException;

/** Finds a client's ledger that came from the standard chart. */
public final class GstLedgers {

    private GstLedgers() {
    }

    public static UUID account(JdbcTemplate jdbc, UUID clientId, String code) {
        return jdbc.queryForList("select id from ledger_accounts where client_id = ? and template_code = ? and active and not is_group", UUID.class, clientId, "IN-STANDARD:" + code)
                .stream().findFirst().orElseThrow(() -> ApiException.conflict("ACCOUNT_MISSING", "Ledger " + code + " of the standard chart is missing or inactive for this client"));
    }
}
