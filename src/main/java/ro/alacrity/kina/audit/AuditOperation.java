package ro.alacrity.kina.audit;

import java.util.Locale;

/** What an audited request did (DESIGN.md 3.9): one search, one query of a batch, or one part lookup. */
public enum AuditOperation {
    SEARCH, BATCH, LOOKUP;

    /** The value stored in {@code query_audit.operation}: {@code search}, {@code batch}, {@code lookup}. */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }
}
