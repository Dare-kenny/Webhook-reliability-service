package io.github.darekenny.webhook_reliability_service.delivery;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

import io.github.darekenny.webhook_reliability_service.config.WebhookProperties;
import org.springframework.stereotype.Component;

/**
 * Refuses targets on private networks (SSRF protection). It runs on every attempt because a host
 * name can be pointed somewhere else after the endpoint was created.
 */
@Component
class TargetGuard {

	private final boolean allowPrivate;

	TargetGuard(WebhookProperties properties) {
		this.allowPrivate = properties.delivery().allowPrivateTargets();
	}

	static class BlockedTargetException extends Exception {

		BlockedTargetException() {
			super("the target is a private or reserved address");
		}

	}

	void check(URI target) throws UnknownHostException, BlockedTargetException {
		if (this.allowPrivate) {
			return;
		}
		// Every address must be public, because the HTTP client may connect to any of them.
		for (InetAddress address : InetAddress.getAllByName(target.getHost())) {
			if (!isPublic(address)) {
				throw new BlockedTargetException();
			}
		}
	}

	static boolean isPublic(InetAddress address) {
		if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
				|| address.isSiteLocalAddress() || address.isMulticastAddress()) {
			return false;
		}
		byte[] ip = address.getAddress();
		int first = ip[0] & 0xff;
		int second = ip[1] & 0xff;
		if (address instanceof Inet6Address) {
			// Only 2000::/3 is public. Inside it, 2002::/16 (6to4) and 2001:0::/32 (Teredo) can wrap a
			// private IPv4 address.
			boolean wrapsIpv4 = (first == 0x20 && second == 0x02)
					|| (first == 0x20 && second == 0x01 && ip[2] == 0 && ip[3] == 0);
			return (first & 0xe0) == 0x20 && !wrapsIpv4;
		}
		boolean carrierNat = first == 100 && (second & 0xc0) == 64; // 100.64.0.0/10
		boolean benchmark = first == 198 && (second == 18 || second == 19); // 198.18.0.0/15
		boolean ietfReserved = first == 192 && second == 0 && ip[2] == 0; // 192.0.0.0/24
		return first != 0 && first < 224 && !carrierNat && !benchmark && !ietfReserved;
	}

}
