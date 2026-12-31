package io.github.darekenny.webhook_reliability_service.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Optional;

import io.github.darekenny.webhook_reliability_service.account.Accounts;
import io.github.darekenny.webhook_reliability_service.account.ApiKeys;
import io.github.darekenny.webhook_reliability_service.account.UserPrincipal;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.actuate.autoconfigure.web.server.ConditionalOnManagementPort;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

/** Paths are denied unless listed, so a new controller cannot be left open by accident. */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

	private static final Duration STAY_SIGNED_IN = Duration.ofDays(7);

	/** The Cloudflare Worker. It has one shared token and no user. */
	@Bean
	@Order(1)
	SecurityFilterChain worker(HttpSecurity http, WebhookProperties properties) {
		byte[] expected = properties.ingestToken().getBytes(StandardCharsets.UTF_8);
		return http.securityMatcher("/internal/**")
			.authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
			.addFilterBefore(new BearerFilter(token -> worker(expected, token)), AnonymousAuthenticationFilter.class)
			.exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(AbstractHttpConfigurer::disable)
			.build();
	}

	/** Prometheus cannot sign in, so its numbers are open, but only on an unpublished port of their own.
	 * Without that port, as online, this rule does not exist and the path is denied. */
	@Bean
	@Order(0)
	@ConditionalOnManagementPort(ManagementPortType.DIFFERENT)
	SecurityFilterChain numbers(HttpSecurity http) {
		return http.securityMatcher("/actuator/prometheus")
			.authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.build();
	}

	/** Users: an API key for scripts, or a GitHub sign-in for the dashboard. */
	@Bean
	@Order(2)
	SecurityFilterChain users(HttpSecurity http, Accounts accounts, ApiKeys keys) {
		return http
			.authorizeHttpRequests(requests -> requests.dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.FORWARD)
				.permitAll()
				.requestMatchers("/livez")
				.permitAll()
				.requestMatchers(HttpMethod.GET, DashboardConfig.PAGES)
				.permitAll()
				.requestMatchers(HttpMethod.GET, DashboardConfig.FILES)
				.permitAll()
				// A leaked key must not be able to create more keys.
				.requestMatchers("/api/keys/**")
				.hasRole(UserPrincipal.SIGNED_IN)
				// GitHub sends the browser back, so a key cannot finish this.
				.requestMatchers("/api/endpoints/*/github-proof", "/github/callback")
				.hasRole(UserPrincipal.SIGNED_IN)
				.requestMatchers("/api/**")
				.authenticated()
				.anyRequest()
				.denyAll())
			.addFilterBefore(new BearerFilter(key -> user(keys, key)), AnonymousAuthenticationFilter.class)
			.oauth2Login(login -> login.loginPage("/")
				.successHandler(stayingSignedIn())
				.failureUrl("/?error")
				.userInfoEndpoint(info -> info.userService(accounts)))
			.logout(logout -> logout.logoutSuccessUrl("/"))
			// CSRF abuses cookies that browsers attach by themselves. They never do that with this header.
			.csrf(csrf -> csrf.spa()
				.ignoringRequestMatchers(request -> request.getHeader(HttpHeaders.AUTHORIZATION) != null))
			.exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
			.requestCache(AbstractHttpConfigurer::disable)
			.headers(headers -> headers
				.contentSecurityPolicy(policy -> policy.policyDirectives("default-src 'self'; frame-ancestors 'none'")))
			.build();
	}

	/** Anyone can start to sign in, which creates a session. Those end after 30 minutes, so that visitors cannot
	 * fill the database. Only a finished sign-in lasts. */
	private static AuthenticationSuccessHandler stayingSignedIn() {
		return (request, response, user) -> {
			request.getSession().setMaxInactiveInterval((int) STAY_SIGNED_IN.toSeconds());
			response.sendRedirect("/");
		};
	}

	private static Optional<Authentication> worker(byte[] expected, String token) {
		// MessageDigest.isEqual takes the same time wherever the first wrong byte is.
		return MessageDigest.isEqual(expected, token.getBytes(StandardCharsets.UTF_8))
				? Optional.of(UsernamePasswordAuthenticationToken.authenticated("worker", null,
						AuthorityUtils.NO_AUTHORITIES))
				: Optional.empty();
	}

	private static Optional<Authentication> user(ApiKeys keys, String key) {
		return keys.findUser(key).map(id -> {
			var user = new UserPrincipal(id, UserPrincipal.API_KEY);
			return UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
		});
	}

}
