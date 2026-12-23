package dev.dokimos.server.filter;

import dev.dokimos.server.config.ApiKeyProperties;
import dev.dokimos.server.entity.ApiKey;
import dev.dokimos.server.repository.ApiKeyRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link Authenticator} backed by two credential sources that coexist for backward compatibility: the
 * single legacy key configured via {@code DOKIMOS_API_KEY} (which maps to {@link Role#ADMIN}), and the
 * scoped keys stored in {@code api_keys} (each hashed, each carrying its own role and tenant).
 *
 * <p>The deployment is in <em>authenticated mode</em> when either a legacy key is configured or at least
 * one enabled scoped key exists. Outside authenticated mode the behavior is unchanged from before this
 * feature: reads and writes both pass through as the {@linkplain Principal#system() system principal}.
 * In authenticated mode reads stay open (matching the prior default that reads are always allowed) while
 * writes require a valid {@code Bearer} credential. A presented raw key is hashed with SHA-256 and
 * matched against enabled keys; the resolved principal carries the key's role and tenant.
 */
@Component
public class ApiKeyAuthenticator implements Authenticator {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final Set<String> READ_METHODS =
            Set.of(HttpMethod.GET.name(), HttpMethod.HEAD.name(), HttpMethod.OPTIONS.name());

    private final ApiKeyProperties apiKeyProperties;
    private final ApiKeyRepository apiKeyRepository;

    public ApiKeyAuthenticator(ApiKeyProperties apiKeyProperties, ApiKeyRepository apiKeyRepository) {
        this.apiKeyProperties = apiKeyProperties;
        this.apiKeyRepository = apiKeyRepository;
    }

    @Override
    @Transactional
    public Optional<Principal> authenticate(String method, String authorizationHeader) {
        boolean legacyKeyConfigured = apiKeyProperties.isAuthEnabled();
        boolean scopedKeysExist = apiKeyRepository.existsByEnabledTrue();
        boolean authenticatedMode = legacyKeyConfigured || scopedKeysExist;

        if (!authenticatedMode) {
            return Optional.of(Principal.system());
        }

        Optional<Principal> resolved = resolveBearer(authorizationHeader, legacyKeyConfigured);

        if (READ_METHODS.contains(method)) {
            // Reads stay open: a valid key is honored at its role, otherwise an anonymous viewer is
            // returned so open read endpoints still serve, while endpoints that demand a higher role
            // (API key management) reject the anonymous reader.
            return Optional.of(resolved.orElseGet(Principal::anonymous));
        }

        // Writes require a valid credential.
        return resolved;
    }

    private Optional<Principal> resolveBearer(String authorizationHeader, boolean legacyKeyConfigured) {
        if (authorizationHeader == null || !authorizationHeader.startsWith(BEARER_PREFIX)) {
            return Optional.empty();
        }
        String providedKey = authorizationHeader.substring(BEARER_PREFIX.length());
        if (legacyKeyConfigured && isLegacyKey(providedKey)) {
            return Optional.of(Principal.system());
        }
        String keyHash = ApiKeyHasher.sha256Hex(providedKey);
        return apiKeyRepository.findByKeyHashAndEnabledTrue(keyHash).map(this::toPrincipal);
    }

    /** Takes the same time wherever the keys differ, so that response times do not reveal the key. */
    private boolean isLegacyKey(String providedKey) {
        return MessageDigest.isEqual(
                apiKeyProperties.getApiKey().getBytes(StandardCharsets.UTF_8),
                providedKey.getBytes(StandardCharsets.UTF_8));
    }

    private Principal toPrincipal(ApiKey key) {
        key.markUsed();
        String id = key.getId() != null ? key.getId().toString() : null;
        return new Principal(id, key.getRole(), key.getTenantId());
    }
}
