package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.context.exceptions.ConfigurationException;
import jakarta.inject.Singleton;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Fails the boot when a registered carrier governs a type missing from {@link AccessPolicyProperties#governedTypes()}: a module
 * without that carrier would pass references to such a type through undecided. The shared-models build checks
 * cover this project's carriers; the guard covers any carrier on the deployed classpath, a third-party one included.
 * A startup listener rather than {@code @Context}: Micronaut creates every {@code @Context} bean even when replaced.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class GovernedEntityTypesGuard implements ApplicationEventListener<StartupEvent> {

	private static final String MISSING_TYPES = "Policy carriers govern %s, which neither GovernedEntityTypes.ALL nor "
			+ "access-policy.additional-governed-types lists; list them in every module's configuration, so modules "
			+ "without these carriers drop references to them.";

	private final List<PolicyCarrier<?>> carriers;
	private final AccessPolicyProperties properties;

	public GovernedEntityTypesGuard(List<PolicyCarrier<?>> carriers, AccessPolicyProperties properties) {
		this.carriers = carriers;
		this.properties = properties;
	}

	@Override
	public void onApplicationEvent(StartupEvent event) {
		Set<String> governed = properties.governedTypes();
		Set<String> missing = new TreeSet<>();
		carriers.forEach(carrier -> carrier.entityTypes().stream()
				.filter(type -> !governed.contains(type))
				.forEach(missing::add));
		if (!missing.isEmpty()) {
			throw new ConfigurationException(MISSING_TYPES.formatted(missing));
		}
	}
}
