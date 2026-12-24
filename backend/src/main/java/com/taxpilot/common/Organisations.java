package com.taxpilot.common;

import java.util.UUID;

import com.taxpilot.security.TenantContext;

/** The platform organisation (seeded by V5) and the firm of the current request. */
public final class Organisations {

    /** The platform operator's own organisation. */
    public static final UUID DEFAULT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private Organisations() {
    }

    /** Firm for new rows: the caller's firm, or the platform organisation for system work (bootstrap). */
    public static UUID current() {
        UUID org = TenantContext.organisationId();
        return org == null ? DEFAULT_ID : org;
    }
}
