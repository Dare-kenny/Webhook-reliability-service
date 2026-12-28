package io.github.darekenny.webhook_reliability_service;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static io.github.darekenny.webhook_reliability_service.jooq.Tables.API_KEYS;
import static org.assertj.core.api.Assertions.assertThat;

/** Signs in through the real OAuth flow, with a small server standing in for GitHub. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountTests {

	private static HttpServer github;

	private static volatile long githubId;

	private static volatile String githubLogin;

	@Autowired
	JsonMapper json;

	@Autowired
	DSLContext db;

	@Value("${local.server.port}")
	int port;

	@DynamicPropertySource
	static void fakeGithub(DynamicPropertyRegistry registry) throws Exception {
		github = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		github.createContext("/authorize", exchange -> {
			var query = UriComponentsBuilder.fromUri(exchange.getRequestURI()).build().getQueryParams();
			String back = java.net.URLDecoder.decode(query.getFirst("redirect_uri"), StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Location", back + "?code=abc&state=" + query.getFirst("state"));
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
		github.createContext("/token", exchange -> reply(exchange, "{\"access_token\":\"t\",\"token_type\":\"bearer\"}"));
		github.createContext("/user",
				exchange -> reply(exchange, "{\"id\":" + githubId + ",\"login\":\"" + githubLogin + "\"}"));
		github.start();
		String url = "http://localhost:" + github.getAddress().getPort();
		String provider = "spring.security.oauth2.client.provider.github.";
		registry.add(provider + "authorization-uri", () -> url + "/authorize");
		registry.add(provider + "token-uri", () -> url + "/token");
		registry.add(provider + "user-info-uri", () -> url + "/user");
	}

	private static void reply(HttpExchange exchange, String body) throws java.io.IOException {
		exchange.getRequestBody().readAllBytes();
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.sendResponseHeaders(200, bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	@AfterAll
	static void stopGithub() {
		github.stop(0);
	}

	@Test
	void keyFromTheAccountPageWorksUntilItIsRevoked() throws Exception {
		Browser ada = signIn(newId(), "ada");
		JsonNode created = ada.call("POST", "/api/keys", Map.of("name", "laptop"), 201);
		String key = created.path("key").stringValue();

		assertThat(withKey("GET", "/api/me", key, 200).path("login").stringValue()).isEqualTo("ada");
		JsonNode listed = ada.call("GET", "/api/keys", null, 200);
		assertThat(listed.size()).isEqualTo(1);
		assertThat(listed.toString()).doesNotContain(key);
		assertThat(this.db.selectFrom(API_KEYS).fetch().toString()).as("only the hash is stored").doesNotContain(key);

		ada.call("DELETE", "/api/keys/" + created.path("id").stringValue(), null, 204);
		withKey("GET", "/api/me", key, 401);
	}

	@Test
	void renamedGithubUserKeepsTheirAccount() throws Exception {
		long id = newId();
		String before = signIn(id, "old").call("GET", "/api/me", null, 200).path("verificationCode").stringValue();
		JsonNode after = signIn(id, "new").call("GET", "/api/me", null, 200);
		assertThat(after.path("login").stringValue()).isEqualTo("new");
		assertThat(after.path("verificationCode").stringValue()).isEqualTo(before);

		// Someone else takes the old name.
		JsonNode other = signIn(newId(), "old").call("GET", "/api/me", null, 200);
		assertThat(other.path("verificationCode").stringValue()).isNotEqualTo(before);
	}

	@Test
	void keysCannotManageKeysOrBeRevokedByOthers() throws Exception {
		Browser ada = signIn(newId(), "ada");
		JsonNode created = ada.call("POST", "/api/keys", Map.of("name", "ci"), 201);
		String key = created.path("key").stringValue();

		withKey("GET", "/api/keys", key, 403);
		withKey("POST", "/api/keys", key, 403);
		signIn(newId(), "eve").call("DELETE", "/api/keys/" + created.path("id").stringValue(), null, 404);
		withKey("GET", "/api/me", key, 200);
	}

	@Test
	void otherSitesCannotUseTheSession() throws Exception {
		Browser ada = signIn(newId(), "ada");
		ada.csrf = false;
		ada.call("POST", "/api/keys", Map.of("name", "stolen"), 403);
		ada.csrf = true;
		// A bad header must not skip the CSRF check and then fall back to the session.
		ada.authorization = "Basic abc";
		ada.call("POST", "/api/keys", Map.of("name", "stolen"), 401);
	}

	@Test
	void signingOutEndsTheSession() throws Exception {
		Browser ada = signIn(newId(), "ada");
		ada.call("POST", "/logout", null, 302);
		ada.call("GET", "/api/me", null, 401);
	}

	/** Every request here reads the sign-in from the database, which is what lets it outlive a restart. */
	@Test
	void onlyAFinishedSignInIsKeptForAWeek() throws Exception {
		this.db.execute("delete from spring_session");
		new Browser().send("GET", "/oauth2/authorization/github", null);
		assertThat(sessionSeconds()).containsExactly(30 * 60);

		this.db.execute("delete from spring_session");
		Browser ada = signIn(newId(), "ada");
		assertThat(sessionSeconds()).containsExactly(7 * 24 * 60 * 60);
		this.db.execute("delete from spring_session");
		ada.call("GET", "/api/me", null, 401);
	}

	@Test
	void apiKeysAndPublicPagesCreateNoSessions() throws Exception {
		String key = signIn(newId(), "ada").call("POST", "/api/keys", Map.of("name", "ci"), 201).path("key").stringValue();
		this.db.execute("delete from spring_session");
		withKey("GET", "/api/me", key, 200);
		new Browser().send("GET", "/", null);
		assertThat(sessionSeconds()).isEmpty();
	}

	private java.util.List<Integer> sessionSeconds() {
		return this.db.fetch("select max_inactive_interval from spring_session").into(Integer.class);
	}

	@Test
	void dashboardPagesArePublicAndOtherPathsAreNot() throws Exception {
		Browser visitor = new Browser();
		// The stand-in files in src/test/resources/static, so that tests do not need the dashboard built.
		for (String page : java.util.List.of("/", "/servers/new", "/servers/1/setup", "/webhooks/1", "/reports/1",
				"/account", "/privacy")) {
			var response = visitor.send("GET", page, null);
			assertThat(response.body()).as(page).contains("stand-in dashboard");
			assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).as(page).contains("no-store");
		}
		var file = visitor.send("GET", "/assets/stand-in.js", null);
		assertThat(file.statusCode()).isEqualTo(200);
		assertThat(file.headers().allValues("Cache-Control")).containsExactly("max-age=31536000, public, immutable");
		visitor.call("GET", "/api/keys", null, 401);
		visitor.call("GET", "/actuator/info", null, 401);
		visitor.call("GET", "/unknown", null, 401);
	}

	private static long newId() {
		return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
	}

	private Browser signIn(long id, String login) throws Exception {
		githubId = id;
		githubLogin = login;
		Browser browser = new Browser();
		URI next = URI.create("http://localhost:" + this.port + "/oauth2/authorization/github");
		for (int hop = 0; hop < 3; hop++) { // To GitHub, back with a code, then to the account page.
			var response = browser.http.send(HttpRequest.newBuilder(next).build(), HttpResponse.BodyHandlers.ofString());
			assertThat(response.statusCode()).as(next.getPath() + " " + response.body()).isEqualTo(302);
			next = next.resolve(response.headers().firstValue("Location").orElseThrow());
		}
		assertThat(next.toString()).isEqualTo("http://localhost:" + this.port + "/");
		browser.send("GET", "/", null); // Loads the CSRF cookie, as opening the page does.
		return browser;
	}

	private JsonNode withKey(String method, String path, String key, int expected) throws Exception {
		Browser script = new Browser();
		script.authorization = "Bearer " + key;
		return script.call(method, path, method.equals("POST") ? Map.of("name", "x") : null, expected);
	}

	private class Browser {

		final CookieManager cookies = new CookieManager();

		final HttpClient http = HttpClient.newBuilder().cookieHandler(this.cookies).build();

		boolean csrf = true;

		String authorization;

		HttpResponse<String> send(String method, String path, Object body) throws Exception {
			var request = HttpRequest.newBuilder(URI.create("http://localhost:" + AccountTests.this.port + path))
				.header("Content-Type", "application/json")
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
						: HttpRequest.BodyPublishers.ofByteArray(AccountTests.this.json.writeValueAsBytes(body)));
			if (this.csrf) {
				this.cookies.getCookieStore()
					.getCookies()
					.stream()
					.filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
					.map(HttpCookie::getValue)
					.findFirst()
					.ifPresent(token -> request.header("X-XSRF-TOKEN", token));
			}
			if (this.authorization != null) {
				request.header("Authorization", this.authorization);
			}
			return this.http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		}

		JsonNode call(String method, String path, Object body, int expected) throws Exception {
			var response = send(method, path, body);
			assertThat(response.statusCode()).as(method + " " + path + " " + response.body()).isEqualTo(expected);
			return response.body().isEmpty() ? AccountTests.this.json.nullNode()
					: AccountTests.this.json.readTree(response.body());
		}

	}

}
