package com.yavuzzselimm.taskforge.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Health dışındaki her istek X-API-Key başlığında doğru anahtarı taşımalı.
 * Anahtar ortam değişkeninden gelir (TASKFORGE_SECURITY_API_KEY); tanımlı değilse uygulama açılmaz.
 */
@Component
public class ApiKeyFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-API-Key";
    private static final int MIN_LENGTH = 16;
    private static final String UNAUTHORIZED_BODY = """
            {"type":"about:blank","title":"Unauthorized","status":401,"detail":"Missing or invalid X-API-Key header"}""";

    private final byte[] expectedKey;

    public ApiKeyFilter(@Value("${taskforge.security.api-key:}") String apiKey) {
        if (apiKey.isBlank()) {
            throw new IllegalStateException(
                    "API key is not configured; set the TASKFORGE_SECURITY_API_KEY environment variable");
        }
        if (apiKey.length() < MIN_LENGTH) {
            throw new IllegalStateException("API key must be at least " + MIN_LENGTH + " characters");
        }
        this.expectedKey = apiKey.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/actuator/health") || path.startsWith("/actuator/health/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String given = request.getHeader(HEADER);
        // equals ilk farklı karakterde durur; süre ölçülerek anahtar tahmin edilebilir
        if (given != null && MessageDigest.isEqual(expectedKey, given.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType("application/problem+json");
        response.getWriter().write(UNAUTHORIZED_BODY);
    }
}
