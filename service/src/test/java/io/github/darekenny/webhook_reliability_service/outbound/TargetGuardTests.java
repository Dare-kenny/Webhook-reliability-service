package io.github.darekenny.webhook_reliability_service.outbound;

import java.net.InetAddress;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class TargetGuardTests {

	@ParameterizedTest
	@ValueSource(strings = { "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1",
			"198.18.0.1", "192.0.0.1", "0.0.0.0", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fd00::1",
			"::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::", "2001:0:a00:1::" })
	void blocksPrivateAndReservedAddresses(String ip) throws Exception {
		assertThat(TargetGuard.isPublic(InetAddress.getByName(ip))).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "8.8.8.8", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "2001:4860:4860::8888" })
	void allowsPublicAddresses(String ip) throws Exception {
		assertThat(TargetGuard.isPublic(InetAddress.getByName(ip))).isTrue();
	}

}
