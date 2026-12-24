package com.taxpilot.security;

import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Which firm the current thread works for. Authenticated requests always use the firm in the signed token.
 * {@link #inFirm} and {@link #asSystem} open a new transaction, because the database connection is bound to a firm
 * when it is checked out (see {@link TenantDataSource}).
 */
@Component
public class TenantContext {

    private record Override(UUID org) {
    }

    private static final ThreadLocal<Override> OVERRIDE = new ThreadLocal<>();

    private final TransactionTemplate newTx;

    public TenantContext(PlatformTransactionManager txm) {
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Null means system mode (sign-in, start-up, scheduler): row-level security is not applied. */
    public static UUID organisationId() {
        Override o = OVERRIDE.get();
        if (o != null) return o.org();
        CurrentUser user = CurrentUser.orNull();
        return user == null ? null : user.organisationId();
    }

    public <T> T inFirm(UUID org, Supplier<T> work) {
        if (org == null) throw new IllegalArgumentException("Firm is required");
        return run(org, work);
    }

    /** Crosses firm boundaries. Use only for platform administration and scheduled jobs. */
    public <T> T asSystem(Supplier<T> work) {
        return run(null, work);
    }

    private <T> T run(UUID org, Supplier<T> work) {
        Override previous = OVERRIDE.get();
        OVERRIDE.set(new Override(org));
        try {
            return newTx.execute(s -> work.get());
        } finally {
            if (previous == null) OVERRIDE.remove();
            else OVERRIDE.set(previous);
        }
    }
}
