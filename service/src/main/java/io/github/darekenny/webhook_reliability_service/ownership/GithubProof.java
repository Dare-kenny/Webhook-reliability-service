package io.github.darekenny.webhook_reliability_service.ownership;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Asks GitHub which repo a server is deployed from. Hosting companies record this there, and only they can
 * make a record in their own name. The user must be able to change that repo. */
@Component
public class GithubProof {

	/** The number of the company's GitHub App, which nobody else can use, and the addresses it hands out. */
	private record Host(long appId, String suffix) {
	}

	private static final List<Host> HOSTS = List.of(new Host(14658, ".onrender.com"));

	private static final int MAX_REPOS = 20;

	private static final int MAX_DEPLOYMENTS = 20;

	public enum Finding {

		PROVED, NO_REPOS_SHARED, NOT_FOUND

	}

	private final WebhookProperties.GithubApp app;

	private final RestClient http;

	GithubProof(WebhookProperties properties) {
		this.app = properties.proof().githubApp();
		var requests = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
		requests.setReadTimeout(Duration.ofSeconds(10));
		this.http = RestClient.builder().requestFactory(requests).build();
	}

	/** False until the owner of this service has registered a GitHub App. */
	public boolean ready() {
		return !this.app.clientId().isEmpty();
	}

	boolean supports(String host) {
		return ready() && hostOf(host) != null;
	}

	/** True for addresses given out by a known hosting company, whose DNS the user cannot change. */
	static boolean isHosted(String host) {
		return hostOf(host) != null;
	}

	private static Host hostOf(String host) {
		String name = host.toLowerCase(Locale.ROOT);
		return HOSTS.stream().filter(one -> name.endsWith(one.suffix())).findFirst().orElse(null);
	}

	/** GitHub asks the user, then sends them back to /github/callback with a code. */
	public String signInUrl(String state) {
		return UriComponentsBuilder.fromUriString(this.app.webUrl() + "/login/oauth/authorize")
			.queryParam("client_id", this.app.clientId())
			.queryParam("state", state)
			.toUriString();
	}

	/** Where a user chooses the repos to share. */
	public String chooseReposUrl() {
		return this.app.webUrl() + "/apps/" + this.app.name() + "/installations/new";
	}

	/** The token can only read, and is never saved. */
	public String token(String code) {
		JsonNode reply = this.http.post()
			.uri(this.app.webUrl() + "/login/oauth/access_token")
			.accept(MediaType.APPLICATION_JSON)
			.contentType(MediaType.APPLICATION_JSON)
			.body(Map.of("client_id", this.app.clientId(), "client_secret", this.app.clientSecret(), "code", code))
			.retrieve()
			.body(JsonNode.class);
		String token = (reply == null) ? "" : reply.path("access_token").asString("");
		if (token.isEmpty()) {
			// GitHub answers 200 even for a refusal.
			throw new RestClientException("GitHub gave no token");
		}
		return token;
	}

	public Finding find(String token, String host) {
		Host company = hostOf(host);
		List<JsonNode> repos = new ArrayList<>();
		boolean shared = false;
		for (JsonNode installation : get(token, "/user/installations?per_page=100").path("installations")) {
			shared = true;
			get(token, "/user/installations/{id}/repositories?per_page=100", installation.path("id").asLong())
				.path("repositories")
				.forEach(repos::add);
		}
		if (!shared) {
			return Finding.NO_REPOS_SHARED;
		}
		boolean proved = company != null && repos.stream()
			.filter(repo -> repo.path("permissions").path("push").asBoolean(false))
			.sorted(Comparator.comparing((JsonNode repo) -> repo.path("pushed_at").asString("")).reversed())
			.limit(MAX_REPOS)
			.anyMatch(repo -> runsAt(token, repo, company, host));
		return proved ? Finding.PROVED : Finding.NOT_FOUND;
	}

	private boolean runsAt(String token, JsonNode repo, Host company, String host) {
		String owner = repo.path("owner").path("login").asString("");
		String name = repo.path("name").asString("");
		return get(token, "/repos/{owner}/{repo}/deployments?per_page=100", owner, name).valueStream()
			.filter(deployment -> madeBy(company, deployment))
			.limit(MAX_DEPLOYMENTS)
			.anyMatch(deployment -> {
				JsonNode statuses = get(token, "/repos/{owner}/{repo}/deployments/{id}/statuses?per_page=100", owner,
						name, deployment.path("id").asLong());
				// Only the latest counts: an older one may describe a server that has since been replaced.
				return statuses.valueStream()
					.max(Comparator.comparingLong(status -> status.path("id").asLong()))
					.filter(status -> madeBy(company, status))
					.filter(status -> status.path("state").asString("").equals("success"))
					.filter(status -> host.equalsIgnoreCase(hostIn(status.path("environment_url").asString(""))))
					.isPresent();
			});
	}

	private static boolean madeBy(Host company, JsonNode record) {
		return record.path("performed_via_github_app").path("id").asLong(0) == company.appId();
	}

	private static String hostIn(String url) {
		try {
			return UriComponentsBuilder.fromUriString(url).build().getHost();
		}
		catch (IllegalArgumentException ex) {
			return null;
		}
	}

	/** One repo or company that refuses must not hide the others, so a refusal reads as nothing found. */
	private JsonNode get(String token, String path, Object... values) {
		try {
			JsonNode reply = this.http.get()
				.uri(this.app.apiUrl() + path, values)
				.headers(headers -> headers.setBearerAuth(token))
				.header("X-GitHub-Api-Version", "2022-11-28")
				.retrieve()
				.body(JsonNode.class);
			return (reply == null) ? JsonNodeFactory.instance.objectNode() : reply;
		}
		catch (HttpClientErrorException.Forbidden | HttpClientErrorException.NotFound ex) {
			return JsonNodeFactory.instance.objectNode();
		}
	}

}
