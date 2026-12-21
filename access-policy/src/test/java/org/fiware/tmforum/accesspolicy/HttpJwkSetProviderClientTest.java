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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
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

	/**
	 * An HTTP proxy that counts every request it receives and relays {@code CONNECT} tunnels, the only form netty's
	 * {@code HttpProxyHandler} sends, even for a plain-http target. Any other request is counted and answered 501.
	 */
	private static final class TunnelingProxy implements AutoCloseable {

		private static final String CONNECT = "CONNECT";
		private static final String HEADER_END = "\r\n\r\n";
		private static final byte[] ESTABLISHED = "HTTP/1.1 200 Connection established\r\n\r\n"
				.getBytes(StandardCharsets.US_ASCII);
		private static final byte[] NOT_IMPLEMENTED = "HTTP/1.1 501 Not Implemented\r\nContent-Length: 0\r\n\r\n"
				.getBytes(StandardCharsets.US_ASCII);
		private static final int MAX_HEADER_BYTES = 8192;
		private static final int END_OF_STREAM = -1;
		private static final String HOST_PORT_SEPARATOR = ":";

		private final ServerSocket server;
		private final AtomicInteger requests = new AtomicInteger();

		TunnelingProxy() throws IOException {
			server = new ServerSocket(EPHEMERAL_PORT, 0, InetAddress.getLoopbackAddress());
			Thread.ofVirtual().start(this::acceptLoop);
		}

		String address() {
			return server.getInetAddress().getHostAddress() + HOST_PORT_SEPARATOR + server.getLocalPort();
		}

		int requests() {
			return requests.get();
		}

		private void acceptLoop() {
			while (!server.isClosed()) {
				try {
					Socket client = server.accept();
					Thread.ofVirtual().start(() -> handle(client));
				} catch (IOException e) {
					return;
				}
			}
		}

		private void handle(Socket client) {
			try (client) {
				String head = readHead(client.getInputStream());
				requests.incrementAndGet();
				String[] requestLine = head.split(" ", 3);
				if (!CONNECT.equals(requestLine[0])) {
					client.getOutputStream().write(NOT_IMPLEMENTED);
					return;
				}
				int separator = requestLine[1].lastIndexOf(HOST_PORT_SEPARATOR);
				try (Socket target = new Socket(requestLine[1].substring(0, separator),
						Integer.parseInt(requestLine[1].substring(separator + 1)))) {
					client.getOutputStream().write(ESTABLISHED);
					Thread upstream = Thread.ofVirtual().start(() -> pump(client, target));
					pump(target, client);
					upstream.join();
				}
			} catch (IOException | InterruptedException e) {
				// the client closed the tunnel or the test ended; nothing to relay any more
			}
		}

		private static String readHead(InputStream in) throws IOException {
			ByteArrayOutputStream head = new ByteArrayOutputStream();
			int next;
			while (head.size() < MAX_HEADER_BYTES && (next = in.read()) != END_OF_STREAM) {
				head.write(next);
				if (head.toString(StandardCharsets.US_ASCII).endsWith(HEADER_END)) {
					break;
				}
			}
			return head.toString(StandardCharsets.US_ASCII);
		}

		private static void pump(Socket from, Socket to) {
			try {
				from.getInputStream().transferTo(to.getOutputStream());
				to.shutdownOutput();
			} catch (IOException e) {
				// one side closed; the other direction ends on its own
			}
		}

		@Override
		public void close() throws IOException {
			server.close();
		}
	}
}
