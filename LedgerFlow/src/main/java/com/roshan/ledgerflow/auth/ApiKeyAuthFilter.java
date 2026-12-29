package com.roshan.ledgerflow.auth;

import com.roshan.ledgerflow.exception.ApiError;
import com.roshan.ledgerflow.idempotency.RequestHashUtil;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final Duration LAST_USED_UPDATE_INTERVAL = Duration.ofMinutes(1);

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<UUID, Instant> lastTouchCache = new ConcurrentHashMap<>();

    public ApiKeyAuthFilter(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    private record ApiKeyRow(
            UUID id,
            UUID merchantId,
            String mode,
            String keyHash,
            Timestamp revokedAt,
            String merchantStatus
    ) {
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // Only protect /v1/**; excludes /internal/psp/callbacks, /dev/**, and /actuator/health.
        return !path.startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            writeUnauthorized(response, "Missing or invalid Authorization header");
            return;
        }

        String rawKey = authHeader.substring(BEARER_PREFIX.length()).trim();
        String[] parts = rawKey.split("_", 4);
        if (parts.length != 4 || !"lf".equals(parts[0])
                || (!"test".equals(parts[1]) && !"live".equals(parts[1]))
                || parts[2].isBlank() || parts[3].isBlank()) {
            writeUnauthorized(response, "Invalid API key format");
            return;
        }

        String modeFromKey = parts[1].toUpperCase();
        String prefix = parts[2];
        String secret = parts[3];

        List<ApiKeyRow> rows = jdbcTemplate.query(
                """
                SELECT k.id, k.merchant_id, k.mode, k.key_hash, k.revoked_at, m.status AS merchant_status
                  FROM api_keys k
                  JOIN merchants m ON m.id = k.merchant_id
                 WHERE k.key_prefix = ?
                """,
                (rs, rowNum) -> new ApiKeyRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("mode"),
                        rs.getString("key_hash"),
                        rs.getTimestamp("revoked_at"),
                        rs.getString("merchant_status")
                ),
                prefix
        );

        if (rows.isEmpty()) {
            writeUnauthorized(response, "Invalid API key");
            return;
        }

        ApiKeyRow row = rows.get(0);
        if (row.revokedAt() != null || !"ACTIVE".equals(row.merchantStatus()) || !row.mode().equals(modeFromKey)) {
            writeUnauthorized(response, "API key is revoked or inactive");
            return;
        }

        byte[] expectedHash = row.keyHash().getBytes(StandardCharsets.UTF_8);
        byte[] actualHash = RequestHashUtil.sha256(secret).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedHash, actualHash)) {
            writeUnauthorized(response, "Invalid API key");
            return;
        }

        touchLastUsedAtMostOncePerMinute(row.id());

        try {
            MerchantContext.set(new AuthenticatedMerchant(row.merchantId(), row.id(), row.mode()));
            filterChain.doFilter(request, response);
        } finally {
            MerchantContext.clear();
        }
    }

    private void touchLastUsedAtMostOncePerMinute(UUID apiKeyId) {
        Instant now = Instant.now();
        Instant lastSent = lastTouchCache.get(apiKeyId);
        if (lastSent != null && Duration.between(lastSent, now).compareTo(LAST_USED_UPDATE_INTERVAL) < 0) {
            return;
        }

        lastTouchCache.put(apiKeyId, now);
        jdbcTemplate.update(
                """
                UPDATE api_keys
                   SET last_used_at = now()
                 WHERE id = ?
                   AND (last_used_at IS NULL OR last_used_at < now() - interval '1 minute')
                """,
                apiKeyId
        );
    }

    private void writeUnauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        ApiError error = new ApiError(
                HttpStatus.UNAUTHORIZED.value(),
                HttpStatus.UNAUTHORIZED.getReasonPhrase(),
                message,
                Map.of()
        );
        response.getWriter().write(objectMapper.writeValueAsString(error));
    }
}
