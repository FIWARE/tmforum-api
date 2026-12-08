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
 * Fails the boot when a registered carrier governs a type missing from {@link GovernedEntityTypes#ALL}: a module
 * without that carrier would pass references to such a type through undecided.
 * A startup listener rather than {@code @Context}: Micronaut creates every {@code @Context} bean even when replaced.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class GovernedEntityTypesGuard implements ApplicationEventListener<StartupEvent> {

	private static final String MISSING_TYPES = "Policy carriers govern %s, which GovernedEntityTypes.ALL does not "
			+ "list; add them there, so modules without these carriers drop references to them.";

	public GovernedEntityTypesGuard(List<PolicyCarrier<?>> carriers) {
		check(carriers);
	}

	@Override
	public void onApplicationEvent(StartupEvent event) {
		// the check runs when the listener is created, before any event is delivered
	}

	/** Overridable only for test contexts that register a synthetic carrier; production has no override. */
	protected void check(List<PolicyCarrier<?>> carriers) {
		Set<String> missing = new TreeSet<>();
		carriers.forEach(carrier -> carrier.entityTypes().stream()
				.filter(type -> !GovernedEntityTypes.ALL.contains(type))
				.forEach(missing::add));
		if (!missing.isEmpty()) {
			throw new ConfigurationException(MISSING_TYPES.formatted(missing));
		}
	}
}
