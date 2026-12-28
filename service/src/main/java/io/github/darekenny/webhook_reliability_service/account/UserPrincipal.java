package io.github.darekenny.webhook_reliability_service.account;

import java.io.Serializable;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.user.OAuth2User;

/**
 * The caller, whether they signed in with GitHub or sent an API key. Controllers only need the id.
 * Serializable because it is saved with the browser session.
 */
public record UserPrincipal(UUID id, String role) implements OAuth2User, Serializable {

	/** Signed in through the browser. Only this role can manage API keys. */
	public static final String SIGNED_IN = "SIGNED_IN";

	public static final String API_KEY = "API_KEY";

	@Override
	public Map<String, Object> getAttributes() {
		return Map.of();
	}

	@Override
	public Collection<? extends GrantedAuthority> getAuthorities() {
		return List.of(new SimpleGrantedAuthority("ROLE_" + this.role));
	}

	@Override
	public String getName() {
		return this.id.toString();
	}

}
