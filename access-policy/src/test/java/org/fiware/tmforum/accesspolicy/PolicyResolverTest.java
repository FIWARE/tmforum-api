package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.fiware.tmforum.accesspolicy.PolicyResolver.MAX_COMPOSITION_DEPTH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests the composition walk of {@link PolicyResolver}: the union over composed entities, uid collisions across them,
 * the depth limit, cycles and diamonds, how missing or failing composed entities count, and the per-node cache.
 */
class PolicyResolverTest {

	static final String NODE_TYPE = "node";
	static final String BROKEN_TYPE = "broken";
	private static final String ROOT = "urn:ngsi-ld:node:root";
	private static final String A = "urn:ngsi-ld:node:a";
	private static final String B = "urn:ngsi-ld:node:b";
	private static final String C = "urn:ngsi-ld:node:c";
	private static final String SHARED = "urn:ngsi-ld:node:shared";
	private static final String ROOT_UID = "urn:policy:root";
	private static final String A_UID = "urn:policy:a";
	private static final String B_UID = "urn:policy:b";
	private static final String C_UID = "urn:policy:c";
	private static final String SHARED_UID = "urn:policy:shared";
	private static final String LEAF_UID = "urn:policy:leaf";
	private static final String BODY = "body-one";
	private static final String OTHER_BODY = "body-two";
	private static final String POLICY_LOCATION = "accessPolicy[0]";
	private static final String CHAIN_PREFIX = "urn:ngsi-ld:node:chain-";

	/** A governed test entity carrying {@code policies} and composed of {@code children}. */
	record Node(String id, List<Object> policies, List<ComposedReference> children) {
	}

	/** A governed test entity whose carrier throws in {@code carriedPolicies}, or in {@code composedOf}. */
	record Broken(String id, boolean inComposition) {
	}

	record Ungoverned(String id) {
	}

	/** A stored id whose read throws instead of returning a {@code Mono}. */
	record ThrowOnRead(RuntimeException exception) {
	}

	static final class NodeCarrier implements PolicyCarrier<Node> {

		@Override
		public Class<Node> carriedType() {
			return Node.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(NODE_TYPE);
		}

		@Override
		public URI id(Node entity) {
			return URI.create(entity.id());
		}

		@Override
		public boolean hasOwnType(Node entity, URI id) {
			return true;
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Node entity) {
			// a CarriedPolicy element keeps its own binding, so a legacy one can be composed
			return IntStream.range(0, entity.policies().size())
					.mapToObj(i -> entity.policies().get(i) instanceof CarriedPolicy carried ? carried
							: new CarriedPolicy("accessPolicy[" + i + "]", entity.policies().get(i),
									PolicyBinding.ACCESS_POLICY))
					.toList();
		}

		@Override
		public List<ComposedReference> composedOf(Node entity) {
			return entity.children();
		}
	}

	static final class BrokenCarrier implements PolicyCarrier<Broken> {

		@Override
		public Class<Broken> carriedType() {
			return Broken.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(BROKEN_TYPE);
		}

		@Override
		public URI id(Broken entity) {
			return URI.create(entity.id());
		}

		@Override
		public boolean hasOwnType(Broken entity, URI id) {
			return true;
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Broken entity) {
			if (!entity.inComposition()) {
				throw new IllegalStateException("broken policy walk");
			}
			return List.of();
		}

		@Override
		public List<ComposedReference> composedOf(Broken entity) {
			if (entity.inComposition()) {
				throw new IllegalStateException("broken composition walk");
			}
			return List.of();
		}
	}

	private final Map<String, Object> store = new HashMap<>();
	private final Map<Object, Object> cached = new HashMap<>();
	private CompositionCache compositionCache;
	private EntityRepository delegate;
	private PolicyResolver resolver;
	private AccessPolicyProperties properties;
	private Logger logger;
	private ListAppender<ILoggingEvent> appender;

	@BeforeEach
	void setUp() {
		delegate = mock(EntityRepository.class);
		when(delegate.get(any(), any())).thenAnswer(invocation -> {
			Object stored = store.get(invocation.getArgument(0, URI.class).toString());
			if (stored instanceof ThrowOnRead(RuntimeException exception)) {
				throw exception;
			}
			return stored instanceof Throwable error ? Mono.error(error) : Mono.justOrEmpty(stored);
		});
		compositionCache = TestCaches.compositionCache(cached);
		properties = new AccessPolicyProperties();
		resolver = new PolicyResolver(delegate, new PolicyCarriers(List.of(new NodeCarrier(), new BrokenCarrier())),
				compositionCache, properties);
		logger = (Logger) LoggerFactory.getLogger(PolicyResolver.class);
		appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
	}

	@AfterEach
	void tearDown() {
		logger.detachAppender(appender);
	}

	/** A readable catalog policy; {@code body} tells two bodies under one uid apart. */
	static Map<String, Object> policy(String uid, String body) {
		return Map.of(
				"@context", "http://www.w3.org/ns/odrl.jsonld",
				"odrl:uid", uid,
				"permission", List.of(Map.of("action", "read", "dspace:scope", "catalog",
						"constraint", Map.of("leftOperand", "vc:country", "operator", "eq", "rightOperand", body))));
	}

	static Map<String, Object> policy(String uid) {
		return policy(uid, BODY);
	}

	private static Node node(String id, List<Object> policies, String... children) {
		return new Node(id, policies, Arrays.stream(children).map(child -> new ComposedReference(child, Node.class))
				.toList());
	}

	private static Node node(String id, String... children) {
		return node(id, List.of(), children);
	}

	private static String composed(String referringId, String location) {
		return referringId + "#" + location;
	}

	private ResolvedPolicies resolve(Object root, String id, List<?> stored) {
		stored.forEach(entity -> store.put(switch (entity) {
			case Node node -> node.id();
			case Broken broken -> broken.id();
			default -> throw new IllegalArgumentException("unknown fixture " + entity);
		}, entity));
		return resolver.resolve(root, URI.create(id), PolicyAction.READ).block();
	}

	private ResolvedPolicies resolve(Node root, List<?> stored) {
		return resolve(root, root.id(), stored);
	}

	/** A policy with a rule for each action. */
	private static Map<String, Object> forBothActions(String uid) {
		Map<String, Object> constraint = Map.of("leftOperand", "vc:country", "operator", "eq", "rightOperand", BODY);
		return Map.of("@context", "http://www.w3.org/ns/odrl.jsonld", "odrl:uid", uid,
				"permission", List.of(
						Map.of("action", "read", "dspace:scope", "catalog", "constraint", constraint),
						Map.of("action", "use", "dspace:scope", "contract.negotiation", "constraint", constraint)));
	}

	private static Stream<Arguments> composedLegacyBinding() {
		return Stream.of(
				Arguments.of(PolicyAction.READ, true, Set.of(ROOT_UID, A_UID)),
				Arguments.of(PolicyAction.USE, true, Set.of(ROOT_UID)),
				Arguments.of(PolicyAction.READ, false, Set.of(ROOT_UID)),
				Arguments.of(PolicyAction.USE, false, Set.of(ROOT_UID)));
	}

	/** Like a specification's {@code authorizationPolicy} characteristic below an offering. */
	@ParameterizedTest(name = "{0}, legacy-bindings {1}")
	@MethodSource("composedLegacyBinding")
	void aComposedLegacyBindingKeepsItsBindingThroughTheWalk(PolicyAction action, boolean legacyBindings,
			Set<String> expected) {
		properties.setLegacyBindings(legacyBindings);
		store.put(A, node(A, List.of(new CarriedPolicy(POLICY_LOCATION, forBothActions(A_UID),
				PolicyBinding.LEGACY_VISIBILITY))));
		Node root = node(ROOT, List.of(forBothActions(ROOT_UID)), A);

		ResolvedPolicies resolved = resolver.resolve(root, URI.create(ROOT), action).block();

		assertEquals(List.of(), resolved.unreadable());
		assertEquals(expected, resolved.policies().keySet());
	}

	private List<String> logged(Level level) {
		return appender.list.stream().filter(event -> event.getLevel() == level)
				.map(ILoggingEvent::getFormattedMessage).toList();
	}

	private static Stream<Arguments> compositions() {
		return Stream.of(
				Arguments.of("no references", node(ROOT, List.of(policy(ROOT_UID))), List.of(), List.of(ROOT_UID)),
				Arguments.of("nothing anywhere", node(ROOT, A), List.of(node(A)), List.of()),
				Arguments.of("own policy only", node(ROOT, List.of(policy(ROOT_UID)), A), List.of(node(A)),
						List.of(ROOT_UID)),
				Arguments.of("inherited only", node(ROOT, A), List.of(node(A, List.of(policy(A_UID)))),
						List.of(A_UID)),
				Arguments.of("own and inherited union", node(ROOT, List.of(policy(ROOT_UID)), A),
						List.of(node(A, List.of(policy(A_UID)))), List.of(ROOT_UID, A_UID)),
				Arguments.of("breadth-first in reference order", node(ROOT, A, B),
						List.of(node(A, List.of(policy(A_UID)), C), node(B, List.of(policy(B_UID))),
								node(C, List.of(policy(C_UID)))),
						List.of(A_UID, B_UID, C_UID)),
				Arguments.of("diamond", node(ROOT, A, B),
						List.of(node(A, SHARED), node(B, SHARED), node(SHARED, List.of(policy(SHARED_UID)))),
						List.of(SHARED_UID)),
				Arguments.of("cycle", node(ROOT, List.of(policy(ROOT_UID)), A),
						List.of(node(A, List.of(policy(A_UID)), ROOT)), List.of(ROOT_UID, A_UID)),
				Arguments.of("parent cycle below the root", node(ROOT, A),
						List.of(node(A, List.of(policy(A_UID)), B), node(B, List.of(policy(B_UID)), A)),
						List.of(A_UID, B_UID)),
				Arguments.of("an equal body on two levels", node(ROOT, List.of(policy(SHARED_UID)), A),
						List.of(node(A, List.of(policy(SHARED_UID)))), List.of(SHARED_UID)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("compositions")
	void theCompositionUnionsEveryLevel(String name, Node root, List<Node> stored, List<String> expectedUids) {
		ResolvedPolicies resolved = resolve(root, stored);

		assertEquals(expectedUids, List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(), resolved.unreadable());
		stored.forEach(node -> verify(delegate, times(1)).get(eq(URI.create(node.id())), eq(Node.class)));
		verify(delegate, never()).get(eq(URI.create(ROOT)), any());
	}

	private static Stream<Arguments> collisions() {
		return Stream.of(
				Arguments.of("root and child", node(ROOT, List.of(policy(SHARED_UID, BODY)), A),
						List.of(node(A, List.of(policy(SHARED_UID, OTHER_BODY)))),
						POLICY_LOCATION + ", " + composed(A, POLICY_LOCATION)),
				Arguments.of("two siblings", node(ROOT, A, B),
						List.of(node(A, List.of(policy(SHARED_UID, BODY))),
								node(B, List.of(policy(SHARED_UID, OTHER_BODY)))),
						composed(A, POLICY_LOCATION) + ", " + composed(B, POLICY_LOCATION)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("collisions")
	void aUidCollisionAcrossEntitiesDeniesEvenUnderFailOpenAndIsLogged(String name, Node root, List<Node> stored,
			String locations) {
		ResolvedPolicies resolved = resolve(root, stored);

		assertEquals(Map.of(), resolved.policies());
		assertEquals(List.of(new UnreadablePolicy(locations, SHARED_UID, ScopedPolicyResolution.CONFLICTING_UID,
						true)),
				resolved.unreadable());
		List<String> errors = logged(Level.ERROR);
		assertEquals(1, errors.size(), errors.toString());
		assertTrue(errors.getFirst().contains(SHARED_UID) && errors.getFirst().contains(locations), errors.getFirst());
		assertFalse(errors.getFirst().contains(BODY) || errors.getFirst().contains(OTHER_BODY), errors.getFirst());
	}

	/** A chain of {@code length} composed nodes below the root; only the last carries a policy. */
	private ResolvedPolicies resolveChain(int length) {
		List<Node> chain = new ArrayList<>();
		for (int i = length; i >= 1; i--) {
			chain.add(i == length ? node(CHAIN_PREFIX + i, List.of(policy(LEAF_UID)))
					: node(CHAIN_PREFIX + i, CHAIN_PREFIX + (i + 1)));
		}
		return resolve(node(ROOT, CHAIN_PREFIX + 1), chain);
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 2, MAX_COMPOSITION_DEPTH})
	void aChainWithinTheLimitResolvesFully(int length) {
		ResolvedPolicies resolved = resolveChain(length);

		assertEquals(List.of(LEAF_UID), List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(), resolved.unreadable());
	}

	@Test
	void anEntityReachedByALongAndAShortPathIsWalkedFromTheShortOne() {
		List<Node> stored = new ArrayList<>();
		for (int i = 1; i < MAX_COMPOSITION_DEPTH; i++) {
			stored.add(node(CHAIN_PREFIX + i, CHAIN_PREFIX + (i + 1)));
		}
		stored.add(node(CHAIN_PREFIX + MAX_COMPOSITION_DEPTH, C));
		stored.add(node(C, List.of(policy(LEAF_UID))));

		ResolvedPolicies resolved = resolve(node(ROOT, CHAIN_PREFIX + 1, CHAIN_PREFIX + MAX_COMPOSITION_DEPTH), stored);

		assertEquals(List.of(LEAF_UID), List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(), resolved.unreadable(), "The long path's depth must not make C too deep.");
	}

	@Test
	void aChainBeyondTheLimitStopsUnreadWithAnUnreadable() {
		int tooDeep = MAX_COMPOSITION_DEPTH + 1;

		ResolvedPolicies resolved = resolveChain(tooDeep);

		assertEquals(Map.of(), resolved.policies());
		assertEquals(List.of(new UnreadablePolicy(composed(CHAIN_PREFIX + MAX_COMPOSITION_DEPTH,
						PolicyResolver.COMPOSED_OF + CHAIN_PREFIX + tooDeep), null, PolicyResolver.TOO_DEEP)),
				resolved.unreadable());
		verify(delegate, never()).get(eq(URI.create(CHAIN_PREFIX + tooDeep)), any());
	}

	private static Stream<Arguments> failures() {
		String toA = composed(ROOT, PolicyResolver.COMPOSED_OF + A);
		String toBroken = composed(ROOT, PolicyResolver.COMPOSED_OF + B);
		String brokenCarrier = composed(B, Broken.class.getName());
		return Stream.of(
				Arguments.of("delegate error", List.of(new ComposedReference(A, Node.class)),
						Map.of(A, new IllegalStateException("broker down")), toA,
						PolicyResolver.COMPOSED_UNREADABLE),
				Arguments.of("delegate throws", List.of(new ComposedReference(A, Node.class)),
						Map.of(A, new ThrowOnRead(new IllegalStateException("broker down"))), toA,
						PolicyResolver.COMPOSED_UNREADABLE),
				Arguments.of("an invalid composed id", List.of(new ComposedReference("not a uri", Node.class)),
						Map.of(), composed(ROOT, PolicyResolver.COMPOSED_OF + "not a uri"),
						PolicyResolver.COMPOSED_UNREADABLE),
				Arguments.of("carrier throws in carriedPolicies", List.of(new ComposedReference(B, Broken.class)),
						Map.of(B, new Broken(B, false)), brokenCarrier, ScopedPolicyResolution.CARRIER_FAILED),
				Arguments.of("carrier throws in composedOf", List.of(new ComposedReference(B, Broken.class)),
						Map.of(B, new Broken(B, true)), brokenCarrier, ScopedPolicyResolution.CARRIER_FAILED),
				Arguments.of("a reference without id", List.of(new ComposedReference(null, Node.class)),
						Map.of(), Node.class.getName(), "the carrier returned a composed reference"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("failures")
	void aFailingCompositionFailsClosedNextToTheOwnPolicy(String name, List<ComposedReference> references,
			Map<String, Object> stored, String location, String reasonPrefix) {
		store.putAll(stored);
		Node root = new Node(ROOT, List.of(policy(ROOT_UID)), references);

		ResolvedPolicies resolved = resolver.resolve(root, URI.create(ROOT), PolicyAction.READ).block();

		assertEquals(List.of(ROOT_UID), List.copyOf(resolved.policies().keySet()));
		assertEquals(1, resolved.unreadable().size(), resolved.unreadable().toString());
		UnreadablePolicy unreadable = resolved.unreadable().getFirst();
		assertEquals(location, unreadable.location());
		assertTrue(unreadable.reason().startsWith(reasonPrefix), unreadable.reason());
	}

	@Test
	void aFailingRootCarrierKeepsItsUnprefixedLocation() {
		ResolvedPolicies resolved = resolve(new Broken(ROOT, false), ROOT, List.of());

		assertEquals(Map.of(), resolved.policies());
		assertEquals(List.of(Broken.class.getName()),
				resolved.unreadable().stream().map(UnreadablePolicy::location).toList());
	}

	@Test
	void anUngovernedReferenceIsNeverRead() {
		Node root = new Node(ROOT, List.of(policy(ROOT_UID)), List.of(new ComposedReference(A, Ungoverned.class)));
		store.put(A, new Ungoverned(A));

		ResolvedPolicies resolved = resolve(root, List.of());

		assertEquals(List.of(ROOT_UID), List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(), resolved.unreadable());
		verify(delegate, never()).get(any(), any());
	}

	@Test
	void aMissingComposedEntityAddsNothingAndIsLogged() {
		ResolvedPolicies resolved = resolve(node(ROOT, List.of(policy(ROOT_UID)), A, B),
				List.of(node(B, List.of(policy(B_UID)))));

		assertEquals(List.of(ROOT_UID, B_UID), List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(), resolved.unreadable());
		List<String> warnings = logged(Level.WARN);
		assertEquals(1, warnings.size(), warnings.toString());
		assertTrue(warnings.getFirst().contains(ROOT) && warnings.getFirst().contains(A), warnings.getFirst());
	}

	@Test
	void aNullOrUngovernedRootResolvesToNone() {
		assertSame(ResolvedPolicies.NONE, resolver.resolve(null, URI.create(ROOT), PolicyAction.READ).block());
		assertSame(ResolvedPolicies.NONE,
				resolver.resolve(new Ungoverned(ROOT), URI.create(ROOT), PolicyAction.READ).block());
		verify(delegate, never()).get(any(), any());
	}

	@Test
	void aCachedNodeIsNotReadAgainUntilEvicted() {
		Node root = node(ROOT, A);
		List<Node> stored = List.of(node(A, List.of(policy(A_UID)), B), node(B, List.of(policy(B_UID))));

		assertEquals(List.of(A_UID, B_UID), List.copyOf(resolve(root, stored).policies().keySet()));
		store.put(B, node(B, List.of(policy(C_UID))));
		assertEquals(List.of(A_UID, B_UID), List.copyOf(resolve(root, List.of()).policies().keySet()),
				"The second resolve is served from the cache.");
		verify(delegate, times(1)).get(eq(URI.create(A)), any());
		verify(delegate, times(1)).get(eq(URI.create(B)), any());

		compositionCache.evict(B).block();

		assertEquals(List.of(A_UID, C_UID), List.copyOf(resolve(root, List.of()).policies().keySet()));
		verify(delegate, times(1)).get(eq(URI.create(A)), any());
		verify(delegate, times(2)).get(eq(URI.create(B)), any());
	}

	private static Stream<Arguments> uncachedReads() {
		return Stream.of(
				Arguments.of("missing", null),
				Arguments.of("delegate error", new IllegalStateException("broker down")));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("uncachedReads")
	void anUnsuccessfulReadIsNotCached(String name, Object firstRead) {
		if (firstRead != null) {
			store.put(A, firstRead);
		}
		Node root = node(ROOT, A);

		assertEquals(Map.of(), resolve(root, List.of()).policies());
		assertTrue(cached.isEmpty(), cached.toString());

		ResolvedPolicies second = resolve(root, List.of(node(A, List.of(policy(A_UID)))));

		assertEquals(List.of(A_UID), List.copyOf(second.policies().keySet()));
		assertEquals(List.of(), second.unreadable());
	}

	@Test
	void aCachedReferenceToAnUnknownTypeAddsNothing() {
		cached.put(CompositionCache.nodeKey(A), new CompositionNode(List.of(), List.of(),
				List.of(new CompositionNode.Reference(B, "org.fiware.tmforum.accesspolicy.NoSuchType"),
						new CompositionNode.Reference(C, Ungoverned.class.getName()))));

		ResolvedPolicies resolved = resolve(node(ROOT, List.of(policy(ROOT_UID)), A), List.of());

		assertEquals(List.of(ROOT_UID), List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(), resolved.unreadable());
		verify(delegate, never()).get(any(), any());
	}
}
