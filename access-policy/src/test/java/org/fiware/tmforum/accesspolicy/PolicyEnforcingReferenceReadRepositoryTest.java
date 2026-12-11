package org.fiware.tmforum.accesspolicy;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepositoryTest.Offering;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepositoryTest.OfferingView;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests that {@link PolicyEnforcingReferenceReadRepository} drops references the caller may not read, so they resolve
 * like unknown ids, and passes everything else through.
 */
class PolicyEnforcingReferenceReadRepositoryTest {

	private static final String GOVERNED_TYPE = "product-offering";
	/** A unit-test carrier's type, outside {@link GovernedEntityTypes#ALL}. */
	private static final String SYNTHETIC_TYPE = "synthetic-governed";
	/** In {@link GovernedEntityTypes#ALL}, but no carrier of it is registered here. */
	private static final String CARRIERLESS_TYPE = "service-specification";
	private static final String UNGOVERNED_TYPE = "individual";
	private static final String VERSION = "1.0";
	private static final String PERMITTED_UID = "urn:policy:permitted";
	private static final String DENIED_UID = "urn:policy:denied";
	private static final String SHARED_UID = "urn:policy:shared";
	private static final String PATH = "/productOrder";
	// below the three distinct ids the limit tests name, above the two of the duplicate case
	private static final int REFERENCE_LIMIT = 2;
	// unexpired at TestTokens.CLOCK, so a real DecisionCache keeps its verdicts
	private static final Subject CONSUMER = Subject.of("did:web:consumer", Map.of(), TestTokens.EXPIRY,
			TestTokens.UNVALIDATED_TOKEN);
	private static final JsonMapper JSON_MAPPER = JsonMapper.createDefault();

	private static final StoredReference PERMITTED = governed("permitted");
	private static final StoredReference DENIED = governed("denied");
	private static final StoredReference UNGOVERNED = new StoredReference("urn:ngsi-ld:individual:party", UNGOVERNED_TYPE,
			"");
	private static final String UNKNOWN_ID = "urn:ngsi-ld:product-offering:unknown";

	private ReferenceReadRepository delegate;
	private EntityRepository entityDelegate;
	private PolicyCarriers policyCarriers;
	private PolicyResolver policyResolver;
	private DecisionCache decisionCache;
	private AccessPolicyProperties properties;
	private RecordingAuditPublisher auditPublisher;
	private PolicyEnforcingEntityRepository entityDecorator;
	private PolicyEnforcingReferenceReadRepository repository;

	/** The three port methods, each asked for one reference's id. */
	enum Method {
		REFERENCE_EXISTS, FIND_REFERENCE, FIND_REFERENCES;

		Flux<StoredReference> call(ReferenceReadRepository repository, String id) {
			return switch (this) {
				case REFERENCE_EXISTS -> repository.referenceExists(id, List.of(GOVERNED_TYPE)).flux();
				case FIND_REFERENCE -> repository.findReference(id).flux();
				case FIND_REFERENCES -> repository.findReferences(List.of(id));
			};
		}
	}

	private static StoredReference governed(String name) {
		return new StoredReference("urn:ngsi-ld:" + GOVERNED_TYPE + ":" + name, GOVERNED_TYPE, VERSION);
	}

	@BeforeEach
	void setUp() {
		delegate = mock(ReferenceReadRepository.class);
		entityDelegate = mock(EntityRepository.class);
		policyCarriers = mock(PolicyCarriers.class);
		policyResolver = mock(PolicyResolver.class);
		decisionCache = mock(DecisionCache.class);
		properties = new AccessPolicyProperties();
		auditPublisher = new RecordingAuditPublisher(properties);
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(true);
		when(policyCarriers.governedTypeOf(anyString())).thenReturn(Optional.empty());
		when(policyCarriers.governedTypeOf(GOVERNED_TYPE)).thenReturn(Optional.of(Offering.class));
		when(policyCarriers.governedTypeOf(SYNTHETIC_TYPE)).thenReturn(Optional.of(Offering.class));
		when(entityDelegate.get(any(), eq(Offering.class)))
				.thenAnswer(call -> Mono.just(new Offering(call.getArgument(0).toString())));
		carries(PERMITTED.id(), PERMITTED_UID);
		carries(DENIED.id(), DENIED_UID);
		decides(PERMITTED_UID, AccessDecision.policy(true, "verdict", PERMITTED_UID));
		decides(DENIED_UID, AccessDecision.policy(false, "verdict", DENIED_UID));
		build(decisionCache);
	}

	private void build(DecisionCache cache) {
		PolicyResourceViews views = mock(PolicyResourceViews.class);
		when(views.find(Offering.class)).thenReturn(Optional.of(new OfferingView()));
		entityDecorator = spy(new PolicyEnforcingEntityRepository(entityDelegate, policyCarriers, policyResolver,
				new PolicyDecider(cache, properties), TestCaches.compositionCache(new HashMap<>()), properties,
				new PolicyResourceRenderer(JSON_MAPPER, views), request -> null, auditPublisher,
				TestCaches.cursorMemo(properties)));
		repository = new PolicyEnforcingReferenceReadRepository(delegate, entityDecorator, policyCarriers,
				properties);
	}

	private void carries(String id, String uid) {
		when(policyResolver.resolve(new Offering(id), URI.create(id), PolicyAction.READ)).thenReturn(Mono.just(
				new ResolvedPolicies(ResolvedPolicyFixtures.one(uid, Map.of("uid", uid)), List.of())));
	}

	private void decides(String uid, AccessDecision decision) {
		when(decisionCache.decide(eq(uid), any(), any(), any(), any()))
				.thenReturn(Mono.just(decision));
	}

	/** Lets the delegate find exactly {@code stored}, whichever method is asked. */
	private void stores(StoredReference... stored) {
		Map<String, StoredReference> byId = new HashMap<>();
		Arrays.stream(stored).forEach(ref -> byId.put(ref.id(), ref));
		when(delegate.referenceExists(anyString(), anyList()))
				.thenAnswer(call -> Mono.justOrEmpty(byId.get(call.<String>getArgument(0))));
		when(delegate.findReference(anyString()))
				.thenAnswer(call -> Mono.justOrEmpty(byId.get(call.<String>getArgument(0))));
		when(delegate.findReferences(anyCollection())).thenAnswer(call -> Flux.fromIterable(
				call.<Collection<String>>getArgument(0)).mapNotNull(byId::get));
	}

	private static <T> T asConsumer(Supplier<T> call) {
		return ServerRequestContext.with(HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR,
				CONSUMER), call);
	}

	private Flux<StoredReference> callAsConsumer(Method method, String id) {
		return asConsumer(() -> method.call(repository, id));
	}

	static Stream<Arguments> methodsAndGovernedTypes() {
		return Arrays.stream(Method.values()).flatMap(method -> Stream.of(GOVERNED_TYPE, SYNTHETIC_TYPE)
				.map(type -> Arguments.of(method, type)));
	}

	@ParameterizedTest(name = "{0} on {1}")
	@MethodSource("methodsAndGovernedTypes")
	void aPermittedReferenceIsEmittedUnchanged(Method method, String type) {
		StoredReference permitted = new StoredReference(PERMITTED.id(), type, VERSION);
		stores(permitted);

		StepVerifier.create(callAsConsumer(method, permitted.id())).expectNext(permitted).verifyComplete();
		verify(entityDecorator).gated(any(), eq(URI.create(permitted.id())), eq(Offering.class));
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void aDeniedReferenceResolvesLikeAnUnknownId(Method method) {
		stores(DENIED);

		StepVerifier.create(callAsConsumer(method, DENIED.id())).verifyComplete();
		StepVerifier.create(callAsConsumer(method, UNKNOWN_ID)).verifyComplete();
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void anUngovernedReferencePassesWithoutAGate(Method method) {
		stores(UNGOVERNED);

		StepVerifier.create(callAsConsumer(method, UNGOVERNED.id())).expectNext(UNGOVERNED).verifyComplete();
		verify(entityDecorator, never()).gated(any(), any(), any());
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void withoutARequestEveryReferencePassesUnchecked(Method method) {
		stores(DENIED);

		StepVerifier.create(method.call(repository, DENIED.id())).expectNext(DENIED).verifyComplete();
		verify(entityDecorator, never()).gated(any(), any(), any());
		verifyNoInteractions(policyCarriers, policyResolver, decisionCache);
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void observeEmitsADeniedReference(Method method) {
		properties.setMode(Mode.OBSERVE);
		stores(DENIED);

		StepVerifier.create(callAsConsumer(method, DENIED.id())).expectNext(DENIED).verifyComplete();
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void aPdpFailureDropsTheReferenceWithoutAnError(Method method) {
		decides(DENIED_UID, AccessDecision.failure(DENIED_UID, "pdp down", false));
		stores(DENIED);

		// a 503 here would tell an existing governed id from an unknown one, which answers 400
		StepVerifier.create(callAsConsumer(method, DENIED.id())).verifyComplete();
	}

	static Stream<Arguments> methodsAndModes() {
		return Arrays.stream(Method.values()).flatMap(method -> Arrays.stream(Mode.values())
				.map(mode -> Arguments.of(method, mode)));
	}

	@ParameterizedTest(name = "{0} in {1}")
	@MethodSource("methodsAndModes")
	void aGovernedTypeWithoutCarrierFailsClosed(Method method, Mode mode) {
		properties.setMode(mode);
		StoredReference carrierless = new StoredReference("urn:ngsi-ld:" + CARRIERLESS_TYPE + ":spec",
				CARRIERLESS_TYPE, VERSION);
		stores(carrierless);

		StepVerifier.FirstStep<StoredReference> verifier = StepVerifier.create(callAsConsumer(method, carrierless.id()));
		(mode == Mode.OBSERVE ? verifier.expectNext(carrierless) : verifier).verifyComplete();
		verify(entityDecorator, never()).gated(any(), any(), any());
		// the observe log names the reference, so an operator can tell which one enforce would drop
		verify(entityDecorator).admits(any(), anyString(), eq(CARRIERLESS_TYPE), eq(URI.create(carrierless.id())),
				any(), eq(false));
	}

	@ParameterizedTest(name = "{0} in {1}")
	@MethodSource("methodsAndModes")
	void anUndecidableReferenceIsAuditedInsteadOfLogged(Method method, Mode mode) {
		properties.setMode(mode);
		properties.getAudit().setEnabled(true);
		StoredReference carrierless = new StoredReference("urn:ngsi-ld:" + CARRIERLESS_TYPE + ":spec",
				CARRIERLESS_TYPE, VERSION);
		stores(carrierless);

		StepVerifier.create(callAsConsumer(method, carrierless.id())).expectNextCount(mode == Mode.OBSERVE ? 1 : 0)
				.verifyComplete();

		AccessAuditRecord.Decision record = auditPublisher.single();
		assertFalse(record.permitted());
		assertEquals(AccessAuditReason.ENTITY_UNRENDERABLE, record.reason());
		assertEquals(PolicyEnforcingReferenceReadRepository.NO_CARRIER_REASON, record.detail());
		assertEquals(CARRIERLESS_TYPE, record.resourceType());
		assertEquals(carrierless.id(), record.resourceId());
		assertEquals(PolicyAction.READ.value(), record.action());
		verify(entityDecorator).admits(any(), anyString(), eq(CARRIERLESS_TYPE), eq(URI.create(carrierless.id())),
				any(), eq(true));
	}

	static Stream<Arguments> methodsAndReferences() {
		return Arrays.stream(Method.values()).flatMap(method -> Stream.of(
				Arguments.of(method, PERMITTED, PERMITTED_UID, true),
				Arguments.of(method, DENIED, DENIED_UID, false)));
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("methodsAndReferences")
	void aDecidedReferenceIsAuditedByTheGetGate(Method method, StoredReference reference, String uid,
			boolean permitted) {
		properties.getAudit().setEnabled(true);
		stores(reference, UNGOVERNED);

		StepVerifier.create(callAsConsumer(method, reference.id())).expectNextCount(permitted ? 1 : 0)
				.verifyComplete();
		StepVerifier.create(callAsConsumer(method, UNGOVERNED.id())).expectNext(UNGOVERNED).verifyComplete();

		AccessAuditRecord.Decision record = auditPublisher.single();
		assertEquals(permitted, record.permitted());
		assertEquals(AccessAuditReason.POLICY, record.reason());
		assertEquals(uid, record.policyUid());
		assertEquals(reference.id(), record.resourceId());
		assertEquals(CONSUMER.identity(), record.subject());
		assertEquals(PATH, record.path());
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void aGovernedReferenceWithoutAUriIdIsDropped(Method method) {
		StoredReference unusable = new StoredReference("not a uri", GOVERNED_TYPE, VERSION);
		stores(unusable);

		StepVerifier.create(callAsConsumer(method, unusable.id())).verifyComplete();
		verify(entityDecorator, never()).gated(any(), any(), any());
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void theStoredTypeDecidesNotTheIdSegment(Method method) {
		StoredReference disguised = new StoredReference("urn:ngsi-ld:individual:disguised", GOVERNED_TYPE, VERSION);
		carries(disguised.id(), DENIED_UID);
		stores(disguised);

		StepVerifier.create(callAsConsumer(method, disguised.id())).verifyComplete();
		verify(entityDecorator).gated(any(), eq(URI.create(disguised.id())), eq(Offering.class));
	}

	@Test
	void aBulkLookupQueriesOnceAndGatesEachGovernedReference() {
		stores(PERMITTED, DENIED, UNGOVERNED);

		List<StoredReference> found = asConsumer(() -> repository.findReferences(
				List.of(PERMITTED.id(), DENIED.id(), UNGOVERNED.id(), UNKNOWN_ID))).collectList().block();

		assertEquals(Set.of(PERMITTED, UNGOVERNED), Set.copyOf(found));
		verify(delegate, times(1)).findReferences(anyCollection());
		verify(delegate, never()).findReference(anyString());
		verify(entityDecorator, times(2)).gated(any(), any(), any());
	}

	@ParameterizedTest
	@EnumSource(Mode.class)
	void aListBeyondTheLimitIsRefusedBeforeAnyLookup(Mode mode) {
		properties.setMode(mode);
		properties.setMaxReferences(REFERENCE_LIMIT);
		List<String> ids = List.of(PERMITTED.id(), DENIED.id(), UNKNOWN_ID);

		StepVerifier.create(asConsumer(() -> repository.findReferences(ids)))
				.expectError(ReferenceLimitExceededException.class).verify();
		verifyNoInteractions(delegate);
	}

	@Test
	void duplicatesCountOnceTowardsTheLimit() {
		properties.setMaxReferences(REFERENCE_LIMIT);
		stores(PERMITTED);

		StepVerifier.create(asConsumer(() -> repository.findReferences(List.of(PERMITTED.id(), PERMITTED.id(),
				UNKNOWN_ID)))).thenConsumeWhile(PERMITTED::equals).verifyComplete();
	}

	@Test
	void theLimitCountsEveryLookupOfOneRequest() {
		properties.setMaxReferences(REFERENCE_LIMIT);
		stores(PERMITTED);
		HttpRequest<Object> request = HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR,
				CONSUMER);

		for (Method method : List.of(Method.FIND_REFERENCES, Method.REFERENCE_EXISTS)) {
			StepVerifier.create(ServerRequestContext.with(request, (Supplier<Flux<StoredReference>>) () -> method.call(repository,
					PERMITTED.id())))
					.expectNext(PERMITTED).verifyComplete();
		}
		StepVerifier.create(ServerRequestContext.with(request,
				(Supplier<Mono<StoredReference>>) () -> repository.findReference(PERMITTED.id())))
				.expectError(ReferenceLimitExceededException.class).verify();
		verify(delegate, never()).findReference(anyString());
	}

	@Test
	void withoutARequestTheLimitDoesNotApply() {
		properties.setMaxReferences(REFERENCE_LIMIT);
		stores(PERMITTED, DENIED);

		StepVerifier.create(repository.findReferences(List.of(PERMITTED.id(), DENIED.id(), UNKNOWN_ID)))
				.expectNextCount(2).verifyComplete();
	}

	@Test
	void referencesSharingAPolicyCostOnePdpCall() {
		PolicyDecisionPoint pdp = mock(PolicyDecisionPoint.class);
		when(pdp.decide(eq(SHARED_UID), any())).thenReturn(Mono.just(AccessDecision.policy(true, "verdict",
				SHARED_UID)));
		build(new DecisionCache(properties, pdp, TestCaches.mapBacked(DecisionCache.CACHE_NAME, new ConcurrentHashMap<>()),
				new ResourceConstraintDetector(ResourceConstraintDetector.Vocabulary.DEFAULTS), TestTokens.CLOCK));
		List<StoredReference> shared = Stream.of("first", "second", "third")
				.map(PolicyEnforcingReferenceReadRepositoryTest::governed).toList();
		shared.forEach(ref -> carries(ref.id(), SHARED_UID));
		stores(shared.toArray(StoredReference[]::new));

		List<StoredReference> found = asConsumer(() -> repository.findReferences(
				shared.stream().map(StoredReference::id).toList())).collectList().block();

		assertEquals(Set.copyOf(shared), Set.copyOf(found));
		verify(pdp, times(1)).decide(eq(SHARED_UID), any());
	}

	@ParameterizedTest
	@EnumSource(Method.class)
	void theRequestIsCapturedWhenTheMethodIsEntered(Method method) {
		stores(DENIED);
		// the delegate emits on another thread, which carries no request
		when(delegate.findReferences(anyCollection())).thenAnswer(call -> Flux.just(DENIED)
				.publishOn(Schedulers.boundedElastic()));
		when(delegate.findReference(anyString())).thenAnswer(call -> Mono.just(DENIED)
				.publishOn(Schedulers.boundedElastic()));
		when(delegate.referenceExists(anyString(), anyList())).thenAnswer(call -> Mono.just(DENIED)
				.publishOn(Schedulers.boundedElastic()));

		Flux<StoredReference> found = callAsConsumer(method, DENIED.id()).subscribeOn(Schedulers.boundedElastic());

		StepVerifier.create(found).verifyComplete();
		verify(entityDecorator).gated(any(), eq(URI.create(DENIED.id())), eq(Offering.class));
	}
}
