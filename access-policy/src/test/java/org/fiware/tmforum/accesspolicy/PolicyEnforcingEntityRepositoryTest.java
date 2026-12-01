package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import org.slf4j.LoggerFactory;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests the read gate of {@link PolicyEnforcingEntityRepository}: when it checks, how it combines decisions, what
 * {@code observe} logs instead of dropping, that everything but {@code get} passes through, and that a write evicts
 * the written id's composition node.
 */
class PolicyEnforcingEntityRepositoryTest {

	private static final String TYPE = "product-offering";
	private static final URI ID = URI.create("urn:ngsi-ld:" + TYPE + ":offering-1");
	private static final String FIRST_UID = "urn:policy:first";
	private static final String SECOND_UID = "urn:policy:second";
	private static final Map<String, Object> FIRST_POLICY = Map.of("odrl:uid", FIRST_UID);
	private static final Map<String, Object> SECOND_POLICY = Map.of("odrl:uid", SECOND_UID);
	private static final UnreadablePolicy UNREADABLE =
			new UnreadablePolicy("productOfferingTerm[0].accessPolicy", null, "not an object");
	private static final Subject CONSUMER = Subject.of("did:web:consumer", Map.of(), Instant.EPOCH,
			TestTokens.UNVALIDATED_TOKEN);
	private static final String PATH = "/productOffering/" + ID;
	private static final Offering ENTITY = new Offering(ID.toString());
	private static final Integer OFFSET = 0;
	private static final Integer LIMIT = 10;
	private static final String IDS = ID.toString();
	private static final String TYPES = TYPE;
	private static final EntityQuery QUERY = new EntityQuery(Offering.class, null, List.of());
	private static final Function<String, Class<? extends Offering>> TYPE_TO_CLASS = type -> Offering.class;

	private static final Map<String, Object> VIEW = Map.of("id", ID.toString(), "@type", "ProductOffering",
			"relatedParty", List.of(Map.of("role", "provider", "@referredType", "Organization")));
	private static final JsonMapper JSON_MAPPER = JsonMapper.createDefault();

	private static final URI NODE_ROOT = URI.create("urn:ngsi-ld:node:root");
	private static final URI NODE_CHILD = URI.create("urn:ngsi-ld:node:child");
	private static final String ROOT_UID = "urn:policy:root";
	private static final String CHILD_UID = "urn:policy:child";
	private static final String SHARED_UID = "urn:policy:shared";
	private static final String SHARED_BODY = "body-one";
	private static final String COLLIDING_BODY = "body-two";
	private static final CompositionNode CACHED_NODE = new CompositionNode(List.of(), List.of(), List.of());

	record Offering(String id) {
	}

	/** Renders every composition test node as its id. */
	static class NodeView implements PolicyResourceView<PolicyResolverTest.Node> {

		@Override
		public Class<PolicyResolverTest.Node> viewedType() {
			return PolicyResolverTest.Node.class;
		}

		@Override
		public Object view(PolicyResolverTest.Node entity) {
			return Map.of("id", entity.id());
		}
	}

	/** Renders every {@link Offering} as {@link #VIEW}. */
	static class OfferingView implements PolicyResourceView<Offering> {

		@Override
		public Class<Offering> viewedType() {
			return Offering.class;
		}

		@Override
		public Object view(Offering entity) {
			return VIEW;
		}
	}

	private EntityRepository delegate;
	private PolicyCarriers policyCarriers;
	private PolicyResolver policyResolver;
	private final Map<Object, Object> cachedNodes = new HashMap<>();
	private CompositionCache compositionCache;
	private DecisionCache decisionCache;
	private AccessPolicyProperties properties;
	private PolicyResourceViews views;
	private PolicyEnforcingEntityRepository repository;

	@BeforeEach
	void setUp() {
		delegate = mock(EntityRepository.class);
		policyCarriers = mock(PolicyCarriers.class);
		policyResolver = mock(PolicyResolver.class);
		decisionCache = mock(DecisionCache.class);
		compositionCache = TestCaches.compositionCache(cachedNodes);
		properties = new AccessPolicyProperties();
		views = mock(PolicyResourceViews.class);
		when(views.find(Offering.class)).thenReturn(Optional.of(new OfferingView()));
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver, decisionCache,
				compositionCache, properties,
				new PolicyResourceRenderer(JSON_MAPPER, views));
		when(delegate.get(ID, Offering.class)).thenReturn(Mono.just(ENTITY));
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(true);
	}

	private static <T> T asSubject(Subject subject, Supplier<T> call) {
		return ServerRequestContext.with(HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR,
				subject), call);
	}

	private Mono<Offering> getAsConsumer() {
		return asSubject(CONSUMER, () -> repository.get(ID, Offering.class));
	}

	private void carries(String uid, Map<String, Object> policy) {
		resolves(new ResolvedPolicies(Map.of(uid, policy), List.of()));
	}

	private void resolves(ResolvedPolicies policies) {
		when(policyResolver.resolve(ENTITY, ID, PolicyScope.CATALOG)).thenReturn(Mono.just(policies));
	}

	private void decides(String uid, boolean permitted) {
		when(decisionCache.decide(eq(uid), any(), anyString(), anyString(), any(), any()))
				.thenReturn(Mono.just(AccessDecision.policy(permitted, "verdict", uid)));
	}

	/** The INFO events the repository logs while {@code call} runs. */
	private static List<ILoggingEvent> infoLogged(Runnable call) {
		Logger logger = (Logger) LoggerFactory.getLogger(PolicyEnforcingEntityRepository.class);
		Level previousLevel = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		logger.setLevel(Level.INFO);
		try {
			call.run();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previousLevel);
		}
		return appender.list.stream().filter(event -> event.getLevel() == Level.INFO).toList();
	}

	/** Asserts one observed drop per denial and that it names the identity but carries no token or entity body. */
	private static void assertObserved(List<ILoggingEvent> logged, boolean dropped, String identity) {
		assertEquals(dropped ? 1 : 0, logged.size(), "One INFO line per would-be drop, none otherwise.");
		for (ILoggingEvent event : logged) {
			String message = event.getFormattedMessage();
			assertTrue(message.contains(identity), message);
			assertFalse(message.contains(TestTokens.UNVALIDATED_TOKEN), "The token must never be logged.");
			assertFalse(message.contains("relatedParty"), "The entity body must never be logged.");
		}
	}

	private static void expect(Mono<Offering> result, boolean present) {
		if (present) {
			StepVerifier.create(result).expectNext(ENTITY).verifyComplete();
		} else {
			StepVerifier.create(result).verifyComplete();
		}
	}

	@Test
	void outsideRequestPassesThroughUnchecked() {
		expect(repository.get(ID, Offering.class), true);

		verifyNoInteractions(policyCarriers, policyResolver, decisionCache);
	}

	@Test
	void delegateRejectionIsThrownSynchronously() {
		IllegalArgumentException rejection = new IllegalArgumentException("not persistable");
		when(delegate.get(ID, Offering.class)).thenThrow(rejection);

		assertSame(rejection, assertThrows(IllegalArgumentException.class, this::getAsConsumer));
	}

	@Test
	void ungovernedTypeIsNeverResolved() {
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(false);

		expect(getAsConsumer(), true);

		verify(policyResolver, never()).resolve(any(), any(), any());
		verifyNoInteractions(decisionCache);
	}

	@Test
	void emptyDelegateResultStaysEmptyUndecided() {
		when(delegate.get(ID, Offering.class)).thenReturn(Mono.empty());

		expect(getAsConsumer(), false);

		verify(policyResolver, never()).resolve(any(), any(), any());
		verifyNoInteractions(decisionCache);
	}

	static Stream<Arguments> defaultDecisions() {
		return Stream.of(Decision.values()).flatMap(decision -> Stream.of(true, false)
				.map(failOpen -> Arguments.of(decision, failOpen)));
	}

	@ParameterizedTest(name = "default {0}, fail-open {1}")
	@MethodSource("defaultDecisions")
	void noPoliciesAppliesDefaultDecision(Decision defaultDecision, boolean failOpen) {
		properties.setDefaultDecision(defaultDecision);
		properties.setFailOpen(failOpen);
		resolves(ResolvedPolicies.NONE);

		expect(getAsConsumer(), defaultDecision == Decision.ALLOW);

		verifyNoInteractions(decisionCache);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void singlePolicyDecides(boolean permitted) {
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, permitted);

		expect(getAsConsumer(), permitted);
	}

	static Stream<Arguments> unreadableOnly() {
		// the default decision is set against the expectation, so treating unreadable-only as "no policy" fails
		return Stream.of(
				Arguments.of(false, Decision.ALLOW, false),
				Arguments.of(true, Decision.DENY, true));
	}

	@ParameterizedTest(name = "fail-open {0}, default {1} -> present {2}")
	@MethodSource("unreadableOnly")
	void unreadableOnlyFollowsFailOpen(boolean failOpen, Decision defaultDecision, boolean present) {
		properties.setFailOpen(failOpen);
		properties.setDefaultDecision(defaultDecision);
		resolves(new ResolvedPolicies(Map.of(), List.of(UNREADABLE)));

		expect(getAsConsumer(), present);

		verifyNoInteractions(decisionCache);
	}

	@ParameterizedTest(name = "fail-open {0}")
	@ValueSource(booleans = {true, false})
	void unreadableBesideReadablePolicyIsNeverSkipped(boolean failOpen) {
		properties.setFailOpen(failOpen);
		resolves(new ResolvedPolicies(Map.of(FIRST_UID, FIRST_POLICY), List.of(UNREADABLE)));
		decides(FIRST_UID, true);

		expect(getAsConsumer(), failOpen);

		// a closed unreadable policy short-circuits before the PDP is asked
		verify(decisionCache, times(failOpen ? 1 : 0)).decide(any(), any(), any(), any(), any(), any());
	}

	/** How the request reached the repository; every kind but a valid token is anonymous. */
	static Stream<Arguments> requestKinds() {
		return Stream.of(
				Arguments.of(Named.of("no token", HttpRequest.GET(PATH)
						.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, Subject.ANONYMOUS)), Subject.ANONYMOUS),
				Arguments.of(Named.of("rejected token", HttpRequest.GET(PATH).bearerAuth(TestTokens.UNVALIDATED_TOKEN)
						.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, Subject.ANONYMOUS)), Subject.ANONYMOUS),
				Arguments.of(Named.of("valid token", HttpRequest.GET(PATH).bearerAuth(TestTokens.UNVALIDATED_TOKEN)
						.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER)), CONSUMER),
				Arguments.of(Named.of("filter not run", HttpRequest.GET(PATH).bearerAuth(TestTokens.UNVALIDATED_TOKEN)),
						Subject.ANONYMOUS));
	}

	/** Verdicts of the three carried policies, in carrying order. */
	static Stream<List<Boolean>> verdicts() {
		return Stream.of(List.of(true, true, true), List.of(true, false, true), List.of(false, true, true));
	}

	static Stream<Arguments> requestKindsAndVerdicts() {
		return requestKinds().flatMap(kind -> verdicts().flatMap(verdicts -> Stream.of(Mode.values())
				.map(mode -> Arguments.of(kind.get()[0], kind.get()[1], verdicts, mode))));
	}

	@ParameterizedTest(name = "{0}, verdicts {2}, {3}")
	@MethodSource("requestKindsAndVerdicts")
	void asksPdpPerPolicyUntilFirstDenial(HttpRequest<?> request, Subject expectedSubject, List<Boolean> verdicts,
			Mode mode) throws IOException {
		properties.setMode(mode);
		Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
		for (int i = 0; i < verdicts.size(); i++) {
			policies.put(uid(i), Map.of("odrl:uid", uid(i)));
			decides(uid(i), verdicts.get(i));
		}
		resolves(new ResolvedPolicies(policies, List.of()));
		int firstDenial = verdicts.indexOf(false);
		int asked = firstDenial < 0 ? verdicts.size() : firstDenial + 1;

		List<ILoggingEvent> logged = infoLogged(() -> expect(ServerRequestContext.with(request,
				(Supplier<Mono<Offering>>) () -> repository.get(ID, Offering.class)),
				firstDenial < 0 || mode == Mode.OBSERVE));

		ValidationRequest.Resource resource = new ValidationRequest.Resource(TYPE, ID.toString(),
				JSON_MAPPER.readValue(JSON_MAPPER.writeValueAsBytes(VIEW), Map.class));
		for (int i = 0; i < verdicts.size(); i++) {
			verify(decisionCache, times(i < asked ? 1 : 0)).decide(eq(uid(i)), eq(policies.get(uid(i))),
					eq(PolicyScope.CATALOG.value()), eq(PolicyEnforcingEntityRepository.ACTION_READ), eq(resource),
					eq(expectedSubject));
		}
		verify(decisionCache, times(asked)).decide(any(), any(), any(), any(), any(), any());
		assertObserved(logged, firstDenial >= 0 && mode == Mode.OBSERVE,
				expectedSubject.isAnonymous() ? "anonymous" : expectedSubject.identity());
	}

	private static String uid(int index) {
		return "urn:policy:" + index;
	}

	/** One entity setup each, named after the outcome {@code decide} should report. */
	static Stream<Arguments> outcomes() {
		return Stream.of(
				Arguments.of(Named.of("no policy, default allow", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					t.properties.setDefaultDecision(Decision.ALLOW);
					t.resolves(ResolvedPolicies.NONE);
				}), AccessDecision.Source.DEFAULT, true, null),
				Arguments.of(Named.of("no policy, default deny", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					t.properties.setDefaultDecision(Decision.DENY);
					t.resolves(ResolvedPolicies.NONE);
				}), AccessDecision.Source.DEFAULT, false, null),
				Arguments.of(Named.of("no view", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					when(t.views.find(Offering.class)).thenReturn(Optional.empty());
					t.carries(FIRST_UID, FIRST_POLICY);
				}), AccessDecision.Source.ENTITY_UNRENDERABLE, false, null),
				Arguments.of(Named.of("unreadable, fail-closed", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					t.resolves(new ResolvedPolicies(Map.of(FIRST_UID, FIRST_POLICY), List.of(UNREADABLE)));
					t.decides(FIRST_UID, true);
				}), AccessDecision.Source.UNREADABLE_POLICY, false, null),
				Arguments.of(Named.of("unreadable, fail-open", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					t.properties.setFailOpen(true);
					t.resolves(new ResolvedPolicies(Map.of(), List.of(UNREADABLE)));
				}), AccessDecision.Source.UNREADABLE_POLICY, true, null),
				Arguments.of(Named.of("PDP failure", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					t.carries(FIRST_UID, FIRST_POLICY);
					when(t.decisionCache.decide(eq(FIRST_UID), any(), anyString(), anyString(), any(), any()))
							.thenReturn(Mono.just(AccessDecision.failure(FIRST_UID, "timeout", false)));
				}), AccessDecision.Source.PDP_FAILURE, false, FIRST_UID),
				Arguments.of(Named.of("first denial", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
					policies.put(FIRST_UID, FIRST_POLICY);
					policies.put(SECOND_UID, SECOND_POLICY);
					t.resolves(new ResolvedPolicies(policies, List.of()));
					t.decides(FIRST_UID, false);
					t.decides(SECOND_UID, true);
				}), AccessDecision.Source.POLICY, false, FIRST_UID),
				Arguments.of(Named.of("all permit", (Consumer<PolicyEnforcingEntityRepositoryTest>) t -> {
					Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
					policies.put(FIRST_UID, FIRST_POLICY);
					policies.put(SECOND_UID, SECOND_POLICY);
					t.resolves(new ResolvedPolicies(policies, List.of()));
					t.decides(FIRST_UID, true);
					t.decides(SECOND_UID, true);
				}), AccessDecision.Source.POLICY, true, SECOND_UID));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("outcomes")
	void decideReportsOneOutcome(Consumer<PolicyEnforcingEntityRepositoryTest> setup, AccessDecision.Source source,
			boolean permitted, String policyUid) {
		setup.accept(this);

		StepVerifier.create(repository.decide(ENTITY, TYPE, ID, CONSUMER))
				.assertNext(decision -> {
					assertEquals(source, decision.source());
					assertEquals(permitted, decision.permitted());
					assertEquals(policyUid, decision.policyUid());
				})
				.verifyComplete();
	}

	static Stream<Arguments> outcomesAndModes() {
		return outcomes().flatMap(outcome -> Stream.of(Mode.values()).map(mode -> Arguments.of(outcome.get()[0],
				outcome.get()[1], outcome.get()[2], mode)));
	}

	@ParameterizedTest(name = "{0}, {3}")
	@MethodSource("outcomesAndModes")
	void observeAdmitsWhatEnforceDrops(Consumer<PolicyEnforcingEntityRepositoryTest> setup,
			AccessDecision.Source source, boolean permitted, Mode mode) {
		properties.setMode(mode);
		setup.accept(this);

		List<ILoggingEvent> logged = infoLogged(() -> expect(getAsConsumer(), permitted || mode == Mode.OBSERVE));

		assertObserved(logged, !permitted && mode == Mode.OBSERVE, CONSUMER.identity());
		logged.forEach(event -> assertTrue(event.getFormattedMessage().contains(source.name()),
				event.getFormattedMessage()));
	}

	@ParameterizedTest
	@EnumSource(value = HttpMethod.class, names = {"GET", "PATCH", "DELETE"})
	void observedDenialNamesTheRequestMethod(HttpMethod method) {
		properties.setMode(Mode.OBSERVE);
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, false);
		HttpRequest<Object> request = HttpRequest.create(method, PATH)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER);

		List<ILoggingEvent> logged = infoLogged(() -> expect(ServerRequestContext.with(request,
				(Supplier<Mono<Offering>>) () -> repository.get(ID, Offering.class)), true));

		assertObserved(logged, true, CONSUMER.identity());
		String message = logged.getFirst().getFormattedMessage();
		assertTrue(message.contains("request " + method.name()), message);
	}

	/** A broken renderer setup: no view, a throwing view, or a throwing mapper. */
	private static Stream<Arguments> unrenderable() {
		PolicyResourceView<Offering> throwingView = new OfferingView() {
			@Override
			public Object view(Offering entity) {
				throw new IllegalStateException("view failed");
			}
		};
		JsonMapper throwingMapper = mock(JsonMapper.class);
		try {
			when(throwingMapper.writeValueAsBytes(any())).thenThrow(new IOException("mapper failed"));
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
		Stream<Arguments> setups = Stream.of(
				Arguments.of("no view", Optional.empty(), JSON_MAPPER),
				Arguments.of("throwing view", Optional.of(throwingView), JSON_MAPPER),
				Arguments.of("throwing mapper", Optional.of(new OfferingView()), throwingMapper));
		return setups.flatMap(setup -> Stream.of(true, false).map(failOpen -> Arguments.of(setup.get()[0],
				setup.get()[1], setup.get()[2], failOpen)));
	}

	@ParameterizedTest(name = "{0}, fail-open {3}")
	@MethodSource("unrenderable")
	void unrenderableEntityIsDeniedWithoutPdpCall(String name, Optional<PolicyResourceView<?>> view,
			JsonMapper jsonMapper, boolean failOpen) {
		properties.setFailOpen(failOpen);
		when(views.find(Offering.class)).thenReturn(view);
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver, decisionCache,
				compositionCache, properties,
				new PolicyResourceRenderer(jsonMapper, views));
		carries(FIRST_UID, FIRST_POLICY);

		expect(getAsConsumer(), false);

		verifyNoInteractions(decisionCache);
	}

	/** Root and child policies, the child policy's verdict, fail-open, and whether the root is admitted. */
	static Stream<Arguments> compositions() {
		List<Object> nothing = List.of();
		List<Object> own = List.of(PolicyResolverTest.policy(ROOT_UID));
		List<Object> inherited = List.of(PolicyResolverTest.policy(CHILD_UID));
		List<Object> shared = List.of(PolicyResolverTest.policy(SHARED_UID, SHARED_BODY));
		List<Object> colliding = List.of(PolicyResolverTest.policy(SHARED_UID, COLLIDING_BODY));
		return Stream.of(
				Arguments.of(Named.of("restricted child, nothing on the root", nothing), inherited, false, false, false),
				Arguments.of(Named.of("permitted child, nothing on the root", nothing), inherited, true, false, true),
				Arguments.of(Named.of("own permit, restricted child", own), inherited, false, false, false),
				Arguments.of(Named.of("own permit, permitted child", own), inherited, true, false, true),
				Arguments.of(Named.of("uid collision, fail-closed", shared), colliding, true, false, false),
				Arguments.of(Named.of("uid collision, fail-open", shared), colliding, true, true, true));
	}

	@ParameterizedTest(name = "{0}, child permitted {2}, fail-open {3} -> present {4}")
	@MethodSource("compositions")
	void composedPoliciesDecideTheRoot(List<Object> rootPolicies, List<Object> childPolicies, boolean childPermitted,
			boolean failOpen, boolean present) {
		properties.setFailOpen(failOpen);
		// set against the expectation, so a composition read as "no policy" fails
		properties.setDefaultDecision(present ? Decision.DENY : Decision.ALLOW);
		PolicyResolverTest.Node root = new PolicyResolverTest.Node(NODE_ROOT.toString(), rootPolicies,
				List.of(new ComposedReference(NODE_CHILD.toString(), PolicyResolverTest.Node.class)));
		PolicyResolverTest.Node child = new PolicyResolverTest.Node(NODE_CHILD.toString(), childPolicies, List.of());
		when(delegate.get(NODE_ROOT, PolicyResolverTest.Node.class)).thenReturn(Mono.just(root));
		when(delegate.get(NODE_CHILD, PolicyResolverTest.Node.class)).thenReturn(Mono.just(child));
		when(views.find(PolicyResolverTest.Node.class)).thenReturn(Optional.of(new NodeView()));
		PolicyCarriers carriers = new PolicyCarriers(List.of(new PolicyResolverTest.NodeCarrier()));
		repository = new PolicyEnforcingEntityRepository(delegate, carriers,
				new PolicyResolver(delegate, carriers, compositionCache), decisionCache, compositionCache, properties,
				new PolicyResourceRenderer(JSON_MAPPER, views));
		decides(ROOT_UID, true);
		decides(CHILD_UID, childPermitted);

		Mono<PolicyResolverTest.Node> result = asSubject(CONSUMER,
				() -> repository.get(NODE_ROOT, PolicyResolverTest.Node.class));

		if (present) {
			StepVerifier.create(result).expectNext(root).verifyComplete();
		} else {
			StepVerifier.create(result).verifyComplete();
		}
		verify(delegate).get(NODE_CHILD, PolicyResolverTest.Node.class);
		// a collision fails closed or open on its own, without asking the PDP about either body
		verify(decisionCache, never()).decide(eq(SHARED_UID), any(), any(), any(), any(), any());
	}

	static Stream<Arguments> resourceTypes() {
		String fallback = Offering.class.getSimpleName();
		return Stream.of(
				Arguments.of("urn:ngsi-ld:product-offering:1", TYPE),
				Arguments.of("urn:ngsi-ld:product-offering:a:b", TYPE),
				Arguments.of("urn:other:product-offering:1", fallback),
				Arguments.of("urn:ngsi-ld:product-offering", fallback),
				Arguments.of("urn:ngsi-ld::1", fallback),
				Arguments.of("offering-1", fallback));
	}

	@ParameterizedTest(name = "{0} -> {1}")
	@MethodSource("resourceTypes")
	void resourceTypeFromIdSegment(String id, String expected) {
		assertEquals(expected, PolicyEnforcingEntityRepository.resourceType(URI.create(id), Offering.class));
	}

	static Stream<Named<Function<EntityRepository, Mono<?>>>> passThroughCalls() {
		return Stream.of(
				Named.of("findEntities", r -> r.findEntities(OFFSET, LIMIT, Offering.class, QUERY, IDS, TYPES)),
				Named.of("findEntities by type", r -> r.findEntities(OFFSET, LIMIT, TYPES, Offering.class, QUERY)),
				Named.of("findEntitiesPolymorphic", r -> r.findEntitiesPolymorphic(OFFSET, LIMIT, TYPES, QUERY,
						IDS, TYPE_TO_CLASS)),
				Named.of("createDomainEntity", r -> r.createDomainEntity(ENTITY)));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@ParameterizedTest(name = "{0}")
	@MethodSource("passThroughCalls")
	void delegatesUnchanged(Function<EntityRepository, Mono<?>> call) {
		Mono sentinel = Mono.just(new Object());
		when(call.apply(delegate)).thenReturn(sentinel);

		assertSame(sentinel, asSubject(CONSUMER, () -> call.apply(repository)));

		verifyNoInteractions(policyCarriers, policyResolver, decisionCache);
	}

	static Stream<Named<Function<EntityRepository, Mono<Void>>>> writes() {
		return Stream.of(
				Named.of("updateDomainEntity", r -> r.updateDomainEntity(IDS, ENTITY)),
				Named.of("deleteDomainEntity", r -> r.deleteDomainEntity(ID)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aSuccessfulWriteEvictsTheId(Function<EntityRepository, Mono<Void>> write) {
		cachedNodes.put(IDS, CACHED_NODE);
		when(write.apply(delegate)).thenReturn(Mono.empty());

		StepVerifier.create(asSubject(CONSUMER, () -> write.apply(repository))).verifyComplete();

		assertFalse(cachedNodes.containsKey(IDS));
		verifyNoInteractions(policyCarriers, policyResolver, decisionCache);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aFailedWriteKeepsItsErrorAndDoesNotEvict(Function<EntityRepository, Mono<Void>> write) {
		cachedNodes.put(IDS, CACHED_NODE);
		IllegalStateException failure = new IllegalStateException("write failed");
		when(write.apply(delegate)).thenReturn(Mono.error(failure));

		StepVerifier.create(write.apply(repository)).expectErrorMatches(error -> error == failure).verify();

		assertTrue(cachedNodes.containsKey(IDS));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aFailingEvictionDoesNotFailTheWrite(Function<EntityRepository, Mono<Void>> write) {
		var cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, cachedNodes);
		when(cacheManager.getCache(CompositionCache.CACHE_NAME).async().invalidate(any()))
				.thenReturn(CompletableFuture.failedFuture(new IllegalStateException("cache down")));
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver, decisionCache,
				new CompositionCache(cacheManager), properties, new PolicyResourceRenderer(JSON_MAPPER, views));
		AtomicInteger writes = new AtomicInteger();
		when(write.apply(delegate)).thenReturn(Mono.fromRunnable(writes::incrementAndGet));

		StepVerifier.create(write.apply(repository)).verifyComplete();

		assertEquals(1, writes.get());
	}
}
