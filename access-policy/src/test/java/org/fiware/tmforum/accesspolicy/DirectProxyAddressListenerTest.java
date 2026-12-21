package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.http.client.ServiceHttpClientConfiguration;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests that {@code proxy-type: direct} on any named client bypasses a proxied default client, while a proxied
 * service keeps the inherited address.
 */
class DirectProxyAddressListenerTest {

	private static final String DEFAULT_PREFIX = "micronaut.http.client";
	private static final String SERVICES_PREFIX = "micronaut.http.services.";
	private static final String PROXY_TYPE = ".proxy-type";
	private static final String PROXY_ADDRESS = ".proxy-address";
	private static final String PROXY_HOST = "proxy.example.org";
	private static final int PROXY_PORT = 3128;
	private static final String TARGET_HOST = "target.example.org";
	private static final int TARGET_PORT = 80;
	private static final boolean PLAIN_HTTP = false;
	// a client of no access-policy bean, standing in for those of other modules (ngsi, notifications, ...)
	private static final String UNRELATED_SERVICE_ID = "unrelated";

	private static Stream<Arguments> services() {
		Proxy inherited = new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(PROXY_HOST, PROXY_PORT));
		return Stream.of(HttpJwkSetProvider.SERVICE_ID, PolicyDecisionPoint.SERVICE_ID, UNRELATED_SERVICE_ID)
				.flatMap(serviceId -> Stream.of(
						Arguments.of(serviceId, Proxy.Type.DIRECT, Proxy.NO_PROXY),
						Arguments.of(serviceId, Proxy.Type.HTTP, inherited)));
	}

	@DisplayName("A direct service drops the default proxy address, a proxied one keeps it.")
	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("services")
	void serviceProxyTypeDecidesOverTheDefaultAddress(String serviceId, Proxy.Type serviceProxyType, Proxy expected) {
		Map<String, Object> config = new HashMap<>(TestCaches.ENABLED_CACHES);
		config.putAll(Map.of(
				AccessPolicyProperties.ENABLED_PROPERTY, "true",
				AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", "https://jwks.example.org/jwks",
				AccessPolicyProperties.PREFIX + ".jwt.issuer", TestTokens.ISSUER,
				AccessPolicyProperties.PREFIX + ".jwt.audience", TestTokens.AUDIENCE,
				AccessPolicyProperties.PREFIX + ".pdp.url", AccessPolicyPropertiesTest.VALID_PDP_URL,
				DEFAULT_PREFIX + PROXY_TYPE, Proxy.Type.HTTP.name(),
				DEFAULT_PREFIX + PROXY_ADDRESS, PROXY_HOST + ":" + PROXY_PORT,
				SERVICES_PREFIX + serviceId + PROXY_TYPE, serviceProxyType.name()));
		try (ApplicationContext context = ApplicationContext.run(config)) {
			ServiceHttpClientConfiguration service = context.getBean(ServiceHttpClientConfiguration.class,
					Qualifiers.byName(serviceId));

			assertEquals(expected, service.resolveProxy(PLAIN_HTTP, TARGET_HOST, TARGET_PORT),
					"The service's proxy type should decide how its requests leave.");
		}
	}
}
