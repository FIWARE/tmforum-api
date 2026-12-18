package org.fiware.tmforum.productcatalog;

import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepository;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Asserts on the module's real context, on every backend, that the injected {@code EntityRepository} is the
 * {@code @StorageAdapter} bean with access policies off, and the decorator wrapping it with them on.
 */
public class AccessPolicyWiringIT {

	private static final String PACKAGE = "org.fiware.tmforum.productcatalog";
	// only syntactically checked: nothing calls them while the context starts
	private static final String JWKS_URI = "https://jwks.wiring-it.example.org/jwks";
	private static final String ISSUER = "https://issuer.wiring-it.example.org";
	private static final String PDP_URL = "http://pdp.wiring-it.example.org:8080";

	@ParameterizedTest(name = "enabled={0}")
	@ValueSource(booleans = {false, true})
	public void injectsTheDecoratorOnlyWhenEnabled(boolean enabled) {
		// micronaut.environments (cache, broker) comes from the failsafe argLine, as for every @MicronautTest
		try (ApplicationContext context = new FirstMatchConfigContextBuilder()
				.packages(PACKAGE)
				.properties(properties(enabled))
				.start()) {
			EntityRepository injected = context.getBean(EntityRepository.class);
			EntityRepository adapter = context.getBean(EntityRepository.class,
					Qualifiers.byStereotype(StorageAdapter.class));

			if (enabled) {
				PolicyEnforcingEntityRepository decorator = assertInstanceOf(PolicyEnforcingEntityRepository.class,
						injected, "With the feature on, the decorator must be the injected repository.");
				assertNotSame(decorator, adapter, "The @StorageAdapter lookup must not return the decorator.");
				assertSame(adapter, decorator.getDelegate(), "The decorator must delegate to the adapter.");
			} else {
				assertSame(adapter, injected, "With the feature off, the adapter must be the injected repository.");
			}
		}
	}

	private static Map<String, Object> properties(boolean enabled) {
		Map<String, Object> properties = new HashMap<>();
		properties.put(AccessPolicyProperties.ENABLED_PROPERTY, String.valueOf(enabled));
		if (enabled) {
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", JWKS_URI);
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.issuer", ISSUER);
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api");
			properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", PDP_URL);
		}
		return properties;
	}
}
