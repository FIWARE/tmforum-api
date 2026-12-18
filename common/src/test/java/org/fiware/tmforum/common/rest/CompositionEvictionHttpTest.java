package org.fiware.tmforum.common.rest;

import io.github.wistefan.mapping.JavaObjectMapper;
import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.runtime.server.EmbeddedServer;
import org.fiware.ngsi.model.EntityVO;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.accesspolicy.CompositionCache;
import org.fiware.tmforum.accesspolicy.CursorMemo;
import org.fiware.tmforum.accesspolicy.CompositionNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A {@code PATCH} or {@code DELETE} through {@link AbstractApiController} evicts the written id's composition node:
 * the API writes through an {@code EntityEventPublisher}, which bypasses the access-policy decorator.
 */
class CompositionEvictionHttpTest {

	private static final String ENTITIES = CharacterizationTestController.BASE_PATH
			+ CharacterizationTestController.ENTITIES_PATH;
	private static final String CACHE_SIZE = "1000";
	private static final Map<String, Object> PROPERTIES = Map.ofEntries(
			entry(ScriptedBroker.ENABLED_PROPERTY, "true"),
			entry(CharacterizationPolicyCarrier.ENABLED_PROPERTY, "true"),
			entry("micronaut.server.port", "-1"),
			entry("mapping.strictRelationships", "false"),
			entry("micronaut.caches.entities.maximum-size", CACHE_SIZE),
			entry("micronaut.caches.subscriptions.maximum-size", CACHE_SIZE),
			entry("micronaut.caches.decisions.maximum-size", CACHE_SIZE),
			entry("micronaut.caches." + CompositionCache.CACHE_NAME + ".maximum-size", CACHE_SIZE),
			entry("micronaut.caches." + CursorMemo.CACHE_NAME + ".maximum-size", CACHE_SIZE),
			entry(AccessPolicyProperties.ENABLED_PROPERTY, "true"),
			entry(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", "https://jwks.example.org/jwks"),
			entry(AccessPolicyProperties.PREFIX + ".jwt.issuer", "did:web:issuer.example"),
			entry(AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api"),
			entry(AccessPolicyProperties.PREFIX + ".pdp.url", "http://odrl-pap.example.org:8080"));
	private static final CompositionNode STALE = new CompositionNode(List.of(), List.of(), List.of());
	private static final CompositionNode FRESH = new CompositionNode(List.of(), List.of(), List.of());

	static Stream<Arguments> writes() {
		return Stream.of(
				Arguments.of("PATCH", (Function<String, HttpRequest<?>>) id -> HttpRequest.PATCH(ENTITIES + "/" + id,
						""), HttpStatus.OK),
				Arguments.of("DELETE", (Function<String, HttpRequest<?>>) id -> HttpRequest.DELETE(ENTITIES + "/" + id),
						HttpStatus.NO_CONTENT));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void anApiWriteEvictsTheCompositionNode(String method, Function<String, HttpRequest<?>> write,
			HttpStatus expected) {
		try (EmbeddedServer server = ApplicationContext.run(EmbeddedServer.class, PROPERTIES);
			 HttpClient client = HttpClient.create(server.getURL())) {
			ApplicationContext context = server.getApplicationContext();
			String id = "urn:ngsi-ld:" + CharacterizationEntity.TYPE + ":" + UUID.randomUUID();
			EntityVO stored = context.getBean(JavaObjectMapper.class).toEntityVO(new CharacterizationEntity(id));
			ScriptedBroker broker = context.getBean(ScriptedBroker.class);
			broker.answer("retrieveEntityById", args -> Mono.just(HttpResponse.ok(stored)));
			broker.answer("updateEntity", args -> Mono.just(HttpResponse.noContent()));
			broker.answer("removeEntityById", args -> Mono.just(HttpResponse.noContent()));
			CompositionCache cache = context.getBean(CompositionCache.class);
			ComposedReference reference = new ComposedReference(id, CharacterizationEntity.class);
			cache.node(reference, Mono.just(STALE)).block();

			HttpResponse<?> response = client.toBlocking().exchange(write.apply(id));

			assertEquals(expected, response.getStatus());
			assertSame(FRESH, cache.node(reference, Mono.just(FRESH)).block(),
					"The " + method + " must evict the node before it answers.");
		}
	}
}
