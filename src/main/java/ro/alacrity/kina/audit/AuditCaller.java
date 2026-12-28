package ro.alacrity.kina.audit;

import org.springframework.security.core.Authentication;
import ro.alacrity.kina.security.KinaPrincipal;

import java.util.UUID;

/**
 * Who made an audited request: the KINA user id and, for a bearer request, the access token id (DESIGN.md 3.9).
 * Never a name or an e-mail address.
 */
public record AuditCaller(UUID userId, UUID tokenId) {

    public static final AuditCaller UNKNOWN = new AuditCaller(null, null);

    public static AuditCaller of(KinaPrincipal principal) {
        return principal == null ? UNKNOWN : new AuditCaller(principal.userId(), principal.tokenId());
    }

    public static AuditCaller of(Authentication authentication) {
        return KinaPrincipal.from(authentication).map(AuditCaller::of).orElse(UNKNOWN);
    }
}
