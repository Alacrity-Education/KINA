package ro.alacrity.kina.audit;

import java.util.Locale;

/** Where an audited request came in (DESIGN.md 3.9): the MCP tools, the REST API or the web Search tab. */
public enum AuditChannel {
    MCP, REST, WEB;

    /** The value stored in {@code query_audit.channel}: {@code mcp}, {@code rest}, {@code web}. */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }
}
