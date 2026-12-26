package io.github.darekenny.webhook_reliability_service.config;

import java.io.IOException;
import java.util.Optional;
import java.util.function.Function;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Signs in a request that has an Authorization header. A wrong token stops here with 401 instead of
 * falling back to the browser session, which SecurityConfig relies on when it skips the CSRF check.
 */
class BearerFilter extends OncePerRequestFilter {

	private static final String BEARER = "Bearer ";

	private final Function<String, Optional<Authentication>> tokens;

	BearerFilter(Function<String, Optional<Authentication>> tokens) {
		this.tokens = tokens;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header != null) {
			Optional<Authentication> caller = header.startsWith(BEARER)
					? this.tokens.apply(header.substring(BEARER.length())) : Optional.empty();
			if (caller.isEmpty()) {
				response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
				return;
			}
			SecurityContext context = SecurityContextHolder.createEmptyContext();
			context.setAuthentication(caller.get());
			SecurityContextHolder.setContext(context);
		}
		chain.doFilter(request, response);
	}

}
