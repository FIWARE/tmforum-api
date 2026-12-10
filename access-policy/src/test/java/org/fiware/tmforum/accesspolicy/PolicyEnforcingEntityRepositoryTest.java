package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.http.server.util.HttpClientAddressResolver;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.ListDetail;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import org.slf4j.LoggerFactory;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests the read gate of {@link PolicyEnforcingEntityRepository}: when it checks, how it combines decisions, what
 * {@code observe} logs instead of dropping, how lists are refilled or only logged, that writes pass through, and that a
 * write evicts the written id's composition node.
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
	private static final String REQUEST_ID = "request-1";
	private static final String CLIENT_ADDRESS_HEADER = "X-Forwarded-For";
	/** Stands in for Micronaut's resolver, which reads this header when the server is configured to. */
	private static final HttpClientAddressResolver CLIENT_ADDRESS = request -> request.getHeaders()
			.get(CLIENT_ADDRESS_HEADER);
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
	private RecordingAuditPublisher auditPublisher;
	private final Map<Object, Object> memoStore = new HashMap<>();
	private final TestCaches.MutableClock clock = new TestCaches.MutableClock();
	private CursorMemo cursorMemo;
	private PolicyEnforcingEntityRepository repository;

	@BeforeEach
	void setUp() {
		delegate = mock(EntityRepository.class);
		policyCarriers = mock(PolicyCarriers.class);
		policyResolver = mock(PolicyResolver.class);
		decisionCache = mock(DecisionCache.class);
		compositionCache = TestCaches.compositionCache(cachedNodes);
		properties = new AccessPolicyProperties();
		auditPublisher = new RecordingAuditPublisher(properties);
		cursorMemo = TestCaches.cursorMemo(properties, memoStore, clock);
		views = mock(PolicyResourceViews.class);
		when(views.find(Offering.class)).thenReturn(Optional.of(new OfferingView()));
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver,
				new PolicyDecider(decisionCache, properties),
				compositionCache, properties,
				new PolicyResourceRenderer(JSON_MAPPER, views), CLIENT_ADDRESS, auditPublisher, cursorMemo);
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
		return logged(Level.INFO, call);
	}

	/** The events of exactly {@code level} the repository logs while {@code call} runs. */
	private static List<ILoggingEvent> logged(Level level, Runnable call) {
		return logged(call).stream().filter(event -> event.getLevel() == level).toList();
	}

	/** The events at DEBUG or above the repository logs while {@code call} runs. */
	private static List<ILoggingEvent> logged(Runnable call) {
		Logger logger = (Logger) LoggerFactory.getLogger(PolicyEnforcingEntityRepository.class);
		Level previousLevel = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		logger.setLevel(Level.DEBUG);
		try {
			call.run();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previousLevel);
		}
		return appender.list;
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

	static Stream<Arguments> gatedCases() {
		return Stream.of(
				Arguments.of(true, true, true),
				Arguments.of(true, false, false),
				Arguments.of(false, false, true));
	}

	@ParameterizedTest(name = "governed {0}, permitted {1}: present {2}")
	@MethodSource("gatedCases")
	void gatedWithAnExplicitRequestDecidesLikeGet(boolean governed, boolean permitted, boolean present) {
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(governed);
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, permitted);
		HttpRequest<?> request = HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER);

		// outside any request context: only the passed request may decide
		expect(repository.gated(request, ID, Offering.class), present);
		expect(getAsConsumer(), present);

		verify(decisionCache, times(governed ? 2 : 0)).decide(eq(FIRST_UID), any(), anyString(), anyString(), any(),
				eq(CONSUMER));
	}

	static Stream<Arguments> containerHeldOnly() {
		return Stream.of(
				Arguments.of(Decision.DENY, true, false),
				Arguments.of(Decision.ALLOW, true, true),
				Arguments.of(Decision.ALLOW, false, false));
	}

	// a container's writer never asked the entity, so its policy may hide the entity but never expose it
	@ParameterizedTest(name = "default {0}, permitted {1} -> present {2}")
	@MethodSource("containerHeldOnly")
	void containerHeldPoliciesOnlyNarrowTheDefault(Decision defaultDecision, boolean permitted, boolean present) {
		properties.setDefaultDecision(defaultDecision);
		resolves(new ResolvedPolicies(Map.of(FIRST_UID, FIRST_POLICY), List.of()).asContainerHeldOnly());
		decides(FIRST_UID, permitted);

		expect(getAsConsumer(), present);

		if (defaultDecision == Decision.DENY) {
			verifyNoInteractions(decisionCache);
		}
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

	private Mono<Offering> getAsConsumerWithRequestId() {
		HttpRequest<Object> request = HttpRequest.GET(PATH).header(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER);
		return ServerRequestContext.with(request, (Supplier<Mono<Offering>>) () -> repository.get(ID, Offering.class));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("outcomes")
	void auditsOneRecordPerGetThatIsTheSameInEitherMode(Consumer<PolicyEnforcingEntityRepositoryTest> setup,
			AccessDecision.Source source, boolean permitted, String policyUid) {
		properties.getAudit().setEnabled(true);
		setup.accept(this);
		Map<Mode, AccessAuditRecord.Decision> byMode = new LinkedHashMap<>();
		for (Mode mode : Mode.values()) {
			properties.setMode(mode);
			auditPublisher.records.clear();

			List<ILoggingEvent> logged = infoLogged(() -> expect(getAsConsumerWithRequestId(),
					permitted || mode == Mode.OBSERVE));

			assertEquals(List.of(), logged, "The audit record replaces the observe line.");
			byMode.put(mode, RecordingAuditPublisher.untimed(auditPublisher.single()));
		}

		AccessAuditRecord.Decision record = byMode.get(Mode.ENFORCE);
		assertEquals(record, byMode.get(Mode.OBSERVE));
		assertEquals(new AccessAuditRecord.Decision(Instant.EPOCH, permitted, AccessAuditReason.of(source),
				AccessAuditRecord.Decision.DETAILED_SOURCES.contains(source) ? record.detail() : null, policyUid,
				PolicyScope.CATALOG.value(), TYPE, ID.toString(), CONSUMER.identity(), HttpMethod.GET.name(), PATH,
				REQUEST_ID, null, null), record);
		if (AccessAuditRecord.Decision.DETAILED_SOURCES.contains(source)) {
			assertNotNull(record.detail());
		}
	}

	@ParameterizedTest(name = "audit enabled {0}")
	@ValueSource(booleans = {true, false})
	void observeLogsAWouldBeDenialOnlyWhileTheAuditIsOff(boolean auditEnabled) {
		properties.setMode(Mode.OBSERVE);
		properties.getAudit().setEnabled(auditEnabled);
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, false);

		List<ILoggingEvent> logged = infoLogged(() -> expect(getAsConsumer(), true));

		assertObserved(logged, !auditEnabled, CONSUMER.identity());
		assertEquals(auditEnabled ? 1 : 0, auditPublisher.records.size());
	}

	@Test
	void anEnforcedOutageIsAuditedBeforeItFails() {
		properties.getAudit().setEnabled(true);
		carries(FIRST_UID, FIRST_POLICY);
		when(decisionCache.decide(eq(FIRST_UID), any(), anyString(), anyString(), any(), any()))
				.thenReturn(Mono.just(AccessDecision.failure(FIRST_UID, "timeout", false)));
		HttpRequest<?> request = HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER);

		StepVerifier.create(repository.gatedOrUnavailable(request, ID, Offering.class))
				.verifyErrorSatisfies(error -> {
					assertInstanceOf(PolicyDecisionPointUnavailableException.class, error);
					assertEquals(AccessAuditReason.PDP_UNAVAILABLE, auditPublisher.single().reason());
				});
	}

	@Test
	void ungovernedReadsAndReadsOutsideARequestPublishNothing() {
		properties.getAudit().setEnabled(true);
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, true);

		expect(repository.get(ID, Offering.class), true);
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(false);
		expect(getAsConsumer(), true);

		assertEquals(List.of(), auditPublisher.records);
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Mode.class)
	@SuppressWarnings("unchecked")
	void anAuditThatIsOffBuildsNoRecord(Mode mode) {
		properties.setMode(mode);
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, false);
		HttpRequest<Object> request = mock(HttpRequest.class);

		expect(repository.gated(request, ID, Offering.class), mode == Mode.OBSERVE);

		// the record factory reads the path and resolves the request id into an attribute
		verify(request, never()).getPath();
		verify(request, never()).getHeaders();
		verify(request, never()).getAttribute(eq(AccessAuditRequestId.ATTRIBUTE), any());
		verify(request, never()).setAttribute(any(), any());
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
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver,
				new PolicyDecider(decisionCache, properties),
				compositionCache, properties,
				new PolicyResourceRenderer(jsonMapper, views), CLIENT_ADDRESS, auditPublisher, cursorMemo);
		carries(FIRST_UID, FIRST_POLICY);

		expect(getAsConsumer(), false);

		verifyNoInteractions(decisionCache);
	}

	/**
	 * Root and child policies, the PDP's verdict on the child's policy, fail-open, and whether the root is admitted.
	 */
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
				// an inherited copy can come from any container writer, so fail-open does not lift the collision
				Arguments.of(Named.of("uid collision, fail-open", shared), colliding, true, true, false));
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
				new PolicyResolver(delegate, carriers, compositionCache, properties),
				new PolicyDecider(decisionCache, properties), compositionCache, properties,
				new PolicyResourceRenderer(JSON_MAPPER, views), CLIENT_ADDRESS, auditPublisher, cursorMemo);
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
		// a collision is unreadable on its own and fails closed first, so no body under that uid is asked about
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

	static Stream<Arguments> unusableCreatedIds() {
		return Stream.of(PolicyCarriers.UNGOVERNED, PolicyCarriers.NO_ID, PolicyCarriers.FOREIGN_TYPE)
				.map(Arguments::of);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("unusableCreatedIds")
	void aCreateWithoutUsableIdEvictsNothing(String unusableReason) {
		cachedNodes.put(CompositionCache.nodeKey(IDS), CACHED_NODE);
		when(policyCarriers.idOf(ENTITY)).thenReturn(new PolicyCarriers.ListedId(null, unusableReason));
		when(delegate.createDomainEntity(ENTITY)).thenReturn(Mono.empty());

		StepVerifier.create(asSubject(CONSUMER, () -> repository.createDomainEntity(ENTITY))).verifyComplete();

		assertTrue(cachedNodes.containsKey(CompositionCache.nodeKey(IDS)));
	}

	static Stream<Named<Function<EntityRepository, Mono<Void>>>> writes() {
		return Stream.of(
				Named.of("createDomainEntity", r -> r.createDomainEntity(ENTITY)),
				Named.of("updateDomainEntity", r -> r.updateDomainEntity(IDS, ENTITY)),
				Named.of("deleteDomainEntity", r -> r.deleteDomainEntity(ID)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aSuccessfulWriteEvictsTheId(Function<EntityRepository, Mono<Void>> write) {
		cachedNodes.put(CompositionCache.nodeKey(IDS), CACHED_NODE);
		identifiesTheCreatedEntity();
		when(write.apply(delegate)).thenReturn(Mono.empty());

		StepVerifier.create(asSubject(CONSUMER, () -> write.apply(repository))).verifyComplete();

		assertFalse(cachedNodes.containsKey(CompositionCache.nodeKey(IDS)));
		verifyNoInteractions(policyResolver, decisionCache);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aFailedWriteKeepsItsErrorAndDoesNotEvict(Function<EntityRepository, Mono<Void>> write) {
		cachedNodes.put(CompositionCache.nodeKey(IDS), CACHED_NODE);
		identifiesTheCreatedEntity();
		IllegalStateException failure = new IllegalStateException("write failed");
		when(write.apply(delegate)).thenReturn(Mono.error(failure));

		StepVerifier.create(write.apply(repository)).expectErrorMatches(error -> error == failure).verify();

		assertTrue(cachedNodes.containsKey(CompositionCache.nodeKey(IDS)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aFailingEvictionDoesNotFailTheWrite(Function<EntityRepository, Mono<Void>> write) {
		identifiesTheCreatedEntity();
		var cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, cachedNodes);
		when(cacheManager.getCache(CompositionCache.CACHE_NAME).async().invalidate(any()))
				.thenReturn(CompletableFuture.failedFuture(new IllegalStateException("cache down")));
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver,
				new PolicyDecider(decisionCache, properties),
				TestCaches.compositionCache(cacheManager), properties, new PolicyResourceRenderer(JSON_MAPPER, views),
				CLIENT_ADDRESS, auditPublisher, cursorMemo);
		AtomicInteger writes = new AtomicInteger();
		when(write.apply(delegate)).thenReturn(Mono.fromRunnable(writes::incrementAndGet));

		StepVerifier.create(write.apply(repository)).verifyComplete();

		assertEquals(1, writes.get());
	}

	/** A create evicts by the carrier's id, an update or delete by its argument. */
	private void identifiesTheCreatedEntity() {
		when(policyCarriers.idOf(ENTITY)).thenReturn(new PolicyCarriers.ListedId(ID, null));
	}

	private static final String ALLOWED_UID = "urn:policy:allowed";
	private static final String DENIED_UID = "urn:policy:denied";
	private static final String DENIED_MARKER = "denied-";
	private static final String ALLOWED_MARKER = "allowed-";
	private static final String OFFERING_ID_PREFIX = "urn:ngsi-ld:" + TYPE + ":";
	private static final int STORED = 12;
	// every third stored offering, starting at index 1, is denied
	private static final int DENIED_EVERY = 3;
	private static final int DENIED_REMAINDER = 1;
	private static final int SMALL_MAX_SCAN = 2;
	private static final int DEGRADING_MAX_SCAN = STORED - 1;
	private static final int SINGLE_LIST = 1;
	private static final Subject OTHER_CONSUMER = Subject.of("did:web:other-consumer", Map.of(), Instant.EPOCH,
			TestTokens.UNVALIDATED_TOKEN);
	private static final int SMALL_LIMIT = 2;
	private static final int OBSERVED_OFFSET = 1;
	private static final int OBSERVED_LIMIT = 6;
	private static final String DELEGATE_THREAD = "list-delegate";
	private static final String WORKER_THREAD_PREFIX = "boundedElastic";
	private static final Duration BLOCK_TIMEOUT = Duration.ofSeconds(10);
	private static final long RENDER_DELAY_MILLIS = 20;
	private static final Offering ID_LESS = new Offering(null);
	private static final int UNUSABLE_IN_LIST = 2;
	/** Listed through a client's {@code type} filter into a class its id's type segment does not map. */
	private static final Offering FOREIGN_TYPED = new Offering("urn:ngsi-ld:product-specification:hidden");
	private static final Function<String, Class<? extends Object>> POLYMORPHIC_TYPE_TO_CLASS = type -> Offering.class;
	private static final String PDP_TIMEOUT = "PDP timed out";
	private static final String FIRST_ADDRESS = "192.0.2.1";
	private static final String SECOND_ADDRESS = "192.0.2.2";

	private static final ListCall FIND_ENTITIES = new ListCall("findEntities",
			(r, o, l) -> r.findEntities(o, l, Offering.class, QUERY, IDS, TYPES),
			d -> d.findEntities(any(), any(), eq(Offering.class), same(QUERY), eq(IDS), eq(TYPES)));
	private static final ListCall FIND_ENTITIES_BY_TYPE = new ListCall("findEntities by type",
			(r, o, l) -> r.findEntities(o, l, TYPES, Offering.class, QUERY),
			d -> d.findEntities(any(), any(), eq(Offering.class), same(QUERY), isNull(), eq(TYPES)));
	private static final ListCall FIND_ENTITIES_POLYMORPHIC = new ListCall("findEntitiesPolymorphic",
			(r, o, l) -> r.findEntitiesPolymorphic(o, l, TYPES, QUERY, IDS, POLYMORPHIC_TYPE_TO_CLASS),
			d -> d.findEntitiesPolymorphic(any(), any(), eq(TYPES), same(QUERY), eq(IDS),
					same(POLYMORPHIC_TYPE_TO_CLASS)));

	private final List<List<Integer>> fetches = new CopyOnWriteArrayList<>();
	private Scheduler delegateScheduler = Schedulers.immediate();
	private RecordingView recordingView;

	record Other(String id) {
	}

	/** How a client calls one list overload. */
	interface ListInvocation {
		Mono<? extends PagedResult<?>> invoke(EntityRepository repository, Integer offset, Integer limit);
	}

	/** A list overload and the delegate call it must reach, as matchers, so it can be both stubbed and verified. */
	record ListCall(String name, ListInvocation client, Function<EntityRepository, Mono<?>> delegateCall) {

		@Override
		public String toString() {
			return name;
		}
	}

	/** Renders every {@link Offering} as {@link #VIEW}, recording the entity and thread, slowed per entity. */
	static class RecordingView implements PolicyResourceView<Offering> {

		final List<Offering> rendered = new CopyOnWriteArrayList<>();
		final List<String> threads = new CopyOnWriteArrayList<>();
		private final Function<Offering, Long> delayMillis;

		RecordingView(Function<Offering, Long> delayMillis) {
			this.delayMillis = delayMillis;
		}

		@Override
		public Class<Offering> viewedType() {
			return Offering.class;
		}

		@Override
		public Object view(Offering entity) {
			rendered.add(entity);
			threads.add(Thread.currentThread().getName());
			try {
				Thread.sleep(delayMillis.apply(entity));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return VIEW;
		}
	}

	static Stream<ListCall> listCalls() {
		return Stream.of(FIND_ENTITIES, FIND_ENTITIES_BY_TYPE, FIND_ENTITIES_POLYMORPHIC);
	}

	private static List<Object> offerings(int count) {
		return IntStream.range(0, count).<Object>mapToObj(index -> new Offering(OFFERING_ID_PREFIX
				+ (index % DENIED_EVERY == DENIED_REMAINDER ? DENIED_MARKER : ALLOWED_MARKER) + index)).toList();
	}

	private static boolean denied(Object entity) {
		return entity instanceof Offering offering && offering.id() != null && offering.id().contains(DENIED_MARKER);
	}

	private static List<Object> permitted(List<Object> entities) {
		return entities.stream().filter(entity -> !denied(entity)).toList();
	}

	/** Every listed offering carries one policy, which the PDP denies for the {@link #DENIED_MARKER} ids. */
	private void governsListedOfferings() {
		rendersWith(new RecordingView(entity -> 0L));
		when(policyCarriers.idOf(any())).thenAnswer(invocation -> {
			if (invocation.getArgument(0) == FOREIGN_TYPED) {
				return new PolicyCarriers.ListedId(null, PolicyCarriers.FOREIGN_TYPE);
			}
			return invocation.getArgument(0) instanceof Offering offering && offering.id() != null
					? new PolicyCarriers.ListedId(URI.create(offering.id()), null)
					: new PolicyCarriers.ListedId(null, PolicyCarriers.NO_ID);
		});
		when(policyResolver.resolveListed(any(), any(), eq(PolicyScope.CATALOG))).thenAnswer(invocation -> Mono.just(
				new ResolvedPolicies(Map.of(denied(invocation.getArgument(0)) ? DENIED_UID : ALLOWED_UID,
						FIRST_POLICY), List.of())));
		decides(ALLOWED_UID, true);
		decides(DENIED_UID, false);
	}

	private void rendersWith(RecordingView view) {
		recordingView = view;
		when(views.find(Offering.class)).thenReturn(Optional.of(view));
	}

	private void stores(ListCall listCall, List<Object> entities) {
		storesReporting(listCall, entities, entities.size());
	}

	/** Stores {@code entities} behind a storage that reports {@code reportedTotal}, stale when it differs. */
	private void storesReporting(ListCall listCall, List<Object> entities, int reportedTotal) {
		when(listCall.delegateCall().apply(delegate)).thenAnswer(invocation -> serve(entities,
				invocation.getArgument(0), invocation.getArgument(1), reportedTotal));
	}

	/** One storage page, as the adapters cut it: a null offset is the first entity, a null limit is unpaged. */
	private Mono<PagedResult<Object>> serve(List<Object> entities, Integer offset, Integer limit) {
		return serve(entities, offset, limit, entities.size());
	}

	private Mono<PagedResult<Object>> serve(List<Object> entities, Integer offset, Integer limit,
			int reportedTotal) {
		fetches.add(Arrays.asList(offset, limit));
		int from = Math.min(Objects.requireNonNullElse(offset, OFFSET), entities.size());
		int to = limit == null ? entities.size() : Math.min(from + limit, entities.size());
		return Mono.just(new PagedResult<>(entities.subList(from, to), offset, limit, reportedTotal))
				.publishOn(delegateScheduler);
	}

	private Mono<? extends PagedResult<?>> listAsConsumer(ListCall listCall, Integer offset, Integer limit) {
		return asSubject(CONSUMER, () -> listCall.client().invoke(repository, offset, limit));
	}

	private PagedResult<?> pageAsConsumer(ListCall listCall, Integer offset, Integer limit) {
		return listAsConsumer(listCall, offset, limit).block(BLOCK_TIMEOUT);
	}

	static Stream<Arguments> listPassThroughs() {
		return listCalls().flatMap(call -> Stream.of(Arguments.of(call, true), Arguments.of(call, false)));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@ParameterizedTest(name = "{0}, ungoverned in a request: {1}")
	@MethodSource("listPassThroughs")
	void listOutsideRequestOrOfUngovernedClassPassesThrough(ListCall listCall, boolean inRequest) {
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(!inRequest);
		Mono sentinel = Mono.just(new PagedResult<>(List.of(ENTITY), OFFSET, LIMIT, STORED));
		when(listCall.delegateCall().apply(delegate)).thenReturn(sentinel);
		Supplier<Mono<?>> list = () -> listCall.client().invoke(repository, OFFSET, LIMIT);

		assertSame(sentinel, inRequest ? asSubject(CONSUMER, list) : list.get());

		verifyNoInteractions(policyResolver, decisionCache);
	}

	static Stream<Arguments> enforcedPages() {
		return listCalls().flatMap(call -> Stream.of(Arguments.of(call, 0, SMALL_LIMIT), Arguments.of(call, 1, 3),
				Arguments.of(call, 3, LIMIT)));
	}

	@ParameterizedTest(name = "{0}, offset {1}, limit {2}")
	@MethodSource("enforcedPages")
	void enforcedListIndexesThePermittedItems(ListCall listCall, int offset, int limit) {
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);
		List<Object> permitted = permitted(stored);

		PagedResult<?> page = pageAsConsumer(listCall, offset, limit);

		assertEquals(permitted.subList(offset, Math.min(offset + limit, permitted.size())), page.items());
		assertEquals(offset, page.offset());
		assertEquals(limit, page.limit());
		// the query, ids and types reach every delegate call untouched
		listCall.delegateCall().apply(verify(delegate, atLeastOnce()));
		verifyNoMoreInteractions(delegate);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void observeReturnsTheOneDelegatePageAndLogsItsDenials(ListCall listCall) {
		properties.setMode(Mode.OBSERVE);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);
		List<Object> expected = stored.subList(OBSERVED_OFFSET, OBSERVED_OFFSET + OBSERVED_LIMIT);
		AtomicReference<PagedResult<?>> page = new AtomicReference<>();

		List<ILoggingEvent> logged = infoLogged(() -> page.set(pageAsConsumer(listCall, OBSERVED_OFFSET,
				OBSERVED_LIMIT)));

		assertEquals(List.of(Arrays.asList(OBSERVED_OFFSET, OBSERVED_LIMIT)), fetches);
		assertEquals(new PagedResult<>(expected, OBSERVED_OFFSET, OBSERVED_LIMIT, STORED), page.get());
		assertEquals(expected.stream().filter(PolicyEnforcingEntityRepositoryTest::denied).count(), logged.size());
		logged.forEach(event -> assertTrue(event.getFormattedMessage().contains(DENIED_MARKER),
				event.getFormattedMessage()));
	}

	@Test
	void polymorphicListKeepsAnUngovernedItemUnderDefaultDeny() {
		properties.setDefaultDecision(Decision.DENY);
		governsListedOfferings();
		List<Object> offerings = offerings(DENIED_EVERY);
		Object allowed = offerings.getFirst();
		Other other = new Other("urn:ngsi-ld:other:1");
		stores(FIND_ENTITIES_POLYMORPHIC, List.of(offerings.get(DENIED_REMAINDER), other, allowed));

		assertEquals(List.of(other, allowed), pageAsConsumer(FIND_ENTITIES_POLYMORPHIC, OFFSET, LIMIT).items());

		verify(policyResolver, never()).resolveListed(same(other), any(), any());
	}

	static Stream<Arguments> nullPages() {
		return listCalls().flatMap(call -> Stream.of(Arguments.of(call, null, null), Arguments.of(call, null, 3),
				Arguments.of(call, 3, null)));
	}

	@ParameterizedTest(name = "{0}, offset {1}, limit {2}")
	@MethodSource("nullPages")
	void nullOffsetOrLimitIsNeitherUnboxedNorPassedUndecided(ListCall listCall, Integer offset, Integer limit) {
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);

		PagedResult<?> page = pageAsConsumer(listCall, offset, limit);

		if (limit == null) {
			assertEquals(List.of(Arrays.asList(offset, null)), fetches, "An unpaged list is read once.");
			assertEquals(permitted(stored.subList(Objects.requireNonNullElse(offset, OFFSET), STORED)), page.items());
			assertEquals(offset, page.offset());
			assertNull(page.limit());
		} else {
			assertEquals(OFFSET, fetches.getFirst().getFirst(), "A null offset is refilled from the first entity.");
			assertEquals(permitted(stored).subList(OFFSET, limit), page.items());
			assertEquals(OFFSET, page.offset());
		}
	}

	static Stream<Arguments> totalCounts() {
		int permitted = permitted(offerings(STORED)).size();
		return listCalls().flatMap(call -> Stream.of(
				Arguments.of(call, TotalCount.EXACT, SMALL_LIMIT, permitted),
				Arguments.of(call, TotalCount.OMIT, SMALL_LIMIT, null),
				Arguments.of(call, TotalCount.UPSTREAM, SMALL_LIMIT, STORED),
				// an unpaged list has no client page, so only upstream reports a total
				Arguments.of(call, TotalCount.EXACT, null, null),
				Arguments.of(call, TotalCount.OMIT, null, null),
				Arguments.of(call, TotalCount.UPSTREAM, null, STORED)));
	}

	@ParameterizedTest(name = "{0}, {1}, limit {2} -> total {3}")
	@MethodSource("totalCounts")
	void enforcedTotalFollowsTheTotalCountMode(ListCall listCall, TotalCount totalCount, Integer limit,
			Integer expected) {
		properties.setTotalCount(totalCount);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		assertEquals(expected, pageAsConsumer(listCall, OFFSET, limit).totalCount());
	}

	static Stream<Arguments> exactDegrades() {
		// the page fills within every budget; a reported total above it is routine, a stale one within it is not
		return listCalls().flatMap(call -> Stream.of(
				Arguments.of(call, DEGRADING_MAX_SCAN, STORED, Level.DEBUG),
				Arguments.of(call, DEGRADING_MAX_SCAN, DEGRADING_MAX_SCAN, Level.INFO),
				Arguments.of(call, STORED, STORED, null)));
	}

	@ParameterizedTest(name = "{0}, max-scan {1}, reported total {2}: logged at {3}")
	@MethodSource("exactDegrades")
	void aDegradedExactTotalIsLoggedOncePerList(ListCall listCall, int maxScan, int reportedTotal, Level level) {
		properties.setMaxScan(maxScan);
		governsListedOfferings();
		storesReporting(listCall, offerings(STORED), reportedTotal);
		AtomicReference<PagedResult<?>> page = new AtomicReference<>();

		List<ILoggingEvent> degraded = logged(() -> page.set(pageAsConsumer(listCall, OFFSET, SMALL_LIMIT)))
				.stream().filter(event -> event.getFormattedMessage().startsWith("No exact total")).toList();

		assertEquals(level != null, page.get().totalCount() == null);
		assertEquals(level == null ? List.of() : List.of(level), degraded.stream().map(ILoggingEvent::getLevel)
				.toList(), "One line per degraded list, none otherwise.");
		degraded.forEach(event -> assertTrue(event.getFormattedMessage().contains(PATH)
				&& event.getFormattedMessage().contains("access-policy.total-count: omit"),
				event.getFormattedMessage()));
	}

	static Stream<Arguments> observedTotalCounts() {
		return listCalls().flatMap(call -> Stream.of(TotalCount.values()).map(mode -> Arguments.of(call, mode)));
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("observedTotalCounts")
	void observeReturnsTheDelegateTotalInEveryTotalCountMode(ListCall listCall, TotalCount totalCount) {
		properties.setMode(Mode.OBSERVE);
		properties.setTotalCount(totalCount);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		assertEquals(STORED, pageAsConsumer(listCall, OBSERVED_OFFSET, OBSERVED_LIMIT).totalCount());
	}

	static Stream<Arguments> unusableIds() {
		return Stream.of(Mode.values()).flatMap(mode -> Stream.of(
				Arguments.of(mode, Named.of("an id-less entity", ID_LESS)),
				Arguments.of(mode, Named.of("an entity whose id names another type", FOREIGN_TYPED))));
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("unusableIds")
	void aGovernedEntityWithoutAUsableIdIsNeverDecided(Mode mode, Offering unusable) {
		properties.setMode(mode);
		governsListedOfferings();
		Object allowed = offerings(1).getFirst();
		List<Object> stored = List.of(unusable, allowed, unusable);
		stores(FIND_ENTITIES, stored);
		AtomicReference<PagedResult<?>> page = new AtomicReference<>();
		AtomicReference<List<ILoggingEvent>> logged = new AtomicReference<>();

		List<ILoggingEvent> warned = logged(Level.WARN,
				() -> logged.set(infoLogged(() -> page.set(pageAsConsumer(FIND_ENTITIES, OFFSET, LIMIT)))));

		assertEquals(mode == Mode.OBSERVE ? stored : List.of(allowed), page.get().items());
		assertEquals(List.of(allowed), recordingView.rendered);
		verify(policyResolver, never()).resolveListed(same(unusable), any(), any());
		verify(decisionCache, times(1)).decide(any(), any(), anyString(), anyString(), any(), any());
		assertEquals(mode == Mode.OBSERVE ? UNUSABLE_IN_LIST : 0, logged.get().size());
		logged.get().forEach(event -> assertTrue(event.getFormattedMessage().contains("resource "
				+ Offering.class.getSimpleName() + " absent"), event.getFormattedMessage()));
		assertEquals(1, warned.size(), "One WARN per list, however many entities lack a usable id.");
		assertTrue(warned.getFirst().getFormattedMessage().startsWith("Denied " + UNUSABLE_IN_LIST + " "),
				warned.getFirst().getFormattedMessage());
	}

	static Stream<Arguments> firstWindows() {
		// offset, limit, overfetch-factor, max-window, the first window
		return listCalls().flatMap(call -> Stream.of(
				Arguments.of(call, 0, LIMIT, 4, 1000, 40),
				Arguments.of(call, 5, LIMIT, 2, 1000, 30),
				Arguments.of(call, 0, LIMIT, 4, 25, 25),
				Arguments.of(call, 0, LIMIT, 4, 5, LIMIT)));
	}

	@ParameterizedTest(name = "{0}, offset {1}, limit {2}, factor {3}, max-window {4}")
	@MethodSource("firstWindows")
	void firstWindowIsSizedFromTheRemainingWork(ListCall listCall, int offset, int limit, int overfetchFactor,
			int maxWindow, int expected) {
		properties.setOverfetchFactor(overfetchFactor);
		properties.setMaxWindow(maxWindow);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		pageAsConsumer(listCall, offset, limit);

		assertEquals(List.of(OFFSET, expected), fetches.getFirst());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void anExhaustedScanBudgetFailsTheList(ListCall listCall) {
		properties.setMaxScan(SMALL_MAX_SCAN);
		governsListedOfferings();
		stores(listCall, offerings(STORED).stream().filter(PolicyEnforcingEntityRepositoryTest::denied).toList());

		StepVerifier.create(listAsConsumer(listCall, OFFSET, SMALL_LIMIT))
				.expectError(ScanBudgetExhaustedException.class)
				.verify(BLOCK_TIMEOUT);
	}

	/** Lets the first delegate call hang, so the list that makes it holds its slot until disposed. */
	private AtomicInteger firstListHangs(ListCall listCall, List<Object> stored) {
		AtomicInteger delegateCalls = new AtomicInteger();
		when(listCall.delegateCall().apply(delegate)).thenAnswer(invocation -> delegateCalls.getAndIncrement() == 0
				? Mono.never()
				: serve(stored, invocation.getArgument(0), invocation.getArgument(1)));
		return delegateCalls;
	}

	static Stream<Arguments> capacities() {
		// the process cap, the per-subject cap, and the subject a second list is made as
		return listCalls().flatMap(call -> Stream.of(
				Arguments.of(call, SINGLE_LIST, AccessPolicyProperties.DEFAULT_MAX_CONCURRENT_LISTS_PER_SUBJECT,
						OTHER_CONSUMER, ListSlots.PROCESS_CAPACITY_PROPERTY),
				Arguments.of(call, AccessPolicyProperties.DEFAULT_MAX_CONCURRENT_LISTS, SINGLE_LIST, CONSUMER,
						ListSlots.SUBJECT_CAPACITY_PROPERTY),
				Arguments.of(call, SINGLE_LIST, SINGLE_LIST, Subject.ANONYMOUS, ListSlots.PROCESS_CAPACITY_PROPERTY)));
	}

	@ParameterizedTest(name = "{0}, max {1}, per subject {2}, then as {3}")
	@MethodSource("capacities")
	void anEnforcedListBeyondACapIsRejectedUnreadAndItsSlotIsReleased(ListCall listCall, int capacity,
			int subjectCapacity, Subject second, String exceeded) {
		properties.setMaxConcurrentLists(capacity);
		properties.setMaxConcurrentListsPerSubject(subjectCapacity);
		governsListedOfferings();
		AtomicInteger delegateCalls = firstListHangs(listCall, offerings(STORED));

		Disposable held = listAsConsumer(listCall, OFFSET, SMALL_LIMIT).subscribe();
		StepVerifier.create(asSubject(second, () -> listCall.client().invoke(repository, OFFSET, SMALL_LIMIT)))
				.expectErrorSatisfies(error -> assertEquals(exceeded,
						((ListCapacityExceededException) error).property()))
				.verify(BLOCK_TIMEOUT);
		assertEquals(1, delegateCalls.get(), "A rejected list must not read storage.");

		held.dispose();
		assertEquals(SMALL_LIMIT, pageAsConsumer(listCall, OFFSET, SMALL_LIMIT).items().size(),
				"A cancelled list must release its slot.");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void anotherSubjectListsWhileOneHoldsItsSubjectCap(ListCall listCall) {
		properties.setMaxConcurrentListsPerSubject(SINGLE_LIST);
		governsListedOfferings();
		firstListHangs(listCall, offerings(STORED));

		Disposable held = listAsConsumer(listCall, OFFSET, SMALL_LIMIT).subscribe();
		try {
			PagedResult<?> page = asSubject(OTHER_CONSUMER,
					() -> listCall.client().invoke(repository, OFFSET, SMALL_LIMIT)).block(BLOCK_TIMEOUT);
			assertEquals(SMALL_LIMIT, page.items().size());
		} finally {
			held.dispose();
		}
	}

	static Stream<Arguments> pdpOutages() {
		// mode, fail-open, and whether the list ends at the outage
		return listCalls().flatMap(call -> Stream.of(
				Arguments.of(call, Mode.ENFORCE, false, true),
				Arguments.of(call, Mode.ENFORCE, true, false),
				Arguments.of(call, Mode.OBSERVE, false, false)));
	}

	@ParameterizedTest(name = "{0}, {1}, fail-open {2} -> ends {3}")
	@MethodSource("pdpOutages")
	void aPdpOutageEndsAnEnforcedListAtOnce(ListCall listCall, Mode mode, boolean failOpen, boolean ends) {
		properties.setMode(mode);
		properties.setFailOpen(failOpen);
		governsListedOfferings();
		when(decisionCache.decide(anyString(), any(), anyString(), anyString(), any(), any()))
				.thenAnswer(invocation -> Mono.just(AccessDecision.failure(invocation.getArgument(0), PDP_TIMEOUT,
						failOpen)));
		stores(listCall, offerings(STORED));

		if (ends) {
			StepVerifier.create(listAsConsumer(listCall, OFFSET, SMALL_LIMIT))
					.expectError(PolicyDecisionPointUnavailableException.class)
					.verify(BLOCK_TIMEOUT);
			assertEquals(1, fetches.size(), "An outage must not scan on to the next window.");
			// decisions already in flight when the first failure arrives may still complete
			verify(decisionCache, atMost(PageRefill.DECISION_CONCURRENCY))
					.decide(anyString(), any(), anyString(), anyString(), any(), any());
		} else {
			assertEquals(SMALL_LIMIT, pageAsConsumer(listCall, OFFSET, SMALL_LIMIT).items().size());
		}
	}

	private Mono<? extends PagedResult<?>> listAnonymouslyFrom(ListCall listCall, String address) {
		Supplier<Mono<? extends PagedResult<?>>> list = () -> listCall.client().invoke(repository, OFFSET, SMALL_LIMIT);
		return ServerRequestContext.with(HttpRequest.GET(PATH).header(CLIENT_ADDRESS_HEADER, address)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, Subject.ANONYMOUS), list);
	}

	static Stream<Arguments> anonymousAddresses() {
		return listCalls().flatMap(call -> Stream.of(Arguments.of(call, FIRST_ADDRESS, false),
				Arguments.of(call, SECOND_ADDRESS, true)));
	}

	@ParameterizedTest(name = "{0}, then from {1} -> listed {2}")
	@MethodSource("anonymousAddresses")
	void anonymousListsHoldTheSubjectCapPerClientAddress(ListCall listCall, String secondAddress, boolean listed) {
		properties.setMaxConcurrentListsPerSubject(SINGLE_LIST);
		governsListedOfferings();
		firstListHangs(listCall, offerings(STORED));

		Disposable held = listAnonymouslyFrom(listCall, FIRST_ADDRESS).subscribe();
		try {
			if (listed) {
				assertEquals(SMALL_LIMIT, listAnonymouslyFrom(listCall, secondAddress).block(BLOCK_TIMEOUT).items()
						.size());
			} else {
				StepVerifier.create(listAnonymouslyFrom(listCall, secondAddress))
						.expectErrorSatisfies(error -> assertEquals(ListSlots.SUBJECT_CAPACITY_PROPERTY,
								((ListCapacityExceededException) error).property()))
						.verify(BLOCK_TIMEOUT);
			}
		} finally {
			held.dispose();
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void observeWithoutASlotReturnsTheDelegatePageUndecided(ListCall listCall) {
		properties.setMaxConcurrentLists(SINGLE_LIST);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		AtomicInteger delegateCalls = firstListHangs(listCall, stored);
		// only an enforced list holds a slot while storage hangs, so take the only one in enforce
		Disposable held = listAsConsumer(listCall, OFFSET, SMALL_LIMIT).subscribe();
		properties.setMode(Mode.OBSERVE);
		try {
			PagedResult<?> page = pageAsConsumer(listCall, OFFSET, SMALL_LIMIT);

			assertEquals(new PagedResult<>(stored.subList(OFFSET, SMALL_LIMIT), OFFSET, SMALL_LIMIT, STORED), page);
			assertEquals(2, delegateCalls.get(), "Observe reads storage once, as with the feature off.");
			assertTrue(recordingView.rendered.isEmpty(), "Nothing is decided without a slot.");
			verifyNoInteractions(decisionCache);
		} finally {
			held.dispose();
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void observeDecidesAtMostMaxScanItemsOfThePage(ListCall listCall) {
		properties.setMode(Mode.OBSERVE);
		properties.setMaxScan(SMALL_MAX_SCAN);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);

		PagedResult<?> page = pageAsConsumer(listCall, OFFSET, STORED);

		assertEquals(new PagedResult<>(stored, OFFSET, STORED, STORED), page);
		// decided concurrently, so in any order
		assertEquals(Set.copyOf(stored.subList(OFFSET, SMALL_MAX_SCAN)), Set.copyOf(recordingView.rendered));
	}

	static Stream<Arguments> callsAndModes() {
		return listCalls().flatMap(call -> Stream.of(Mode.values()).map(mode -> Arguments.of(call, mode)));
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("callsAndModes")
	void decisionsRenderOffTheDelegateThreadInStorageOrder(ListCall listCall, Mode mode) {
		properties.setMode(mode);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		// the earlier an entity is stored, the later its render completes
		rendersWith(new RecordingView(entity -> (STORED - stored.indexOf(entity)) * RENDER_DELAY_MILLIS));
		Scheduler delegateThread = Schedulers.newSingle(DELEGATE_THREAD);
		delegateScheduler = delegateThread;
		try {
			stores(listCall, stored);

			PagedResult<?> page = pageAsConsumer(listCall, OFFSET, STORED);

			assertEquals(mode == Mode.OBSERVE ? stored : permitted(stored), page.items());
			assertEquals(STORED, recordingView.threads.size());
			recordingView.threads.forEach(name -> assertTrue(name.startsWith(WORKER_THREAD_PREFIX), name));
		} finally {
			delegateThread.dispose();
		}
	}

	private static final int NO_LIST_CAPACITY = 0;

	private Mono<? extends PagedResult<?>> listWithRequestId(ListCall listCall, Integer offset, Integer limit) {
		HttpRequest<Object> request = HttpRequest.GET(PATH).header(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER);
		return ServerRequestContext.with(request,
				(Supplier<Mono<? extends PagedResult<?>>>) () -> listCall.client().invoke(repository, offset, limit));
	}

	private List<AccessAuditRecord.ListSummary> summaries() {
		return auditPublisher.records.stream().filter(AccessAuditRecord.ListSummary.class::isInstance)
				.map(AccessAuditRecord.ListSummary.class::cast).toList();
	}

	private AccessAuditRecord.ListSummary singleSummary() {
		List<AccessAuditRecord.ListSummary> summaries = summaries();
		assertEquals(1, summaries.size(), "Exactly one summary per list: " + auditPublisher.records);
		return summaries.getFirst();
	}

	/** The per-entity records, timestamps cleared, as a set: a list decides concurrently, in any order. */
	private Set<AccessAuditRecord.Decision> untimedDecisions() {
		return auditPublisher.records.stream().filter(AccessAuditRecord.Decision.class::isInstance)
				.map(record -> RecordingAuditPublisher.untimed((AccessAuditRecord.Decision) record))
				.collect(Collectors.toSet());
	}

	private static AccessAuditRecord.ListSummary untimed(AccessAuditRecord.ListSummary summary) {
		return new AccessAuditRecord.ListSummary(Instant.EPOCH, summary.scope(), summary.resourceTypes(),
				summary.subject(), summary.method(), summary.path(), summary.requestId(), summary.decided(),
				summary.permitted(), summary.denied(), summary.undecided(), summary.deniedByReason(),
				summary.deniedByPolicy(), summary.policiesTruncated(), summary.outcome());
	}

	private static String listedTypes(ListCall listCall) {
		return listCall == FIND_ENTITIES_POLYMORPHIC ? TYPES : Offering.class.getSimpleName();
	}

	static Stream<Arguments> callsDetailsAndModes() {
		return listCalls().flatMap(call -> Stream.of(ListDetail.values()).flatMap(detail -> Stream.of(Mode.values())
				.map(mode -> Arguments.of(call, detail, mode))));
	}

	@ParameterizedTest(name = "{0}, {1}, {2}")
	@MethodSource("callsDetailsAndModes")
	void aListPublishesOneSummaryAndTheDetailItAsksFor(ListCall listCall, ListDetail detail, Mode mode) {
		properties.setMode(mode);
		properties.getAudit().setEnabled(true);
		properties.getAudit().setListDetail(detail);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		listWithRequestId(listCall, OFFSET, LIMIT).block(BLOCK_TIMEOUT);

		// enforce scans the whole collection to fill its page, observe decides the one page storage returns
		long decided = recordingView.rendered.size();
		long denied = recordingView.rendered.stream().filter(PolicyEnforcingEntityRepositoryTest::denied).count();
		assertEquals(mode == Mode.ENFORCE ? STORED : LIMIT, decided);
		assertEquals(new AccessAuditRecord.ListSummary(Instant.EPOCH, PolicyScope.CATALOG.value(),
				listedTypes(listCall), CONSUMER.identity(), HttpMethod.GET.name(), PATH, REQUEST_ID, decided,
				decided - denied, denied, 0, Map.of(AccessAuditReason.POLICY, denied), Map.of(DENIED_UID, denied),
				false, AccessAuditRecord.ListSummary.Outcome.COMPLETED), untimed(singleSummary()));
		long expectedRecords = switch (detail) {
			case SUMMARY -> 0;
			case DENIED -> denied;
			case ALL -> decided;
		};
		assertEquals(expectedRecords, auditPublisher.records.size() - 1L);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void anEnforcedPdpOutagePublishesAFailedSummary(ListCall listCall) {
		properties.getAudit().setEnabled(true);
		governsListedOfferings();
		when(decisionCache.decide(anyString(), any(), anyString(), anyString(), any(), any()))
				.thenAnswer(invocation -> Mono.just(AccessDecision.failure(invocation.getArgument(0), PDP_TIMEOUT,
						false)));
		stores(listCall, offerings(STORED));

		StepVerifier.create(listAsConsumer(listCall, OFFSET, SMALL_LIMIT))
				.expectError(PolicyDecisionPointUnavailableException.class)
				.verify(BLOCK_TIMEOUT);

		AccessAuditRecord.ListSummary summary = singleSummary();
		assertEquals(AccessAuditRecord.ListSummary.Outcome.FAILED, summary.outcome());
		assertTrue(summary.denied() >= 1, summary.toString());
		assertEquals(summary.denied(), summary.deniedByReason().get(AccessAuditReason.PDP_UNAVAILABLE));
		assertEquals(summary.permitted() + summary.denied(), summary.decided());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void anUnpagedListAuditsTheSameInEitherMode(ListCall listCall) {
		properties.getAudit().setEnabled(true);
		properties.getAudit().setListDetail(ListDetail.ALL);
		governsListedOfferings();
		stores(listCall, offerings(STORED));
		Map<Mode, Set<AccessAuditRecord.Decision>> decisions = new LinkedHashMap<>();
		Map<Mode, AccessAuditRecord.ListSummary> summaries = new LinkedHashMap<>();
		for (Mode mode : Mode.values()) {
			properties.setMode(mode);
			auditPublisher.records.clear();

			listWithRequestId(listCall, OFFSET, null).block(BLOCK_TIMEOUT);

			decisions.put(mode, untimedDecisions());
			summaries.put(mode, untimed(singleSummary()));
		}

		assertEquals(STORED, decisions.get(Mode.ENFORCE).size());
		assertEquals(decisions.get(Mode.ENFORCE), decisions.get(Mode.OBSERVE));
		assertEquals(summaries.get(Mode.ENFORCE), summaries.get(Mode.OBSERVE));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void everyEntityObserveDecidesOnAPageIsDecidedAlikeByEnforce(ListCall listCall) {
		properties.getAudit().setEnabled(true);
		properties.getAudit().setListDetail(ListDetail.ALL);
		governsListedOfferings();
		stores(listCall, offerings(STORED));
		Map<Mode, Set<AccessAuditRecord.Decision>> decisions = new LinkedHashMap<>();
		for (Mode mode : Mode.values()) {
			properties.setMode(mode);
			auditPublisher.records.clear();

			listWithRequestId(listCall, OFFSET, OBSERVED_LIMIT).block(BLOCK_TIMEOUT);

			decisions.put(mode, untimedDecisions());
		}

		Set<AccessAuditRecord.Decision> observed = decisions.get(Mode.OBSERVE);
		Set<AccessAuditRecord.Decision> enforced = decisions.get(Mode.ENFORCE);
		assertEquals(OBSERVED_LIMIT, observed.size());
		assertTrue(observed.stream().anyMatch(record -> !record.permitted()), "The page holds a denial.");
		assertTrue(enforced.containsAll(observed), "Observe " + observed + " not within enforce " + enforced);
		assertTrue(enforced.size() >= observed.size());
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("callsAndModes")
	@SuppressWarnings("unchecked")
	void aListWithTheAuditOffAuditsNothing(ListCall listCall, Mode mode) {
		properties.setMode(mode);
		properties.getAudit().setListDetail(ListDetail.ALL);
		governsListedOfferings();
		stores(listCall, offerings(STORED));
		HttpRequest<Object> request = mock(HttpRequest.class);
		when(request.getAttribute(SubjectResolutionFilter.SUBJECT_ATTR, Subject.class))
				.thenReturn(Optional.of(CONSUMER));

		ServerRequestContext.with(request, (Supplier<Mono<? extends PagedResult<?>>>) () -> listCall.client()
				.invoke(repository, OFFSET, LIMIT)).block(BLOCK_TIMEOUT);

		assertEquals(List.of(), auditPublisher.records);
		verify(request, never()).getHeaders();
		verify(request, never()).getAttribute(eq(AccessAuditRequestId.ATTRIBUTE), any());
		verify(request, never()).setAttribute(any(), any());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void observeCountsThePageItemsPastMaxScanAsUndecided(ListCall listCall) {
		properties.setMode(Mode.OBSERVE);
		properties.getAudit().setEnabled(true);
		properties.setMaxScan(SMALL_MAX_SCAN);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		pageAsConsumer(listCall, OFFSET, STORED);

		AccessAuditRecord.ListSummary summary = singleSummary();
		assertEquals(SMALL_MAX_SCAN, summary.decided());
		assertEquals(STORED - SMALL_MAX_SCAN, summary.undecided());
		assertEquals(AccessAuditRecord.ListSummary.Outcome.COMPLETED, summary.outcome());
	}

	static Stream<Arguments> callsAndMaxScans() {
		return listCalls().flatMap(call -> Stream.of(AccessPolicyProperties.DEFAULT_MAX_SCAN, SMALL_MAX_SCAN)
				.map(maxScan -> Arguments.of(call, maxScan)));
	}

	@ParameterizedTest(name = "{0}, max-scan {1}")
	@MethodSource("callsAndMaxScans")
	void observeWithoutASlotCountsTheWholePageAsUndecided(ListCall listCall, int maxScan) {
		properties.setMode(Mode.OBSERVE);
		properties.getAudit().setEnabled(true);
		properties.setMaxScan(maxScan);
		properties.setMaxConcurrentLists(NO_LIST_CAPACITY);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		pageAsConsumer(listCall, OFFSET, STORED);

		AccessAuditRecord.ListSummary summary = singleSummary();
		assertEquals(0, summary.decided());
		assertEquals(STORED, summary.undecided());
		assertEquals(AccessAuditRecord.ListSummary.Outcome.COMPLETED, summary.outcome());
	}

	static Stream<Arguments> observeLines() {
		return Stream.of(ListDetail.values()).flatMap(detail -> Stream.of(true, false)
				.map(enabled -> Arguments.of(detail, enabled)));
	}

	@ParameterizedTest(name = "{0}, audit enabled {1}")
	@MethodSource("observeLines")
	void anObservedListDenialIsLoggedOnlyWithoutItsOwnRecord(ListDetail detail, boolean auditEnabled) {
		properties.setMode(Mode.OBSERVE);
		properties.getAudit().setEnabled(auditEnabled);
		properties.getAudit().setListDetail(detail);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(FIND_ENTITIES, stored);
		long denied = stored.stream().filter(PolicyEnforcingEntityRepositoryTest::denied).count();

		List<ILoggingEvent> logged = infoLogged(() -> pageAsConsumer(FIND_ENTITIES, OFFSET, STORED));

		boolean ownRecords = auditEnabled && detail != ListDetail.SUMMARY;
		assertEquals(ownRecords ? 0 : denied, logged.size());
		assertEquals(ownRecords ? denied : 0, auditPublisher.records.stream()
				.filter(record -> record instanceof AccessAuditRecord.Decision decision && !decision.permitted())
				.count());
	}

	private static final Duration MEMO_TOKEN_LIFETIME = Duration.ofDays(1);
	// CONSUMER's token expired at the epoch, so the memo, bounded by the token, would record nothing for it
	private static final Subject MEMO_CONSUMER = Subject.of("did:web:consumer", Map.of(),
			Instant.EPOCH.plus(MEMO_TOKEN_LIFETIME), TestTokens.UNVALIDATED_TOKEN);
	private static final Subject OTHER_MEMO_CONSUMER = Subject.of("did:web:other-consumer", Map.of(),
			Instant.EPOCH.plus(MEMO_TOKEN_LIFETIME), TestTokens.UNVALIDATED_TOKEN);
	/** Page 0 of {@link #SMALL_LIMIT} ends at the second permitted offering, stored at index 2. */
	private static final int FIRST_BOUNDARY_INDEX = 2;
	private static final Duration PAGE_GAP = Duration.ofSeconds(20);
	private static final Duration MEMO_LIFETIME = Duration.ofSeconds(60);
	/** Reaches page 0 from storage offset 0, but not the pages at filtered offset 4 and 6, ending at index 8 and 11. */
	private static final int CHAINED_MAX_SCAN = 6;
	/** The last page of {@link #SMALL_LIMIT} over the eight permitted of the {@link #STORED} offerings. */
	private static final int LAST_PAGE_OFFSET = 6;
	private static final String FLAKY_UID = "urn:policy:flaky";
	private static final Offering INSERTED = new Offering(OFFERING_ID_PREFIX + ALLOWED_MARKER + "inserted");

	/** How storage changes between two pages so that the entry page 0 recorded is stale. */
	enum StaleChange {
		SHIFTED_BOUNDARY, DENIED_BOUNDARY
	}

	// a fixed request id, so the audit records of two requests compare equal
	private PagedResult<?> pageAs(Subject subject, ListCall listCall, int offset) {
		HttpRequest<Object> request = HttpRequest.GET(PATH).header(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, subject);
		return ServerRequestContext.with(request, (Supplier<Mono<? extends PagedResult<?>>>) () -> listCall.client()
				.invoke(repository, offset, SMALL_LIMIT)).block(BLOCK_TIMEOUT);
	}

	private void decoratesWith(CursorMemo memo) {
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver,
				new PolicyDecider(decisionCache, properties), compositionCache, properties,
				new PolicyResourceRenderer(JSON_MAPPER, views), CLIENT_ADDRESS, auditPublisher, memo);
	}

	private void governedBy(Object entity, String uid) {
		when(policyResolver.resolveListed(same(entity), any(), eq(PolicyScope.CATALOG)))
				.thenReturn(Mono.just(new ResolvedPolicies(Map.of(uid, FIRST_POLICY), List.of())));
	}

	/** Applies {@code change} to {@code stored} and returns the offerings a rescan admits afterwards. */
	private List<Object> changes(StaleChange change, List<Object> stored) {
		Object boundary = stored.get(FIRST_BOUNDARY_INDEX);
		switch (change) {
			case SHIFTED_BOUNDARY -> stored.addFirst(INSERTED);
			case DENIED_BOUNDARY -> governedBy(boundary, DENIED_UID);
		}
		return permitted(stored).stream().filter(entity -> change != StaleChange.DENIED_BOUNDARY || entity != boundary)
				.toList();
	}

	private List<CursorMemo.Entry> memoEntries() {
		return memoStore.values().stream().filter(CursorMemo.Entry.class::isInstance).map(CursorMemo.Entry.class::cast)
				.toList();
	}

	private int firstFetchOffset() {
		return fetches.getFirst().getFirst();
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void aSequentialPageIsServedFromOneDelegateCall(ListCall listCall) {
		// an exact total scans on to the end of the collection
		properties.setTotalCount(TotalCount.OMIT);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);
		pageAs(MEMO_CONSUMER, listCall, OFFSET);
		fetches.clear();

		PagedResult<?> page = pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT);

		assertEquals(permitted(stored).subList(SMALL_LIMIT, 2 * SMALL_LIMIT), page.items());
		assertEquals(1, fetches.size(), "A memoised page needs one delegate call: " + fetches);
		assertEquals(FIRST_BOUNDARY_INDEX, firstFetchOffset(), "It resumes at the boundary.");
	}

	static Stream<Arguments> staleResumes() {
		return listCalls().flatMap(call -> Stream.of(StaleChange.values()).map(change -> Arguments.of(call, change)));
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("staleResumes")
	void aStaleEntryRescansAndReturnsTheUnmemoisedPage(ListCall listCall, StaleChange change) {
		governsListedOfferings();
		List<Object> stored = new ArrayList<>(offerings(STORED));
		stores(listCall, stored);
		pageAs(MEMO_CONSUMER, listCall, OFFSET);
		List<Object> admitted = changes(change, stored);
		fetches.clear();

		PagedResult<?> page = pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT);

		assertEquals(admitted.subList(SMALL_LIMIT, 2 * SMALL_LIMIT), page.items());
		assertEquals(FIRST_BOUNDARY_INDEX, firstFetchOffset(), "The entry is tried first.");
		assertEquals(OFFSET, fetches.get(1).getFirst(), "A stale entry rescans from storage offset 0.");
	}

	static Stream<Arguments> unmemoisedLists() {
		return listCalls().flatMap(call -> Stream.of(Arguments.of(call, Mode.OBSERVE, SMALL_LIMIT),
				Arguments.of(call, Mode.ENFORCE, null)));
	}

	@ParameterizedTest(name = "{0}, {1}, limit {2}")
	@MethodSource("unmemoisedLists")
	void observeAndUnpagedListsNeverTouchTheMemo(ListCall listCall, Mode mode, Integer limit) {
		properties.setMode(mode);
		CursorMemo untouched = mock(CursorMemo.class);
		decoratesWith(untouched);
		governsListedOfferings();
		stores(listCall, offerings(STORED));

		asSubject(MEMO_CONSUMER, () -> listCall.client().invoke(repository, OFFSET, limit)).block(BLOCK_TIMEOUT);
		asSubject(MEMO_CONSUMER, () -> listCall.client().invoke(repository, SMALL_LIMIT, limit)).block(BLOCK_TIMEOUT);

		verifyNoInteractions(untouched);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void aDisabledMemoListsExactlyAsBefore(ListCall listCall) {
		properties.getCursorMemo().setEnabled(false);
		CursorMemo untouched = mock(CursorMemo.class);
		decoratesWith(untouched);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);
		pageAs(MEMO_CONSUMER, listCall, OFFSET);
		fetches.clear();

		PagedResult<?> page = pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT);

		assertEquals(permitted(stored).subList(SMALL_LIMIT, 2 * SMALL_LIMIT), page.items());
		assertEquals(OFFSET, firstFetchOffset(), "Without the memo every page scans from storage offset 0.");
		verifyNoInteractions(untouched);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void twoSubjectsNeverShareAnEntry(ListCall listCall) {
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);
		pageAs(MEMO_CONSUMER, listCall, OFFSET);
		fetches.clear();

		PagedResult<?> page = pageAs(OTHER_MEMO_CONSUMER, listCall, SMALL_LIMIT);

		assertEquals(permitted(stored).subList(SMALL_LIMIT, 2 * SMALL_LIMIT), page.items());
		assertEquals(OFFSET, firstFetchOffset(), "Another subject's entry must be a miss.");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("writes")
	void aDirectGovernedWriteMakesEveryEntryStale(Function<EntityRepository, Mono<Void>> write) {
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(FIND_ENTITIES, stored);
		when(write.apply(delegate)).thenReturn(Mono.empty());
		pageAs(MEMO_CONSUMER, FIND_ENTITIES, OFFSET);

		write.apply(repository).block(BLOCK_TIMEOUT);
		fetches.clear();
		PagedResult<?> page = pageAs(MEMO_CONSUMER, FIND_ENTITIES, SMALL_LIMIT);

		assertEquals(permitted(stored).subList(SMALL_LIMIT, 2 * SMALL_LIMIT), page.items());
		assertEquals(OFFSET, firstFetchOffset(), "An entry recorded before a governed write must be a miss.");
	}

	@Test
	void aChainedEntryExpiresAtTheLifetimeOfItsWalkOrigin() {
		properties.getCursorMemo().setTtl(MEMO_LIFETIME);
		properties.setDecisionTtl(MEMO_LIFETIME);
		properties.setMaxScan(CHAINED_MAX_SCAN);
		properties.setTotalCount(TotalCount.OMIT);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(FIND_ENTITIES, stored);
		List<Object> permitted = permitted(stored);
		long origin = clock.millis();
		// pages 0, 2 and 4, each 20 s after the previous one; page 4 lies beyond a rescan's reach
		for (int offset = OFFSET; offset < LAST_PAGE_OFFSET; offset += SMALL_LIMIT) {
			assertEquals(permitted.subList(offset, offset + SMALL_LIMIT),
					pageAs(MEMO_CONSUMER, FIND_ENTITIES, offset).items());
			clock.advance(PAGE_GAP);
		}

		CursorMemo.Entry chained = memoEntries().stream()
				.max(Comparator.comparingInt(CursorMemo.Entry::storageOffset)).orElseThrow();
		assertEquals(origin, chained.prefixSince(), "A resumed scan carries the walk origin over.");
		assertEquals(origin + MEMO_LIFETIME.toMillis(), chained.validUntil());
		StepVerifier.create(asSubject(MEMO_CONSUMER,
						() -> FIND_ENTITIES.client().invoke(repository, LAST_PAGE_OFFSET, SMALL_LIMIT)))
				.expectError(ScanBudgetExhaustedException.class)
				.verify(BLOCK_TIMEOUT);

		// restarting from offset 0 starts a new walk origin, which reaches every page again
		for (int offset = OFFSET; offset <= LAST_PAGE_OFFSET; offset += SMALL_LIMIT) {
			assertEquals(permitted.subList(offset, offset + SMALL_LIMIT),
					pageAs(MEMO_CONSUMER, FIND_ENTITIES, offset).items());
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void aFailOpenGrantIsServedButNeverMemoised(ListCall listCall) {
		properties.setFailOpen(true);
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		Object flaky = stored.getFirst();
		governedBy(flaky, FLAKY_UID);
		when(decisionCache.decide(eq(FLAKY_UID), any(), anyString(), anyString(), any(), any()))
				.thenReturn(Mono.just(AccessDecision.failure(FLAKY_UID, PDP_TIMEOUT, true)));
		stores(listCall, stored);

		assertEquals(permitted(stored).subList(OFFSET, SMALL_LIMIT),
				pageAs(MEMO_CONSUMER, listCall, OFFSET).items());
		assertTrue(memoEntries().isEmpty(), "A page resting on a fail-open grant must not be memoised.");

		// the recovered PDP denies what the outage granted
		decides(FLAKY_UID, false);
		List<Object> recovered = permitted(stored).stream().filter(entity -> entity != flaky).toList();
		assertEquals(recovered.subList(SMALL_LIMIT, 2 * SMALL_LIMIT),
				pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT).items());
	}

	private void auditsEveryDecision() {
		properties.getAudit().setEnabled(true);
		properties.getAudit().setListDetail(ListDetail.ALL);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listCalls")
	void aResumedPageAuditsOnlyWhatItDecidesAfterTheBoundary(ListCall listCall) {
		auditsEveryDecision();
		governsListedOfferings();
		List<Object> stored = offerings(STORED);
		stores(listCall, stored);
		pageAs(MEMO_CONSUMER, listCall, OFFSET);
		auditPublisher.records.clear();
		recordingView.rendered.clear();

		pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT);

		Object boundary = stored.get(FIRST_BOUNDARY_INDEX);
		List<Offering> afterBoundary = recordingView.rendered.stream().filter(entity -> entity != boundary).toList();
		assertEquals(afterBoundary.size() + 1, recordingView.rendered.size(), "The boundary is decided once.");
		long denied = afterBoundary.stream().filter(PolicyEnforcingEntityRepositoryTest::denied).count();
		AccessAuditRecord.ListSummary summary = singleSummary();
		assertEquals(afterBoundary.size(), summary.decided());
		assertEquals(afterBoundary.size() - denied, summary.permitted());
		assertEquals(denied, summary.denied());
		assertEquals(afterBoundary.size(), untimedDecisions().size());
		assertTrue(auditPublisher.records.stream().noneMatch(record -> record instanceof AccessAuditRecord.Decision
						decision && ((Offering) boundary).id().equals(decision.resourceId())),
				"The boundary was audited on the page that recorded the entry.");
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("staleResumes")
	void aStaleResumeAuditsLikeTheListWithoutTheMemo(ListCall listCall, StaleChange change) {
		auditsEveryDecision();
		governsListedOfferings();
		List<Object> stored = new ArrayList<>(offerings(STORED));
		stores(listCall, stored);
		pageAs(MEMO_CONSUMER, listCall, OFFSET);
		changes(change, stored);
		auditPublisher.records.clear();

		pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT);
		AccessAuditRecord.ListSummary memoised = untimed(singleSummary());
		Set<AccessAuditRecord.Decision> memoisedDecisions = untimedDecisions();
		int memoisedRecords = auditPublisher.records.size();
		properties.getCursorMemo().setEnabled(false);
		auditPublisher.records.clear();
		pageAs(MEMO_CONSUMER, listCall, SMALL_LIMIT);

		assertEquals(untimed(singleSummary()), memoised);
		assertEquals(untimedDecisions(), memoisedDecisions);
		assertEquals(auditPublisher.records.size(), memoisedRecords);
	}
}
