package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.qualifiers.Qualifiers;
import jakarta.inject.Singleton;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.security.CodeSource;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Asserts on a running context that the decorator is the {@code EntityRepository} exactly when the feature is on, and
 * that the {@code @StorageAdapter} lookup returns the adapter either way.
 */
class PolicyEnforcingEntityRepositoryContextTest {

	private static final String STUB_ADAPTER_PROPERTY = "policy-enforcing-wiring-probe.enabled";
	private static final String JWKS_URI = "http://jwks.example.org/jwks";
	private static final String ACCESS_POLICY_PACKAGE = PolicyEnforcingEntityRepository.class.getPackageName();

	/** Configuration-properties definitions, which Micronaut registers ungated; they carry no behaviour. */
	private static final Set<String> PROPERTIES_BEANS = Set.of(AccessPolicyProperties.class.getName(),
			AccessPolicyProperties.Jwt.class.getName(), AccessPolicyProperties.Pdp.class.getName(),
			AccessPolicyProperties.Audit.class.getName());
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

			assertInstanceOf(StubAdapter.class, adapter, "The @StorageAdapter lookup must return the adapter.");
			if (enabled) {
				PolicyEnforcingEntityRepository decorator = assertInstanceOf(PolicyEnforcingEntityRepository.class,
						primary, "With the feature on, the decorator must be the injected repository.");
				assertSame(adapter, decorator.getDelegate(), "The decorator must delegate to the adapter.");
			} else {
				assertSame(adapter, primary, "With the feature off, the adapter must be the injected repository.");
				assertEquals(offBeans, mainBeansOfThisModule(context),
						"With the feature off, no access-policy bean may exist beyond its configuration.");
			}
		}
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
			properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", AccessPolicyPropertiesTest.VALID_PDP_URL);
			properties.putAll(TestCaches.DECISIONS);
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

	/**
	 * The storage adapter the decorator wraps; gated, so it joins no other context started in this module.
	 */
	@Singleton
	@StorageAdapter
	@Requires(property = STUB_ADAPTER_PROPERTY, value = "true")
	static class StubAdapter implements EntityRepository {

		@Override
		public <T> Mono<T> get(URI id, Class<T> entityClass) {
			return Mono.empty();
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
}
