package ro.alacrity.kina.audit;

import io.modelcontextprotocol.common.McpTransportContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import ro.alacrity.kina.security.KinaPrincipal;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * Carries the caller of an MCP request into the tool methods (DESIGN.md 3.9, 6). The stateless MCP server runs a tool
 * on a worker thread, where the servlet thread's security context is not set; this transport reads the
 * {@link KinaPrincipal} on the servlet thread (after the security filters ran) and puts it into the
 * {@link McpTransportContext}, which the tool methods take as a parameter ({@link #caller(McpTransportContext)}).
 * Replaces the auto-configured transport with the same JSON mapper and endpoint.
 */
@Configuration(proxyBeanMethods = false)
public class McpAuditContext {

    /** The {@link McpTransportContext} key of the {@link KinaPrincipal}. */
    static final String PRINCIPAL = "kina.principal";

    @Bean
    WebMvcStatelessServerTransport webMvcStatelessServerTransport(JsonMapper jsonMapper,
                                                                  McpServerStreamableHttpProperties properties) {
        return WebMvcStatelessServerTransport.builder()
                .jsonMapper(new JacksonMcpJsonMapper(jsonMapper))
                .messageEndpoint(properties.getMcpEndpoint())
                .contextExtractor(request -> KinaPrincipal
                        .from(SecurityContextHolder.getContext().getAuthentication())
                        .map(p -> McpTransportContext.create(Map.of(PRINCIPAL, p)))
                        .orElse(McpTransportContext.EMPTY))
                .build();
    }

    /** The caller of the MCP request whose context this is, {@link AuditCaller#UNKNOWN} when none was resolved. */
    public static AuditCaller caller(McpTransportContext context) {
        Object principal = context == null ? null : context.get(PRINCIPAL);
        return principal instanceof KinaPrincipal p ? AuditCaller.of(p) : AuditCaller.UNKNOWN;
    }
}
