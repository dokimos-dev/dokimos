package dev.dokimos.server.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import tools.jackson.databind.json.JsonMapper;

/**
 * Servlet filter that authenticates {@code /api/v1/**} by delegating credential resolution to an
 * {@link Authenticator}, then enforces role-based authorization on the resolved {@link Principal}.
 *
 * <p>Authorization is additive over the existing seam. Reads pass through (the authenticator returns a
 * principal for them). Write methods (POST, PUT, PATCH, DELETE) require {@link Role#EDITOR} or higher.
 * The API key management endpoints under {@code /api/v1/api-keys} require {@link Role#ADMIN}. In an
 * unauthenticated deployment the authenticator resolves every request to the
 * {@linkplain Principal#system() system principal}, which is ADMIN, so these checks are satisfied and
 * behavior is unchanged.
 */
@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    /** Request attribute holding the authenticated {@link Principal}. */
    public static final String PRINCIPAL_ATTRIBUTE = "dokimos.principal";

    // Matched like the controller mappings, on the decoded path without the context path and without path
    // parameters. The raw request URI can spell the same endpoint in other ways.
    private static final PathPattern API_PATHS = PathPatternParser.defaultInstance.parse("/api/v1/**");

    /** The API key management endpoints, which require ADMIN. */
    private static final PathPattern API_KEYS_PATHS = PathPatternParser.defaultInstance.parse("/api/v1/api-keys/**");

    private static final String AUTHORIZATION_HEADER = "Authorization";

    private static final Set<String> WRITE_METHODS =
            Set.of(HttpMethod.POST.name(), HttpMethod.PUT.name(), HttpMethod.PATCH.name(), HttpMethod.DELETE.name());

    private final Authenticator authenticator;
    private final JsonMapper jsonMapper;

    public ApiKeyAuthFilter(Authenticator authenticator, JsonMapper jsonMapper) {
        this.authenticator = authenticator;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain)
            throws ServletException, IOException {

        String authHeader = request.getHeader(AUTHORIZATION_HEADER);
        Optional<Principal> resolved = authenticator.authenticate(request.getMethod(), authHeader);

        if (resolved.isEmpty()) {
            sendError(response, HttpStatus.UNAUTHORIZED, "Invalid or missing API key");
            return;
        }

        Principal principal = resolved.get();
        Role required = requiredRole(request);
        if (!principal.role().atLeast(required)) {
            sendError(response, HttpStatus.FORBIDDEN, "Insufficient role: " + required + " required");
            return;
        }

        request.setAttribute(PRINCIPAL_ATTRIBUTE, principal);
        filterChain.doFilter(request, response);
    }

    /**
     * Returns the minimum role a request must carry. API key management requires ADMIN for every
     * method, including listing, so key names and roles are not readable by an unauthenticated caller.
     * Other writes require EDITOR, and other reads require only VIEWER.
     */
    private static Role requiredRole(HttpServletRequest request) {
        if (matches(API_KEYS_PATHS, request)) {
            return Role.ADMIN;
        }
        if (WRITE_METHODS.contains(request.getMethod())) {
            return Role.EDITOR;
        }
        return Role.VIEWER;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        return !matches(API_PATHS, request);
    }

    private static boolean matches(PathPattern pattern, HttpServletRequest request) {
        return pattern.matches(ServletRequestPathUtils.parse(request).pathWithinApplication());
    }

    private void sendError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        Map<String, String> errorBody = Map.of("error", message);
        jsonMapper.writeValue(response.getWriter(), errorBody);
    }
}
