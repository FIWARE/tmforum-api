package org.fiware.tmforum.common.notification;

import com.sun.net.httpserver.HttpServer;
import io.micronaut.context.ApplicationContext;
import org.fiware.tmforum.accesspolicy.TunnelingProxy;
import org.fiware.tmforum.common.domain.subscription.Event;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests that hub delivery runs on its own {@code notifications} client: its proxy settings apply to delivery alone,
 * and without them the default client settings still do.
 */
class NotificationSenderClientTest {

	private static final String CALLBACK_PATH = "/callback";
	private static final String DEFAULT_PREFIX = "micronaut.http.client";
	private static final String NOTIFICATIONS_PREFIX = NotificationSender.SERVICE_PREFIX;
	private static final String PROXY_TYPE = ".proxy-type";
	private static final String PROXY_ADDRESS = ".proxy-address";
	private static final String HTTP = "http";
	private static final String DIRECT = "direct";
	private static final int NO_CONTENT = 204;
	private static final int NO_BODY = -1;
	private static final int EPHEMERAL_PORT = 0;
	private static final int DEFAULT_BACKLOG = 0;
	private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(10);

	private HttpServer hub;
	private final AtomicInteger hubRequests = new AtomicInteger();
	private TunnelingProxy proxy;

	@BeforeEach
	void start() throws IOException {
		hub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), EPHEMERAL_PORT),
				DEFAULT_BACKLOG);
		hub.createContext(CALLBACK_PATH, exchange -> {
			hubRequests.incrementAndGet();
			exchange.sendResponseHeaders(NO_CONTENT, NO_BODY);
			exchange.close();
		});
		hub.start();
		proxy = new TunnelingProxy();
	}

	@AfterEach
	void stop() throws IOException {
		hub.stop(0);
		proxy.close();
	}

	private static Stream<Arguments> clientSettings() {
		return Stream.of(
				Arguments.of("notifications service proxied", null, HTTP, true),
				// a proxy meant for other callers must not catch hub delivery
				Arguments.of("default proxied, notifications service direct", HTTP, DIRECT, false),
				Arguments.of("default proxied, no notifications service", HTTP, null, true));
	}

	@DisplayName("Hub delivery follows the notifications service's proxy settings, else the default client's.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("clientSettings")
	void deliveryFollowsTheNotificationsClientSettings(String name, String defaultProxyType,
			String notificationsProxyType, boolean proxied) {
		Map<String, Object> config = new HashMap<>();
		configureProxy(config, DEFAULT_PREFIX, defaultProxyType);
		configureProxy(config, NOTIFICATIONS_PREFIX, notificationsProxyType);
		URI callback = URI.create("http://" + hub.getAddress().getHostString() + ":" + hub.getAddress().getPort()
				+ CALLBACK_PATH);
		try (ApplicationContext context = ApplicationContext.run(config)) {
			context.getBean(NotificationSender.class)
					.deliverNotifications(List.of(new TMForumNotification(callback, new Event())))
					.block(DELIVERY_TIMEOUT);

			assertEquals(1, hubRequests.get(), "The hub should receive the notification exactly once.");
			assertEquals(proxied ? 1 : 0, proxy.requests(),
					String.format("Delivery should %s the proxy.", proxied ? "go through" : "bypass"));
		}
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
