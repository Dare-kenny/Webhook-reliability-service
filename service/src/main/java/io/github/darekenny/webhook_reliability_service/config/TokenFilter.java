package io.github.darekenny.webhook_reliability_service.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Checks a bearer token on every request except health. Paths are denied by default, so a new
 * controller cannot be left open by accident.
 */
@Component
class TokenFilter extends OncePerRequestFilter {

	private final byte[] ingest;

	private final byte[] admin;

	TokenFilter(WebhookProperties properties) {
		this.ingest = bearer(properties.ingestToken());
		this.admin = bearer(properties.adminToken());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String path = request.getRequestURI();
		if (path.equals("/actuator/health") || path.equals("/actuator/health/liveness")
				|| path.equals("/actuator/health/readiness")) {
			chain.doFilter(request, response);
			return;
		}
		byte[] expected = path.startsWith("/internal/") ? this.ingest : this.admin;
		String given = request.getHeader("Authorization");
		// MessageDigest.isEqual takes the same time wherever the first wrong byte is.
		if (given == null || !MessageDigest.isEqual(expected, given.getBytes(StandardCharsets.UTF_8))) {
			response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
			return;
		}
		chain.doFilter(request, response);
	}

	private static byte[] bearer(String token) {
		return ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
	}

}
