package org.fiware.tmforum.common.rest;

import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.context.event.StartupEvent;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.GovernedEntityTypesGuard;

/**
 * Lets {@link CharacterizationPolicyCarrier} govern a type outside {@code GovernedEntityTypes.ALL}; exists only in
 * the contexts that register that carrier, so every other context runs the real guard. It must stay a startup
 * listener: the typed listener lookup only drops the replaced guard when this bean is among its candidates.
 */
@Singleton
@Replaces(GovernedEntityTypesGuard.class)
@Requires(property = CharacterizationPolicyCarrier.ENABLED_PROPERTY, value = "true")
public class CharacterizationGovernedTypesGuard implements ApplicationEventListener<StartupEvent> {

	@Override
	public void onApplicationEvent(StartupEvent event) {
		// the characterization carrier's type is deliberately outside ALL
	}
}
