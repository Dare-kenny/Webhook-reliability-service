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

	/** What GitHub says about shared repos and deployments, by path. Other paths answer 404. */
	private static final Map<String, String> githubApi = new java.util.concurrent.ConcurrentHashMap<>();

	private static FakeDns dns;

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
		github.createContext("/login/oauth/access_token",
				exchange -> reply(exchange, "{\"access_token\":\"app-token\",\"token_type\":\"bearer\"}"));
		github.createContext("/api/", exchange -> {
			String found = githubApi.get(exchange.getRequestURI().getPath().substring(4));
			boolean allowed = "Bearer app-token".equals(exchange.getRequestHeaders().getFirst("Authorization"));
			if (found == null || !allowed) {
				exchange.sendResponseHeaders(allowed ? 404 : 401, -1);
				exchange.close();
				return;
			}
			reply(exchange, found);
		});
		github.start();
		String url = "http://localhost:" + github.getAddress().getPort();
		dns = new FakeDns();
		registry.add("webhooks.proof.dns-server", dns::address);
		String app = "webhooks.proof.github-app.";
		registry.add(app + "name", () -> "proof-app");
		registry.add(app + "client-id", () -> "app-id");
		registry.add(app + "client-secret", () -> "app-secret");
		registry.add(app + "web-url", () -> url);
		registry.add(app + "api-url", () -> url + "/api");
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
		dns.close();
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

	private static final String SHOP = "https://my-shop.onrender.com/webhook";

	private static final String STATUS = """
			[{"id":1,"state":"in_progress","environment_url":"https://my-shop.onrender.com","performed_via_github_app":{"id":14658}},
			 {"id":2,"state":"success","environment_url":"https://my-shop.onrender.com","performed_via_github_app":{"id":14658}}]""";

	/** A repo that Render deploys to the shop's address. */
	private static void shareShopRepo() {
		githubApi.clear();
		githubApi.put("/user/installations", "{\"installations\":[{\"id\":7}]}");
		githubApi.put("/user/installations/7/repositories", """
				{"repositories":[{"name":"shop","owner":{"login":"ada"},"pushed_at":"2026-01-01T00:00:00Z",
				"permissions":{"pull":true,"push":true}}]}""");
		githubApi.put("/repos/ada/shop/deployments", "[{\"id\":5,\"performed_via_github_app\":{\"id\":14658}}]");
		githubApi.put("/repos/ada/shop/deployments/5/statuses", STATUS);
	}

	private JsonNode addServer(Browser browser, String target) throws Exception {
		return browser.call("POST", "/api/endpoints", Map.of("name", "shop", "targetUrl", target), 201);
	}

	private JsonNode onlyServer(Browser browser) throws Exception {
		return browser.call("GET", "/api/endpoints", null, 200).get(0);
	}

	/** Goes to GitHub and back, and returns where the user ends up. */
	private String proveWithGithub(Browser browser, JsonNode server) throws Exception {
		String url = browser.call("POST", "/api/endpoints/" + server.path("id").stringValue() + "/github-proof", null, 200)
			.path("url")
			.stringValue();
		assertThat(url).contains("/login/oauth/authorize?client_id=app-id&state=");
		return callback(browser, "?code=abc&state=" + url.substring(url.indexOf("state=") + 6));
	}

	private String callback(Browser browser, String query) throws Exception {
		var response = browser.send("GET", "/github/callback" + query, null);
		assertThat(response.statusCode()).as(response.body()).isEqualTo(302);
		return response.headers().firstValue("Location").orElseThrow().replaceFirst("^http://localhost:" + this.port, "");
	}

	@Test
	void githubProvesAServerDeployedFromTheUsersRepo() throws Exception {
		shareShopRepo();
		Browser ada = signIn(newId(), "ada");
		JsonNode server = addServer(ada, SHOP);
		assertThat(server.path("proofs").toString()).isEqualTo("[\"GITHUB\",\"FILE\"]");
		assertThat(proveWithGithub(ada, server)).isEqualTo("/servers/" + server.path("id").stringValue() + "/tests");
		assertThat(onlyServer(ada).path("verifiedAt").isNull()).isFalse();
		assertThat(onlyServer(ada).path("proofRanOut").booleanValue()).isFalse();

		// This proof cannot be looked up again without the user, so it runs out.
		this.db.execute("update endpoints set verified_at = now() - interval '31 days' where id = ?::uuid",
				server.path("id").stringValue());
		assertThat(onlyServer(ada).path("proofRanOut").booleanValue()).isTrue();
		String runs = "/api/endpoints/" + server.path("id").stringValue() + "/attack-runs";
		assertThat(ada.call("POST", runs, run(), 409).path("detail").stringValue()).contains("30 days");
	}

	private static Map<String, Object> run() {
		return Map.of("testServer", true, "event", Map.of("body", "{\"ref\":\"a\"}"), "referencePath", "/ref");
	}

	/** Each of these is a way to claim somebody else's server. */
	@Test
	void githubRecordsThatProveNothingAreRefused() throws Exception {
		Browser eve = signIn(newId(), "eve");
		JsonNode server = addServer(eve, SHOP);
		String statuses = "/repos/ada/shop/deployments/5/statuses";
		String repos = "/user/installations/7/repositories";
		Map<String, Runnable> cheats = Map.of(
				"can only read the repo", () -> githubApi.computeIfPresent(repos, (k, v) -> v.replace("\"push\":true", "\"push\":false")),
				"wrote the record with another app", () -> githubApi.put(statuses, STATUS.replace("14658", "999")),
				"wrote the record without an app", () -> githubApi.put(statuses, STATUS.replace("{\"id\":14658}", "null")),
				"has a similar address", () -> githubApi.put(statuses, STATUS.replace("my-shop.", "not-my-shop.")),
				"hides the address in a longer one", () -> githubApi.put(statuses, STATUS.replace("my-shop.onrender.com", "eve.test/my-shop.onrender.com")),
				"used to have the address", () -> githubApi.put(statuses, STATUS.replace("[{", "[{\"id\":3,\"state\":\"inactive\"},{")),
				"never finished deploying", () -> githubApi.put(statuses, STATUS.replace("success", "failure")));
		for (var cheat : cheats.entrySet()) {
			shareShopRepo();
			cheat.getValue().run();
			assertThat(proveWithGithub(eve, server)).as(cheat.getKey()).endsWith("?github=not-found");
			assertThat(onlyServer(eve).path("verifiedAt").isNull()).as(cheat.getKey()).isTrue();
		}
	}

	@Test
	void githubAsksWhichReposToShareTheFirstTime() throws Exception {
		shareShopRepo();
		String shared = githubApi.put("/user/installations", "{\"installations\":[]}");
		Browser ada = signIn(newId(), "ada");
		JsonNode server = addServer(ada, SHOP);
		String next = proveWithGithub(ada, server);
		assertThat(next).contains("/apps/proof-app/installations/new?state=");
		githubApi.put("/user/installations", shared);
		assertThat(callback(ada, "?code=abc&state=" + next.substring(next.indexOf("state=") + 6))).endsWith("/tests");
		assertThat(onlyServer(ada).path("verifiedAt").isNull()).isFalse();
	}

	@Test
	void aGithubTripBelongsToTheBrowserThatStartedIt() throws Exception {
		shareShopRepo();
		Browser ada = signIn(newId(), "ada");
		String start = "/api/endpoints/" + addServer(ada, SHOP).path("id").stringValue() + "/github-proof";
		assertThat(callback(ada, "?code=abc&state=guess")).isEqualTo("/");
		String url = ada.call("POST", start, null, 200).path("url").stringValue();
		String state = url.substring(url.indexOf("state=") + 6);

		Browser eve = signIn(newId(), "eve");
		eve.call("POST", start, null, 404);
		assertThat(callback(eve, "?code=abc&state=" + state)).isEqualTo("/");
		assertThat(callback(ada, "?error=access_denied&state=" + state)).endsWith("?github=stopped");
		assertThat(callback(ada, "?code=abc&state=" + state)).as("a state works once").isEqualTo("/");
		assertThat(onlyServer(ada).path("verifiedAt").isNull()).isTrue();

		String key = ada.call("POST", "/api/keys", Map.of("name", "ci"), 201).path("key").stringValue();
		withKey("POST", start, key, 403);
		new Browser().call("GET", "/github/callback", null, 401);
	}

	@Test
	void dnsProvesADomainAndIsCheckedAgainBeforeEveryRun() throws Exception {
		Browser ada = signIn(newId(), "ada");
		String code = ada.call("GET", "/api/me", null, 200).path("verificationCode").stringValue();
		JsonNode server = addServer(ada, "https://pay.example.test/webhook");
		assertThat(server.path("proofs").toString()).isEqualTo("[\"DNS\",\"FILE\"]");
		String path = "/api/endpoints/" + server.path("id").stringValue();
		String verify = path + "/verify?method=DNS";
		String record = "_webhook-reliability.pay.example.test";

		// The parent domain may belong to someone else.
		dns.records.put("_webhook-reliability.example.test", java.util.List.of(code));
		assertThat(ada.call("POST", verify, null, 422).path("detail").stringValue()).contains("no TXT record at " + record);
		dns.records.put(record, java.util.List.of("someone-else"));
		assertThat(ada.call("POST", verify, null, 422).path("detail").stringValue()).contains("does not hold your code");
		dns.records.put(record, java.util.List.of("someone-else", code));
		assertThat(ada.call("POST", verify, null, 200).path("verifiedAt").isNull()).isFalse();
		ada.call("POST", path + "/verify?method=GITHUB", null, 400);

		ada.call("PUT", path + "/signature", Map.of("method", "NONE"), 200);
		dns.records.remove(record);
		String run = ada.call("POST", path + "/attack-runs", run(), 202).path("id").stringValue();
		JsonNode report = null;
		for (int i = 0; i < 100 && (report == null || report.path("status").stringValue().equals("RUNNING")); i++) {
			Thread.sleep(50);
			report = ada.call("GET", "/api/attack-runs/" + run, null, 200);
		}
		assertThat(report.path("problem").stringValue()).contains("no TXT record");
		assertThat(report.path("results").size()).isZero();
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
