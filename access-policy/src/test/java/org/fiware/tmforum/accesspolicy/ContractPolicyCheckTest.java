package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessDecision.Source;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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
 * Tests {@link ContractPolicyCheck}: the outcome per decision source and mode, that the PDP sees the offering rather
 * than the order, that each offering is rendered at most once, and that it reads offerings past the catalog gate.
 */
class ContractPolicyCheckTest {

	private static final ResourceConstraintDetector DETECTOR =
			new ResourceConstraintDetector(ResourceConstraintDetector.Vocabulary.DEFAULTS);

	private static final URI OFFERING_ID = URI.create("urn:ngsi-ld:product-offering:offering-1");
	private static final URI OTHER_OFFERING_ID = URI.create("urn:ngsi-ld:product-offering:offering-2");
	private static final URI ORDER_ID = URI.create("urn:ngsi-ld:product-order:order-1");
	private static final URI OTHER_ORDER_ID = URI.create("urn:ngsi-ld:product-order:order-2");
	private static final String ORDER_TYPE = "product-order";
	private static final String OFFERING_TYPE = "product-offering";
	private static final String REQUEST_ID = "request-1";
	private static final String CONTRACT_UID = "urn:policy:contract";
	private static final String OTHER_CONTRACT_UID = "urn:policy:other-contract";
	private static final String CATALOG_UID = "urn:policy:catalog";
	private static final Map<String, Object> CONTRACT_POLICY = Map.of("odrl:uid", CONTRACT_UID);
	private static final Map<String, Object> OTHER_CONTRACT_POLICY = Map.of("odrl:uid", OTHER_CONTRACT_UID);
	private static final Map<String, Object> CATALOG_POLICY = Map.of("odrl:uid", CATALOG_UID);
	private static final String CLAIM_UID = "urn:policy:claim";
	private static final String PDP_DENIAL_MESSAGE = "does not grant use";
	private static final String IDENTITY = "did:web:consumer";
	private static final Subject CONSUMER = Subject.of(IDENTITY, Map.of(), TestTokens.EXPIRY,
			TestTokens.UNVALIDATED_TOKEN);
	private static final String PATH = "/productOrder";
	private static final String ORDER_MARKER = "order-only-note";
	private static final Map<String, Object> ORDER = order(ORDER_ID);
	private static final Offering OFFERING = new Offering(OFFERING_ID.toString());
	private static final Offering OTHER_OFFERING = new Offering(OTHER_OFFERING_ID.toString());
	private static final JsonMapper JSON_MAPPER = JsonMapper.createDefault();
	private static final String PDP_REASON = "verdict";
	private static final String OFFERING_ID_PREFIX = "urn:ngsi-ld:product-offering:";
	private static final int OFFERING_LIMIT = 2;

	record Offering(String id) {
	}

	private static final PolicyResourceView<Offering> OFFERING_VIEW = new PolicyResourceView<>() {
		@Override
		public Class<Offering> viewedType() {
			return Offering.class;
		}

		@Override
		public Object view(Offering entity) {
			return Map.of("id", entity.id());
		}
	};

	/** What a call ends in. */
	enum Outcome {
		PERMIT,
		DENIED,
		UNAVAILABLE
	}

	/** How the offering's contract policies resolve and decide. */
	enum Scenario {
		POLICY_PERMIT,
		POLICY_DENY,
		PDP_FAILURE,
		UNREADABLE,
		UNREADABLE_FAIL_CLOSED,
		DEFAULT_DENY,
		UNRENDERABLE
	}

	private EntityRepository delegate;
	private PolicyEnforcingEntityRepository entityDecorator;
	private PolicyCarriers policyCarriers;
	private PolicyResolver policyResolver;
	private DecisionCache decisionCache;
	private AccessPolicyProperties properties;
	private RecordingAuditPublisher auditPublisher;
	private PolicyResourceViews views;
	private PolicyResourceRenderer renderer;
	private ContractPolicyCheck check;

	@BeforeEach
	void setUp() {
		delegate = mock(EntityRepository.class);
		policyCarriers = mock(PolicyCarriers.class);
		policyResolver = mock(PolicyResolver.class);
		decisionCache = mock(DecisionCache.class);
		properties = new AccessPolicyProperties();
		auditPublisher = new RecordingAuditPublisher(properties);
		views = mock(PolicyResourceViews.class);
		when(views.find(Offering.class)).thenReturn(Optional.of(OFFERING_VIEW));
		renderer = spy(new PolicyResourceRenderer(JSON_MAPPER, views));
		// admits every offering at catalog; the gate's own decisions are covered by realCatalogGate
		entityDecorator = mock(PolicyEnforcingEntityRepository.class);
		when(entityDecorator.gatedOrUnavailable(any(), any(), any())).thenAnswer(call -> delegate.get(call.getArgument(1),
				call.getArgument(2)));
		check = newCheck(decisionCache);
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(true);
		when(policyCarriers.isIdOf(eq(Offering.class), anyString()))
				.thenAnswer(call -> call.<String>getArgument(1).startsWith(OFFERING_ID_PREFIX));
		when(delegate.get(OFFERING_ID, Offering.class)).thenReturn(Mono.just(OFFERING));
		when(delegate.get(OTHER_OFFERING_ID, Offering.class)).thenReturn(Mono.just(OTHER_OFFERING));
	}

	private ContractPolicyCheck newCheck(DecisionCache cache) {
		return new ContractPolicyCheck(delegate, entityDecorator, policyCarriers, policyResolver,
				new PolicyDecider(cache, properties), renderer, properties, auditPublisher);
	}

	private static Map<String, Object> order(URI id) {
		return Map.of("id", id.toString(), "note", ORDER_MARKER,
				"productOrderItem", List.of(Map.of("productOffering", Map.of("id", OFFERING_ID.toString()))));
	}

	private static <T> T asConsumer(Supplier<T> call) {
		return ServerRequestContext.with(HttpRequest.POST(PATH, ORDER)
				.header(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER), call);
	}

	private Mono<Void> checkAsConsumer(List<URI> ids, URI orderId) {
		return asConsumer(() -> check.contractCheckFor(Offering.class, ORDER_TYPE, orderId)).apply(ids);
	}

	private Mono<Void> checkAsConsumer(List<URI> ids) {
		return checkAsConsumer(ids, ORDER_ID);
	}

	private void resolves(Offering offering, URI id, ResolvedPolicies policies) {
		when(policyResolver.resolve(offering, id, PolicyAction.USE)).thenReturn(Mono.just(policies));
	}

	private void carries(Offering offering, URI id, String uid, Map<String, Object> policy) {
		resolves(offering, id, new ResolvedPolicies(ResolvedPolicyFixtures.one(uid, policy), List.of()));
	}

	private void decides(String uid, AccessDecision decision) {
		when(decisionCache.decide(eq(uid), any(), any(), any(), any()))
				.thenReturn(Mono.just(decision));
	}

	private void arrange(Scenario scenario, boolean failOpen) {
		switch (scenario) {
			case POLICY_PERMIT, POLICY_DENY, UNRENDERABLE -> {
				carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
				decides(CONTRACT_UID, AccessDecision.policy(scenario == Scenario.POLICY_PERMIT, PDP_REASON,
						CONTRACT_UID));
			}
			case PDP_FAILURE -> {
				carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
				decides(CONTRACT_UID, AccessDecision.failure(CONTRACT_UID, PDP_REASON, failOpen));
			}
			case UNREADABLE, UNREADABLE_FAIL_CLOSED -> resolves(OFFERING, OFFERING_ID, new ResolvedPolicies(Map.of(),
					List.of(new UnreadablePolicy("productOfferingTerm[0].contractPolicy", CONTRACT_UID, "not an object",
							scenario == Scenario.UNREADABLE_FAIL_CLOSED))));
			case DEFAULT_DENY -> {
				properties.setDefaultDecision(Decision.DENY);
				resolves(OFFERING, OFFERING_ID, ResolvedPolicies.NONE);
			}
		}
		if (scenario == Scenario.UNRENDERABLE) {
			when(views.find(Offering.class)).thenReturn(Optional.empty());
		}
	}

	private static Arguments outcome(Scenario scenario, Mode mode, boolean failOpen, Outcome outcome, Source source,
			String policyUid) {
		return Arguments.of(scenario, mode, failOpen, outcome, source, policyUid);
	}

	static Stream<Arguments> outcomes() {
		Stream<Arguments> enforced = Stream.of(
				outcome(Scenario.POLICY_PERMIT, Mode.ENFORCE, false, Outcome.PERMIT, null, null),
				outcome(Scenario.POLICY_PERMIT, Mode.ENFORCE, true, Outcome.PERMIT, null, null),
				outcome(Scenario.POLICY_DENY, Mode.ENFORCE, false, Outcome.DENIED, Source.POLICY, CONTRACT_UID),
				outcome(Scenario.POLICY_DENY, Mode.ENFORCE, true, Outcome.DENIED, Source.POLICY, CONTRACT_UID),
				outcome(Scenario.PDP_FAILURE, Mode.ENFORCE, false, Outcome.UNAVAILABLE, null, null),
				outcome(Scenario.PDP_FAILURE, Mode.ENFORCE, true, Outcome.PERMIT, null, null),
				outcome(Scenario.UNREADABLE, Mode.ENFORCE, false, Outcome.DENIED, Source.UNREADABLE_POLICY,
						CONTRACT_UID),
				outcome(Scenario.UNREADABLE, Mode.ENFORCE, true, Outcome.PERMIT, null, null),
				outcome(Scenario.UNREADABLE_FAIL_CLOSED, Mode.ENFORCE, false, Outcome.DENIED, Source.UNREADABLE_POLICY,
						CONTRACT_UID),
				outcome(Scenario.UNREADABLE_FAIL_CLOSED, Mode.ENFORCE, true, Outcome.DENIED, Source.UNREADABLE_POLICY,
						CONTRACT_UID),
				outcome(Scenario.DEFAULT_DENY, Mode.ENFORCE, false, Outcome.DENIED, Source.DEFAULT, null),
				outcome(Scenario.DEFAULT_DENY, Mode.ENFORCE, true, Outcome.DENIED, Source.DEFAULT, null),
				outcome(Scenario.UNRENDERABLE, Mode.ENFORCE, false, Outcome.DENIED, Source.ENTITY_UNRENDERABLE, null),
				outcome(Scenario.UNRENDERABLE, Mode.ENFORCE, true, Outcome.DENIED, Source.ENTITY_UNRENDERABLE, null));
		// observe only logs, whatever the verdict
		Stream<Arguments> observed = Arrays.stream(Scenario.values()).flatMap(scenario -> Stream.of(false, true)
				.map(failOpen -> outcome(scenario, Mode.OBSERVE, failOpen, Outcome.PERMIT, null, null)));
		return Stream.concat(enforced, observed);
	}

	@ParameterizedTest(name = "{0} in {1}, fail-open {2} -> {3}")
	@MethodSource("outcomes")
	void answersPerSourceAndMode(Scenario scenario, Mode mode, boolean failOpen, Outcome outcome, Source source,
			String policyUid) {
		properties.setMode(mode);
		properties.setFailOpen(failOpen);
		arrange(scenario, failOpen);

		StepVerifier.FirstStep<Void> verifier = StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID)));
		switch (outcome) {
			case PERMIT -> verifier.verifyComplete();
			case UNAVAILABLE -> verifier.verifyError(PolicyDecisionPointUnavailableException.class);
			case DENIED -> verifier.verifyErrorSatisfies(error -> {
				ContractPolicyDeniedException denied = assertInstanceOf(ContractPolicyDeniedException.class, error);
				assertEquals(OFFERING_ID, denied.entityId());
				assertEquals(policyUid, denied.policyUid());
				assertEquals(source, denied.source());
			});
		}
	}

	@Test
	void observeLogsTheWouldBeDenialWithoutTokenOrOrder() {
		properties.setMode(Mode.OBSERVE);
		arrange(Scenario.POLICY_DENY, false);

		List<ILoggingEvent> logged = infoLogged(() -> StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID)))
				.verifyComplete());

		assertEquals(1, logged.size(), "One INFO line per would-be denial.");
		String message = logged.getFirst().getFormattedMessage();
		assertTrue(message.contains(CONTRACT_UID) && message.contains(OFFERING_ID.toString())
				&& message.contains(ORDER_ID.toString()) && message.contains(IDENTITY), message);
		assertFalse(message.contains(TestTokens.UNVALIDATED_TOKEN) || message.contains(ORDER_MARKER), message);
	}

	/** The source each scenario decides with, fail-closed. */
	private static Source sourceOf(Scenario scenario) {
		return switch (scenario) {
			case POLICY_PERMIT, POLICY_DENY -> Source.POLICY;
			case PDP_FAILURE -> Source.PDP_FAILURE;
			case UNREADABLE, UNREADABLE_FAIL_CLOSED -> Source.UNREADABLE_POLICY;
			case DEFAULT_DENY -> Source.DEFAULT;
			case UNRENDERABLE -> Source.ENTITY_UNRENDERABLE;
		};
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Scenario.class)
	void auditsEveryContractDecisionTheSameInEitherModeBeforeEnforcingIt(Scenario scenario) {
		properties.getAudit().setEnabled(true);
		arrange(scenario, false);
		boolean permitted = scenario == Scenario.POLICY_PERMIT;
		Map<Mode, AccessAuditRecord.Decision> byMode = new HashMap<>();
		for (Mode mode : Mode.values()) {
			properties.setMode(mode);
			auditPublisher.records.clear();
			StepVerifier.FirstStep<Void> verifier = StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID)));

			List<ILoggingEvent> logged = infoLogged(() -> {
				if (permitted || mode == Mode.OBSERVE) {
					verifier.verifyComplete();
				} else {
					// the record is published before the write is refused
					verifier.verifyErrorSatisfies(error -> {
						Class<? extends RuntimeException> refusal = scenario == Scenario.PDP_FAILURE
								? PolicyDecisionPointUnavailableException.class
								: ContractPolicyDeniedException.class;
						assertInstanceOf(refusal, error);
						assertEquals(1, auditPublisher.records.size());
					});
				}
			});

			assertEquals(List.of(), logged, "The audit record replaces the observe line.");
			byMode.put(mode, RecordingAuditPublisher.untimed(auditPublisher.single()));
		}

		AccessAuditRecord.Decision record = byMode.get(Mode.ENFORCE);
		assertEquals(record, byMode.get(Mode.OBSERVE));
		assertEquals(permitted, record.permitted());
		assertEquals(AccessAuditReason.of(sourceOf(scenario)), record.reason());
		assertEquals(PolicyAction.USE.value(), record.action());
		assertEquals(OFFERING_TYPE, record.resourceType());
		assertEquals(OFFERING_ID.toString(), record.resourceId());
		assertEquals(ORDER_TYPE, record.writtenType());
		assertEquals(ORDER_ID.toString(), record.writtenId());
		assertEquals(IDENTITY, record.subject());
		assertEquals(PATH, record.path());
		assertEquals(REQUEST_ID, record.requestId());
		if (scenario == Scenario.UNRENDERABLE) {
			assertTrue(record.detail().contains(Offering.class.getName()), record.detail());
		}
		if (sourceOf(scenario) == Source.POLICY) {
			assertNull(record.detail(), "A PDP's reason may echo presented claims.");
		}
	}

	@ParameterizedTest(name = "audit enabled {0}")
	@ValueSource(booleans = {true, false})
	void observeLogsAWouldBeContractDenialOnlyWhileTheAuditIsOff(boolean auditEnabled) {
		properties.setMode(Mode.OBSERVE);
		properties.getAudit().setEnabled(auditEnabled);
		arrange(Scenario.POLICY_DENY, false);

		List<ILoggingEvent> logged = infoLogged(() -> StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID)))
				.verifyComplete());

		assertEquals(auditEnabled ? 0 : 1, logged.size());
		assertEquals(auditEnabled ? 1 : 0, auditPublisher.records.size());
	}

	@Test
	void aCheckOutsideARequestIsAuditedWithoutRequestFields() {
		properties.getAudit().setEnabled(true);
		arrange(Scenario.POLICY_PERMIT, false);

		StepVerifier.create(check.contractCheckFor(Offering.class, ORDER_TYPE, ORDER_ID)
				.apply(List.of(OFFERING_ID))).verifyComplete();

		AccessAuditRecord.Decision record = auditPublisher.single();
		assertEquals(AccessAuditRecord.ANONYMOUS_SUBJECT, record.subject());
		assertNull(record.method());
		assertNull(record.path());
		assertNull(record.requestId());
	}

	@Test
	void thePdpSeesTheOfferingAtContractNegotiationNeverTheOrder() {
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
		decides(CONTRACT_UID, AccessDecision.policy(true, PDP_REASON, CONTRACT_UID));

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID))).verifyComplete();

		ArgumentCaptor<ValidationRequest.Resource> resource = ArgumentCaptor.forClass(ValidationRequest.Resource.class);
		verify(decisionCache).decide(eq(CONTRACT_UID), eq(CONTRACT_POLICY),
				eq(PolicyAction.USE), resource.capture(),
				eq(CONSUMER));
		assertEquals(new ValidationRequest.Resource(OFFERING_TYPE, OFFERING_ID.toString(),
				Map.of("id", OFFERING_ID.toString())), resource.getValue());
		assertFalse(resource.getValue().toString().contains(ORDER_MARKER),
				"The caller-written order never reaches the PDP.");
	}

	/** How the catalog gate answers for the offering, and whether the check runs inside a request. */
	enum CatalogCase {
		HIDDEN,
		READABLE,
		HIDDEN_WITHOUT_REQUEST,
		// answers 503 rather than skipping, so no offering goes unchecked during an outage (AP-9)
		CATALOG_PDP_FAILURE
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(CatalogCase.class)
	void readsTheOfferingThroughTheCatalogGate(CatalogCase catalogCase) {
		realCatalogGate(switch (catalogCase) {
			case READABLE -> AccessDecision.policy(true, PDP_REASON, CATALOG_UID);
			case HIDDEN, HIDDEN_WITHOUT_REQUEST -> AccessDecision.policy(false, PDP_REASON, CATALOG_UID);
			case CATALOG_PDP_FAILURE -> AccessDecision.failure(CATALOG_UID, PDP_REASON, false);
		});
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
		decides(CONTRACT_UID, AccessDecision.policy(false, PDP_REASON, CONTRACT_UID));

		Mono<Void> checked = catalogCase == CatalogCase.HIDDEN_WITHOUT_REQUEST
				? check.contractCheckFor(Offering.class, ORDER_TYPE, ORDER_ID).apply(List.of(OFFERING_ID))
				: checkAsConsumer(List.of(OFFERING_ID));

		if (catalogCase == CatalogCase.HIDDEN) {
			// skipped like an unknown id: a 403 would confirm that it exists
			StepVerifier.create(checked).verifyComplete();
			verify(decisionCache, never()).decide(eq(CONTRACT_UID), any(), any(), any(), any());
		} else if (catalogCase == CatalogCase.CATALOG_PDP_FAILURE) {
			StepVerifier.create(checked).verifyError(PolicyDecisionPointUnavailableException.class);
			verify(decisionCache, never()).decide(eq(CONTRACT_UID), any(), any(), any(), any());
		} else {
			StepVerifier.create(checked).verifyErrorSatisfies(error -> assertEquals(CONTRACT_UID,
					assertInstanceOf(ContractPolicyDeniedException.class, error).policyUid()));
		}
	}

	/** Builds the check on a real catalog gate over the same mocks, which decides the offering as {@code catalog}. */
	private void realCatalogGate(AccessDecision catalog) {
		when(policyResolver.resolve(OFFERING, OFFERING_ID, PolicyAction.READ)).thenReturn(Mono.just(
				new ResolvedPolicies(ResolvedPolicyFixtures.one(CATALOG_UID, CATALOG_POLICY), List.of())));
		decides(CATALOG_UID, catalog);
		entityDecorator = new PolicyEnforcingEntityRepository(delegate, policyCarriers, policyResolver,
				new PolicyDecider(decisionCache, properties), TestCaches.compositionCache(new HashMap<>()), properties,
				renderer, request -> null, auditPublisher, TestCaches.cursorMemo(properties));
		check = newCheck(decisionCache);
	}

	@Test
	void rendersEachOfferingOnce() {
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
		carries(OTHER_OFFERING, OTHER_OFFERING_ID, OTHER_CONTRACT_UID, OTHER_CONTRACT_POLICY);
		decides(CONTRACT_UID, AccessDecision.policy(true, PDP_REASON, CONTRACT_UID));
		decides(OTHER_CONTRACT_UID, AccessDecision.policy(true, PDP_REASON, OTHER_CONTRACT_UID));

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID, OTHER_OFFERING_ID, OFFERING_ID))).verifyComplete();

		verify(renderer, times(1)).render(OFFERING);
		verify(renderer, times(1)).render(OTHER_OFFERING);
		verify(delegate, times(1)).get(OFFERING_ID, Offering.class);
		verify(decisionCache, times(2)).decide(anyString(), any(), any(), any(), any());
	}

	@Test
	void rendersNothingWhenNoOfferingCarriesAContractPolicy() {
		resolves(OFFERING, OFFERING_ID, ResolvedPolicies.NONE);
		resolves(OTHER_OFFERING, OTHER_OFFERING_ID, ResolvedPolicies.NONE);

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID, OTHER_OFFERING_ID))).verifyComplete();

		verify(renderer, never()).render(any());
		verifyNoInteractions(decisionCache);
	}

	@Test
	void theFirstDenialStopsTheCheck() {
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
		carries(OTHER_OFFERING, OTHER_OFFERING_ID, OTHER_CONTRACT_UID, OTHER_CONTRACT_POLICY);
		decides(CONTRACT_UID, AccessDecision.policy(false, PDP_REASON, CONTRACT_UID));

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID, OTHER_OFFERING_ID)))
				.verifyError(ContractPolicyDeniedException.class);

		verify(delegate, never()).get(OTHER_OFFERING_ID, Offering.class);
		verify(decisionCache, never()).decide(eq(OTHER_CONTRACT_UID), any(), any(), any(), any());
	}

	@Test
	void decidesAsAnonymousWithoutARequest() {
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
		decides(CONTRACT_UID, AccessDecision.policy(false, PDP_REASON, CONTRACT_UID));

		StepVerifier.create(check.contractCheckFor(Offering.class, ORDER_TYPE, ORDER_ID)
				.apply(List.of(OFFERING_ID))).verifyError(ContractPolicyDeniedException.class);

		verify(decisionCache).decide(eq(CONTRACT_UID), any(), any(), any(),
				eq(Subject.ANONYMOUS));
	}

	@Test
	void passesThroughForAnUngovernedClass() {
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(false);

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID))).verifyComplete();

		verifyNoInteractions(delegate, policyResolver, decisionCache);
	}

	@Test
	void skipsAMissingOffering() {
		when(delegate.get(OFFERING_ID, Offering.class)).thenReturn(Mono.empty());

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID))).verifyComplete();

		verifyNoInteractions(policyResolver, decisionCache);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("foreignIds")
	void skipsAnIdNotStoredAsTheCheckedClass(URI foreignId) {
		StepVerifier.create(checkAsConsumer(List.of(foreignId))).verifyComplete();

		verifyNoInteractions(delegate, policyResolver, decisionCache);
	}

	private static Stream<Arguments> foreignIds() {
		return Stream.of(Arguments.of(URI.create("1234")),
				Arguments.of(URI.create("urn:ngsi-ld:product-specification:spec-1")));
	}

	@Test
	void refusesMoreDistinctOfferingsThanTheLimitBeforeAnyRead() {
		properties.setMaxContractOfferings(OFFERING_LIMIT);
		List<URI> ids = List.of(OFFERING_ID, OTHER_OFFERING_ID, URI.create(OFFERING_ID_PREFIX + "offering-3"));

		StepVerifier.create(checkAsConsumer(ids)).expectErrorSatisfies(error -> {
			ContractOfferingLimitExceededException exceeded = assertInstanceOf(
					ContractOfferingLimitExceededException.class, error);
			assertEquals(ids.size(), exceeded.referenced());
			assertEquals(OFFERING_LIMIT, exceeded.limit());
		}).verify();

		verifyNoInteractions(delegate, policyResolver, decisionCache);
	}

	@Test
	void refusesExcessOfferingsSynchronouslyOnTheBodyAlone() {
		properties.setMaxContractOfferings(OFFERING_LIMIT);
		List<URI> ids = List.of(OFFERING_ID, OTHER_OFFERING_ID, URI.create(OFFERING_ID_PREFIX + "offering-3"));

		assertThrows(ContractOfferingLimitExceededException.class,
				() -> check.refuseExcessOfferings(Offering.class, ids));
		assertDoesNotThrow(() -> check.refuseExcessOfferings(Offering.class, List.of(OFFERING_ID, OFFERING_ID,
				OTHER_OFFERING_ID)));
		verifyNoInteractions(delegate, policyResolver, decisionCache);
	}

	@Test
	void countsRepeatedOfferingsOnceAgainstTheLimit() {
		properties.setMaxContractOfferings(OFFERING_LIMIT);
		resolves(OFFERING, OFFERING_ID, new ResolvedPolicies(Map.of(), List.of()));
		resolves(OTHER_OFFERING, OTHER_OFFERING_ID, new ResolvedPolicies(Map.of(), List.of()));

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID, OTHER_OFFERING_ID, OFFERING_ID))).verifyComplete();
	}

	private static Map<String, Object> subjectOnlyPolicy() {
		return Map.of("uid", CONTRACT_UID, "permission", List.of(Map.of("action", PolicyAction.USE.value(),
				"constraint", Map.of("leftOperand", "vc:country", "operator", "eq", "rightOperand", "DE"))));
	}

	@Test
	void aSecondOrderReusesTheVerdictOfASubjectOnlyPolicy() {
		PolicyDecisionPoint pdp = mock(PolicyDecisionPoint.class);
		when(pdp.decide(eq(CONTRACT_UID), any())).thenReturn(Mono.just(AccessDecision.policy(true, PDP_REASON,
				CONTRACT_UID)));
		check = newCheck(new DecisionCache(properties, pdp,
				TestCaches.mapBacked(DecisionCache.CACHE_NAME, new HashMap<>()), DETECTOR, TestTokens.CLOCK));
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, subjectOnlyPolicy());

		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID), ORDER_ID)).verifyComplete();
		StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID), OTHER_ORDER_ID)).verifyComplete();

		verify(pdp, times(1)).decide(eq(CONTRACT_UID), any());
	}

	private static Map<String, Object> policyWith(Map<String, Object> permission) {
		return Map.of("uid", CONTRACT_UID, "permission", List.of(permission));
	}

	private static final Map<String, Object> CLAIM_CONSTRAINT = Map.of("ovc:leftOperand", "$.credentialSubject.country",
			"odrl:operator", "odrl:eq", "odrl:rightOperand", "DE");

	private static PolicyDecisionPoint pdpAnswering(Map<String, Boolean> permittedByUid) {
		PolicyDecisionPoint pdp = mock(PolicyDecisionPoint.class);
		permittedByUid.forEach((uid, permitted) -> when(pdp.decide(eq(uid), any()))
				.thenReturn(Mono.just(AccessDecision.policy(permitted, PDP_REASON, uid))));
		return pdp;
	}

	private ContractPolicyCheck checkOn(PolicyDecisionPoint pdp) {
		return newCheck(new DecisionCache(properties, pdp,
				TestCaches.mapBacked(DecisionCache.CACHE_NAME, new HashMap<>()), DETECTOR, TestTokens.CLOCK));
	}

	private static void assertPdpDenial(Throwable error, String uid) {
		ContractPolicyDeniedException denied = assertInstanceOf(ContractPolicyDeniedException.class, error);
		assertEquals(uid, denied.policyUid());
		assertEquals(Source.POLICY, denied.source());
		assertTrue(denied.getMessage().contains(PDP_DENIAL_MESSAGE), denied.getMessage());
	}

	static Stream<Arguments> resourceOrClaimPolicies() {
		return Stream.of(
				Arguments.of(Named.of("claim rule", policyWith(Map.of("action", PolicyAction.USE.value(),
						"constraint", CLAIM_CONSTRAINT)))),
				Arguments.of(Named.of("odrl:target", policyWith(Map.of("action", PolicyAction.USE.value(),
						"target", OFFERING_ID.toString())))),
				Arguments.of(Named.of("owner clause", policyWith(Map.of("action", PolicyAction.USE.value(),
						"constraint", Map.of("leftOperand", "tmf:relatedParty", "operator", "eq",
								"rightOperand", "provider"))))),
				Arguments.of(Named.of("policy-level target", Map.of("uid", CONTRACT_UID,
						"target", OFFERING_ID.toString(), "permission", List.of(Map.of(
								"action", PolicyAction.USE.value())))))
		).flatMap(policy -> Stream.of(true, false).map(permitted -> Arguments.of(policy.get()[0], permitted)));
	}

	/** No policy is refused before the PDP is asked, whatever its rules read. */
	@ParameterizedTest(name = "{0}, PDP permits {1}")
	@MethodSource("resourceOrClaimPolicies")
	void aPolicyIsDecidedByThePdpWhateverItsRulesRead(Map<String, Object> policy, boolean permitted) {
		PolicyDecisionPoint pdp = pdpAnswering(Map.of(CONTRACT_UID, permitted));
		check = checkOn(pdp);
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, policy);

		StepVerifier.FirstStep<Void> verifier = StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID)));
		if (permitted) {
			verifier.verifyComplete();
		} else {
			verifier.verifyErrorSatisfies(error -> assertPdpDenial(error, CONTRACT_UID));
		}
		verify(pdp, times(1)).decide(eq(CONTRACT_UID), any());
	}

	static Stream<Arguments> twoPolicies() {
		return Stream.of(
				Arguments.of(true, true, null, 2),
				Arguments.of(true, false, CLAIM_UID, 2),
				// deny-overrides: the first denial ends the check before the claim rule is asked
				Arguments.of(false, true, CONTRACT_UID, 1));
	}

	@ParameterizedTest(name = "first permits {0}, claim rule permits {1}")
	@MethodSource("twoPolicies")
	void aClaimRuleNextToAnotherPolicyIsDecidedByThePdp(boolean firstPermitted, boolean claimPermitted,
			String deniedBy, int pdpCalls) {
		PolicyDecisionPoint pdp = pdpAnswering(Map.of(CONTRACT_UID, firstPermitted, CLAIM_UID, claimPermitted));
		check = checkOn(pdp);
		Map<String, ResolvedPolicy> policies = new LinkedHashMap<>();
		policies.put(CONTRACT_UID, ResolvedPolicyFixtures.labelled(CONTRACT_UID, subjectOnlyPolicy()));
		policies.put(CLAIM_UID, ResolvedPolicyFixtures.labelled(CLAIM_UID, Map.of("uid", CLAIM_UID,
				"permission", List.of(Map.of("action", PolicyAction.USE.value(), "constraint", CLAIM_CONSTRAINT)))));
		resolves(OFFERING, OFFERING_ID, new ResolvedPolicies(policies, List.of()));

		StepVerifier.FirstStep<Void> verifier = StepVerifier.create(checkAsConsumer(List.of(OFFERING_ID)));
		if (deniedBy == null) {
			verifier.verifyComplete();
		} else {
			verifier.verifyErrorSatisfies(error -> assertPdpDenial(error, deniedBy));
		}
		verify(pdp, times(pdpCalls)).decide(anyString(), any());
	}

	@Test
	void aCheckBuiltOnTheRequestThreadDecidesIdsSuppliedOutsideIt() {
		carries(OFFERING, OFFERING_ID, CONTRACT_UID, CONTRACT_POLICY);
		decides(CONTRACT_UID, AccessDecision.policy(false, PDP_REASON, CONTRACT_UID));

		var contractCheck = asConsumer(() -> check.contractCheckFor(Offering.class, ORDER_TYPE, ORDER_ID));

		StepVerifier.create(contractCheck.apply(List.of(OFFERING_ID)))
				.verifyError(ContractPolicyDeniedException.class);
		verify(decisionCache).decide(eq(CONTRACT_UID), any(), any(), any(), eq(CONSUMER));
	}

	/** The INFO events the check logs while {@code call} runs. */
	private static List<ILoggingEvent> infoLogged(Runnable call) {
		Logger logger = (Logger) LoggerFactory.getLogger(ContractPolicyCheck.class);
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
}
