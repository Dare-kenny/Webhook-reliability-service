package io.github.darekenny.webhook_reliability_service.account;

import java.util.UUID;

import org.jooq.DSLContext;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.USERS;

/** Turns a GitHub sign-in into one of our users, creating the account the first time. */
@Service
public class Accounts implements OAuth2UserService<OAuth2UserRequest, OAuth2User> {

	private final DefaultOAuth2UserService github = new DefaultOAuth2UserService();

	private final DSLContext db;

	Accounts(DSLContext db) {
		this.db = db;
	}

	@Override
	public OAuth2User loadUser(OAuth2UserRequest request) {
		OAuth2User profile = this.github.loadUser(request);
		long githubId = ((Number) profile.getAttribute("id")).longValue();
		return new UserPrincipal(signIn(githubId, profile.getAttribute("login")), UserPrincipal.SIGNED_IN);
	}

	/** Matches on GitHub's number, because a login can be renamed and then taken by someone else. */
	public UUID signIn(long githubId, String login) {
		return this.db.insertInto(USERS)
			.set(USERS.ID, UUID.randomUUID())
			.set(USERS.GITHUB_ID, githubId)
			.set(USERS.GITHUB_LOGIN, login)
			.set(USERS.VERIFICATION_CODE, "wrs-verify-" + RandomText.ofBytes(24))
			.onConflict(USERS.GITHUB_ID)
			.doUpdate()
			.set(USERS.GITHUB_LOGIN, login)
			.returning(USERS.ID)
			.fetchSingle(USERS.ID);
	}

}
