package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.qualifiers.Qualifiers;
import jakarta.inject.Singleton;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.StoredReference;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.security.CodeSource;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asserts on a running context that the decorators are the {@code EntityRepository} and {@code ReferenceReadRepository}
 * exactly when the feature is on, that the {@code @StorageAdapter} lookups return the adapters either way, and that the
 * composition walk reads the adapter.
 */
class PolicyEnforcingEntityRepositoryContextTest {

	private static final String STUB_ADAPTER_PROPERTY = "policy-enforcing-wiring-probe.enabled";
	private static final String JWKS_URI = "https://jwks.example.org/jwks";
	private static final String ACCESS_POLICY_PACKAGE = PolicyEnforcingEntityRepository.class.getPackageName();
	/** A type from {@link GovernedEntityTypes#ALL}, so the guard lets the test carrier boot; the name is irrelevant. */
	private static final String NODE_TYPE = "catalog";
	private static final String ROOT_ID = "urn:ngsi-ld:" + NODE_TYPE + ":root";
	private static final String CHILD_ID = "urn:ngsi-ld:" + NODE_TYPE + ":child";
	private static final String CHILD_UID = "urn:policy:wiring-child";
	private static final Map<String, Object> CHILD_POLICY = PolicyResolverTest.policy(CHILD_UID);
	private static final Map<String, WiringNode> NODES = Map.of(
			ROOT_ID, new WiringNode(ROOT_ID, List.of(), List.of(CHILD_ID)),
			CHILD_ID, new WiringNode(CHILD_ID, List.of(CHILD_POLICY), List.of()));
	private static final Subject CONSUMER = Subject.of("did:web:consumer", Map.of(), Instant.EPOCH,
			TestTokens.UNVALIDATED_TOKEN);

	/**
	 * Configuration-properties definitions, which Micronaut registers ungated and carry no behaviour, plus the
	 * listener that serves the named clients of every module.
	 */
	private static final Set<String> PROPERTIES_BEANS = Set.of(AccessPolicyProperties.class.getName(),
			AccessPolicyProperties.Jwt.class.getName(), AccessPolicyProperties.Pdp.class.getName(),
			AccessPolicyProperties.Audit.class.getName(), AccessPolicyProperties.CursorMemoSettings.class.getName(),
			AccessPolicyProperties.ResourceConstraints.class.getName(), DirectProxyAddressListener.class.getName());
	/** Joins once {@code access-policy.*} is configured at all, so it can reject a non-canonical {@code enabled}. */
	private static final Set<String> CONFIGURED_BEANS = Stream.concat(PROPERTIES_BEANS.stream(),
			Stream.of(AccessPolicyConfigurationGuard.class.getName())).collect(Collectors.toSet());

	private static Stream<Arguments> configurations() {
		return Stream.of(
				Arguments.of("enabled unset", null, PROPERTIES_BEANS),
				Arguments.of("enabled false", Boolean.FALSE, CONFIGURED_BEANS),
				Arguments.of("enabled true", Boolean.TRUE, Set.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("configurations")
	void decoratesTheAdapterOnlyWhenEnabled(String name, Boolean enabledValue, Set<String> offBeans) {
		boolean enabled = Boolean.TRUE.equals(enabledValue);
		try (ApplicationContext context = ApplicationContext.run(properties(enabledValue))) {
			EntityRepository primary = context.getBean(EntityRepository.class);
			EntityRepository adapter = context.getBean(EntityRepository.class,
					Qualifiers.byStereotype(StorageAdapter.class));

			ReferenceReadRepository primaryReferences = context.getBean(ReferenceReadRepository.class);
			ReferenceReadRepository referenceAdapter = context.getBean(ReferenceReadRepository.class,
					Qualifiers.byStereotype(StorageAdapter.class));

			assertInstanceOf(StubAdapter.class, adapter, "The @StorageAdapter lookup must return the adapter.");
			assertInstanceOf(StubReferenceAdapter.class, referenceAdapter,
					"The @StorageAdapter lookup must return the reference adapter.");
			if (enabled) {
				PolicyEnforcingEntityRepository decorator = assertInstanceOf(PolicyEnforcingEntityRepository.class,
						primary, "With the feature on, the decorator must be the injected repository.");
				assertSame(adapter, decorator.getDelegate(), "The decorator must delegate to the adapter.");
				PolicyEnforcingReferenceReadRepository referenceDecorator = assertInstanceOf(
						PolicyEnforcingReferenceReadRepository.class, primaryReferences,
						"With the feature on, the reference decorator must be the injected reference port.");
				assertSame(referenceAdapter, referenceDecorator.getDelegate(),
						"The reference decorator must delegate to the adapter.");
				assertTrue(context.containsBean(CursorMemo.class), "With the feature on, the cursor memo must exist.");
			} else {
				assertSame(adapter, primary, "With the feature off, the adapter must be the injected repository.");
				assertSame(referenceAdapter, primaryReferences,
						"With the feature off, the adapter must be the injected reference port.");
				assertEquals(offBeans, mainBeansOfThisModule(context),
						"With the feature off, no access-policy bean may exist beyond its configuration and the proxy listener.");
			}
		}
	}

	@Test
	void compositionWalkReadsThroughTheDelegateNotTheDecorator() {
		try (StubPolicyDecisionPoint pdp = StubPolicyDecisionPoint.start().defaultAnswer(false);
				ApplicationContext context = ApplicationContext.run(withPdp(pdp))) {
			PolicyResolver resolver = context.getBean(PolicyResolver.class);
			EntityRepository decorator = context.getBean(EntityRepository.class);
			assertSame(context.getBean(EntityRepository.class, Qualifiers.byStereotype(StorageAdapter.class)),
					resolver.getDelegate(), "The walk must read the adapter.");
			assertNotSame(decorator, resolver.getDelegate(), "The walk must never read the decorator.");
			HttpRequest<Object> request = HttpRequest.GET("/" + NODE_TYPE + "/" + ROOT_ID)
					.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, CONSUMER);

			// subscribed inside the request scope, so a walk misrouted through the decorator would be filtered
			WiringNode hidden = ServerRequestContext.with(request,
					(Supplier<WiringNode>) () -> decorator.get(URI.create(CHILD_ID), WiringNode.class).block());
			ResolvedPolicies resolved = ServerRequestContext.with(request,
					(Supplier<ResolvedPolicies>) () -> resolver.resolve(NODES.get(ROOT_ID), URI.create(ROOT_ID),
							PolicyAction.READ).block());

			assertNull(hidden, "The decorator must deny the child, or this test proves nothing.");
			assertEquals(Set.of(CHILD_UID), Set.copyOf(resolved.labels()),
					"The restricted child's policy must reach the root.");
			assertEquals(List.of(), resolved.unreadable());
		}
	}

	private static Map<String, Object> withPdp(StubPolicyDecisionPoint pdp) {
		Map<String, Object> properties = properties(Boolean.TRUE);
		properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", pdp.url());
		return properties;
	}

	private static Map<String, Object> properties(Boolean enabledValue) {
		Map<String, Object> properties = new HashMap<>();
		properties.put(STUB_ADAPTER_PROPERTY, "true");
		if (enabledValue != null) {
			properties.put(AccessPolicyProperties.ENABLED_PROPERTY, enabledValue.toString());
		}
		if (Boolean.TRUE.equals(enabledValue)) {
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", JWKS_URI);
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.issuer", TestTokens.ISSUER);
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.audience", TestTokens.AUDIENCE);
			properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", AccessPolicyPropertiesTest.VALID_PDP_URL);
			properties.putAll(TestCaches.ENABLED_CACHES);
		}
		return properties;
	}

	/** Bean types from this module's main classes, so test probes in the same package do not count. */
	private static Set<String> mainBeansOfThisModule(ApplicationContext context) {
		CodeSource mainClasses = PolicyEnforcingEntityRepository.class.getProtectionDomain().getCodeSource();
		return context.getAllBeanDefinitions().stream()
				.map(BeanDefinition::getBeanType)
				.filter(type -> type.getPackageName().startsWith(ACCESS_POLICY_PACKAGE))
				.filter(type -> Objects.equals(mainClasses, type.getProtectionDomain().getCodeSource()))
				.map(Class::getName)
				.collect(Collectors.toSet());
	}

	/** A governed test entity carrying {@code policies} and composed of the {@code children} ids. */
	record WiringNode(String id, List<Object> policies, List<String> children) {
	}

	/** Governs {@link WiringNode}; gated like {@link StubAdapter}. */
	@Singleton
	@Requires(property = STUB_ADAPTER_PROPERTY, value = "true")
	static class WiringNodeCarrier implements PolicyCarrier<WiringNode> {

		@Override
		public Class<WiringNode> carriedType() {
			return WiringNode.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(NODE_TYPE);
		}

		@Override
		public URI id(WiringNode entity) {
			return URI.create(entity.id());
		}

		@Override
		public boolean hasOwnType(WiringNode entity, URI id) {
			return true;
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(WiringNode entity) {
			return entity.policies().stream().map(policy -> new CarriedPolicy("accessPolicy", policy,
					PolicyBinding.ACCESS_POLICY)).toList();
		}

		@Override
		public List<ComposedReference> composedOf(WiringNode entity) {
			return entity.children().stream().map(child -> new ComposedReference(child, WiringNode.class)).toList();
		}
	}

	/** Renders a {@link WiringNode} as its id, so the decorator asks the PDP instead of failing on rendering. */
	@Singleton
	@Requires(property = STUB_ADAPTER_PROPERTY, value = "true")
	static class WiringNodeView implements PolicyResourceView<WiringNode> {

		@Override
		public Class<WiringNode> viewedType() {
			return WiringNode.class;
		}

		@Override
		public Object view(WiringNode entity) {
			return Map.of("id", entity.id());
		}
	}

	/**
	 * The storage adapter the decorator wraps; gated, so it joins no other context started in this module. Serves the
	 * {@link WiringNode}s synchronously, so a read on the request thread sees the request context.
	 */
	@Singleton
	@StorageAdapter
	@Requires(property = STUB_ADAPTER_PROPERTY, value = "true")
	static class StubAdapter implements EntityRepository {

		@Override
		public <T> Mono<T> get(URI id, Class<T> entityClass) {
			WiringNode node = NODES.get(id.toString());
			return node != null && entityClass.isInstance(node) ? Mono.just(entityClass.cast(node)) : Mono.empty();
		}

		@Override
		public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, Class<T> entityClass,
				EntityQuery query, String ids, String types) {
			return Mono.empty();
		}

		@Override
		public <T> Mono<PagedResult<T>> findEntitiesPolymorphic(Integer offset, Integer limit, String types,
				EntityQuery query, String ids, Function<String, Class<? extends T>> typeToClass) {
			return Mono.empty();
		}

		@Override
		public <T> Mono<Void> createDomainEntity(T domainEntity) {
			return Mono.empty();
		}

		@Override
		public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
			return Mono.empty();
		}

		@Override
		public Mono<Void> deleteDomainEntity(URI id) {
			return Mono.empty();
		}
	}

	/** The reference adapter the reference decorator wraps; gated like {@link StubAdapter}. */
	@Singleton
	@StorageAdapter
	@Requires(property = STUB_ADAPTER_PROPERTY, value = "true")
	static class StubReferenceAdapter implements ReferenceReadRepository {

		@Override
		public Mono<StoredReference> referenceExists(String id, List<String> acceptedTypes) {
			return Mono.empty();
		}

		@Override
		public Mono<StoredReference> findReference(String id) {
			return Mono.empty();
		}
	}
}
