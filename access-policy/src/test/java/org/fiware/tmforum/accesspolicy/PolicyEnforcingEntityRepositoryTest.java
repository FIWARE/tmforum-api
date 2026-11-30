package org.fiware.tmforum.accesspolicy;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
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
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * Tests the read gate of {@link PolicyEnforcingEntityRepository}: when it checks, how it combines decisions, and
 * that everything but {@code get} passes through.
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

	record Offering(String id) {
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
	private DecisionCache decisionCache;
	private AccessPolicyProperties properties;
	private PolicyResourceViews views;
	private PolicyEnforcingEntityRepository repository;

	@BeforeEach
	void setUp() {
		delegate = mock(EntityRepository.class);
		policyCarriers = mock(PolicyCarriers.class);
		decisionCache = mock(DecisionCache.class);
		properties = new AccessPolicyProperties();
		views = mock(PolicyResourceViews.class);
		when(views.find(Offering.class)).thenReturn(Optional.of(new OfferingView()));
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, decisionCache, properties,
				new PolicyResourceRenderer(JSON_MAPPER, views));
		when(delegate.get(ID, Offering.class)).thenReturn(Mono.just(ENTITY));
		when(policyCarriers.isGoverned(Offering.class)).thenReturn(true);
	}

	private static <T> T asSubject(Subject subject, Supplier<T> call) {
		return ServerRequestContext.with(HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR,
				subject), call);
	}

	private static <T> T withoutSubject(Supplier<T> call) {
		return ServerRequestContext.with(HttpRequest.GET(PATH), call);
	}

	private Mono<Offering> getAsConsumer() {
		return asSubject(CONSUMER, () -> repository.get(ID, Offering.class));
	}

	private void carries(String uid, Map<String, Object> policy) {
		when(policyCarriers.resolve(ENTITY, PolicyScope.CATALOG))
				.thenReturn(new ResolvedPolicies(Map.of(uid, policy), List.of()));
	}

	private void decides(String uid, boolean permitted) {
		when(decisionCache.decide(eq(uid), any(), anyString(), anyString(), any(), any()))
				.thenReturn(Mono.just(AccessDecision.policy(permitted, "verdict", uid)));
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

		verifyNoInteractions(policyCarriers, decisionCache);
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

		verify(policyCarriers, never()).resolve(any(), any());
		verifyNoInteractions(decisionCache);
	}

	@Test
	void emptyDelegateResultStaysEmptyUndecided() {
		when(delegate.get(ID, Offering.class)).thenReturn(Mono.empty());

		expect(getAsConsumer(), false);

		verify(policyCarriers, never()).resolve(any(), any());
		verifyNoInteractions(decisionCache);
	}

	@ParameterizedTest
	@EnumSource(Decision.class)
	void noPoliciesAppliesDefaultDecision(Decision defaultDecision) {
		properties.setDefaultDecision(defaultDecision);
		when(policyCarriers.resolve(ENTITY, PolicyScope.CATALOG)).thenReturn(ResolvedPolicies.NONE);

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

	@Test
	void firstDenialSkipsRemainingPolicies() {
		Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
		policies.put(FIRST_UID, FIRST_POLICY);
		policies.put(SECOND_UID, SECOND_POLICY);
		when(policyCarriers.resolve(ENTITY, PolicyScope.CATALOG))
				.thenReturn(new ResolvedPolicies(policies, List.of()));
		decides(FIRST_UID, false);
		decides(SECOND_UID, true);

		expect(getAsConsumer(), false);

		verify(decisionCache, never()).decide(eq(SECOND_UID), any(), any(), any(), any(), any());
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
		when(policyCarriers.resolve(ENTITY, PolicyScope.CATALOG))
				.thenReturn(new ResolvedPolicies(Map.of(), List.of(UNREADABLE)));

		expect(getAsConsumer(), present);

		verifyNoInteractions(decisionCache);
	}

	@ParameterizedTest(name = "fail-open {0}")
	@ValueSource(booleans = {true, false})
	void unreadableBesideReadablePolicyIsNeverSkipped(boolean failOpen) {
		properties.setFailOpen(failOpen);
		when(policyCarriers.resolve(ENTITY, PolicyScope.CATALOG))
				.thenReturn(new ResolvedPolicies(Map.of(FIRST_UID, FIRST_POLICY), List.of(UNREADABLE)));
		decides(FIRST_UID, true);

		expect(getAsConsumer(), failOpen);

		// a closed unreadable policy short-circuits before the PDP is asked
		verify(decisionCache, times(failOpen ? 1 : 0)).decide(any(), any(), any(), any(), any(), any());
	}

	static Stream<Arguments> subjects() {
		return Stream.of(
				Arguments.of(Named.of("resolved subject",
						(Function<Supplier<Mono<Offering>>, Mono<Offering>>) call -> asSubject(CONSUMER, call)),
						CONSUMER),
				Arguments.of(Named.of("no subject attribute",
						(Function<Supplier<Mono<Offering>>, Mono<Offering>>) PolicyEnforcingEntityRepositoryTest::withoutSubject),
						Subject.ANONYMOUS));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("subjects")
	void decidesAtCatalogReadForRequestSubject(Function<Supplier<Mono<Offering>>, Mono<Offering>> request,
			Subject expected) throws IOException {
		carries(FIRST_UID, FIRST_POLICY);
		decides(FIRST_UID, true);

		expect(request.apply(() -> repository.get(ID, Offering.class)), true);

		ArgumentCaptor<ValidationRequest.Resource> resource = ArgumentCaptor.forClass(ValidationRequest.Resource.class);
		verify(decisionCache).decide(eq(FIRST_UID), eq(FIRST_POLICY), eq(PolicyScope.CATALOG.value()),
				eq(PolicyEnforcingEntityRepository.ACTION_READ), resource.capture(), eq(expected));
		assertEquals(new ValidationRequest.Resource(TYPE, ID.toString(),
				JSON_MAPPER.readValue(JSON_MAPPER.writeValueAsBytes(VIEW), Map.class)), resource.getValue());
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
		repository = new PolicyEnforcingEntityRepository(delegate, policyCarriers, decisionCache, properties,
				new PolicyResourceRenderer(jsonMapper, views));
		carries(FIRST_UID, FIRST_POLICY);

		expect(getAsConsumer(), false);

		verifyNoInteractions(decisionCache);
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
				Named.of("createDomainEntity", r -> r.createDomainEntity(ENTITY)),
				Named.of("updateDomainEntity", r -> r.updateDomainEntity(IDS, ENTITY)),
				Named.of("deleteDomainEntity", r -> r.deleteDomainEntity(ID)));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@ParameterizedTest(name = "{0}")
	@MethodSource("passThroughCalls")
	void delegatesUnchanged(Function<EntityRepository, Mono<?>> call) {
		Mono sentinel = Mono.just(new Object());
		when(call.apply(delegate)).thenReturn(sentinel);

		assertSame(sentinel, asSubject(CONSUMER, () -> call.apply(repository)));

		verifyNoInteractions(policyCarriers, decisionCache);
	}
}
