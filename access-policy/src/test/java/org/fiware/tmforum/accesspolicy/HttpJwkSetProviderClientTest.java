package org.fiware.tmforum.accesspolicy;

import com.nimbusds.jose.jwk.JWKSet;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.fiware.tmforum.accesspolicy.TestTokens.ISSUER;
import static org.fiware.tmforum.accesspolicy.TestTokens.RSA_KEY;
import static org.fiware.tmforum.accesspolicy.TestTokens.publicSet;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests that the key-set fetch runs on its own {@code jwks} client: its proxy settings apply to the fetch alone, and
 * without them the default client settings still do.
 */
class HttpJwkSetProviderClientTest {

	private static final String JWKS_PATH = "/jwks";
	private static final String DEFAULT_PREFIX = "micronaut.http.client";
	private static final String JWKS_PREFIX = HttpJwkSetProvider.SERVICE_PREFIX;
	private static final String PROXY_TYPE = ".proxy-type";
	private static final String PROXY_ADDRESS = ".proxy-address";
	private static final String HTTP = "http";
	private static final String DIRECT = "direct";
	private static final int OK = 200;
	private static final int EPHEMERAL_PORT = 0;
	private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(10);

	private HttpServer origin;
	private final AtomicInteger originRequests = new AtomicInteger();
	private TunnelingProxy proxy;

	@BeforeEach
	void start() throws IOException {
		origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), EPHEMERAL_PORT), 0);
		origin.createContext(JWKS_PATH, exchange -> {
			originRequests.incrementAndGet();
			byte[] body = publicSet(RSA_KEY).toString().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/jwk-set+json");
			exchange.sendResponseHeaders(OK, body.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		origin.start();
		proxy = new TunnelingProxy();
	}

	@AfterEach
	void stop() throws IOException {
		origin.stop(0);
		proxy.close();
	}

	private static Stream<Arguments> clientSettings() {
		return Stream.of(
				Arguments.of("jwks service proxied", DIRECT, HTTP, true),
				// the ticket's scenario: a proxy meant for other callers must not catch the key-set fetch
				Arguments.of("default proxied, jwks service direct", HTTP, DIRECT, false),
				Arguments.of("default proxied, no jwks service", HTTP, null, true));
	}

	@DisplayName("The key-set fetch follows the jwks service's proxy settings, else the default client's.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("clientSettings")
	void fetchFollowsTheJwksClientSettings(String name, String defaultProxyType, String jwksProxyType,
			boolean proxied) {
		Map<String, Object> config = enabledConfig();
		configureProxy(config, DEFAULT_PREFIX, defaultProxyType);
		configureProxy(config, JWKS_PREFIX, jwksProxyType);
		try (ApplicationContext context = ApplicationContext.run(config)) {
			JWKSet fetched = context.getBean(JwkSetProvider.class).current().block(FETCH_TIMEOUT);

			assertEquals(publicSet(RSA_KEY).toJSONObject(), fetched.toJSONObject(), "The origin's key set should be served.");
			assertEquals(1, originRequests.get(), "The key set should be fetched from the origin exactly once.");
			assertEquals(proxied ? 1 : 0, proxy.requests(),
					String.format("The fetch should %s the proxy.", proxied ? "go through" : "bypass"));
		}
	}

	private Map<String, Object> enabledConfig() {
		Map<String, Object> config = new HashMap<>(TestCaches.ENABLED_CACHES);
		config.putAll(Map.of(
				AccessPolicyProperties.ENABLED_PROPERTY, "true",
				AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", "http://" + origin.getAddress().getHostString() + ":"
						+ origin.getAddress().getPort() + JWKS_PATH,
				AccessPolicyProperties.PREFIX + ".jwt.issuer", ISSUER,
				AccessPolicyProperties.PREFIX + ".jwt.audience", TestTokens.AUDIENCE,
				AccessPolicyProperties.PREFIX + ".pdp.url", AccessPolicyPropertiesTest.VALID_PDP_URL));
		return config;
	}

	// only an http proxy gets an address; a direct one names none, as a deployment opting out would
	private void configureProxy(Map<String, Object> config, String prefix, String proxyType) {
		if (proxyType == null) {
			return;
		}
		config.put(prefix + PROXY_TYPE, proxyType);
		if (HTTP.equals(proxyType)) {
			config.put(prefix + PROXY_ADDRESS, proxy.address());
		}
	}
}
