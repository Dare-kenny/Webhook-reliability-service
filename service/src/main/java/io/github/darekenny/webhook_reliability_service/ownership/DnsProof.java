package io.github.darekenny.webhook_reliability_service.ownership;

import java.net.URI;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.InitialDirContext;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.stereotype.Component;

/** Looks for the user's code in a TXT record. The record is for the exact host name, because a parent domain
 * may be shared by many customers of a hosting company. */
@Component
public class DnsProof {

	public static final String PREFIX = "_webhook-reliability";

	/** A name with a dot that does not end in a number, which rules out IP addresses and localhost.
	 * The endings listed here exist only on private networks. */
	private static final Pattern DOMAIN = Pattern
		.compile("(?i)(?!.*\\.(internal|local|localhost)$)[A-Za-z0-9.-]+\\.[A-Za-z][A-Za-z0-9-]*");

	private final String server;

	DnsProof(WebhookProperties properties) {
		this.server = properties.proof().dnsServer();
	}

	boolean supports(String host) {
		return DOMAIN.matcher(host).matches();
	}

	Optional<String> findProblem(URI target, String code) {
		String name = PREFIX + "." + target.getHost();
		try {
			List<String> records = lookUp(name);
			// Several records may share the name, so that teammates can each add theirs.
			return records.contains(code) ? Optional.empty() : Optional.of(records.isEmpty()
					? "There is no TXT record at " + name + " yet. A new record can take a few minutes to appear"
					: "The TXT record at " + name + " does not hold your code");
		}
		catch (NamingException ex) {
			return Optional.of("Could not look up " + name + ". Try again in a minute");
		}
	}

	private List<String> lookUp(String name) throws NamingException {
		var settings = new Hashtable<String, String>();
		settings.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
		// Without a server in it, this means the computer's own DNS servers.
		settings.put(Context.PROVIDER_URL, "dns:" + (this.server.isEmpty() ? "" : "//" + this.server));
		settings.put("com.sun.jndi.dns.timeout.initial", "2000");
		settings.put("com.sun.jndi.dns.timeout.retries", "2");
		var dns = new InitialDirContext(settings);
		try {
			Attribute found = dns.getAttributes(name, new String[] { "TXT" }).get("TXT");
			List<String> texts = new ArrayList<>();
			for (int i = 0; found != null && i < found.size(); i++) {
				texts.add(found.get(i).toString().replace("\"", "").strip());
			}
			return texts;
		}
		catch (NameNotFoundException ex) {
			return List.of();
		}
		finally {
			dns.close();
		}
	}

}
