package org.fiware.tmforum.common.rest;

import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.context.event.StartupEvent;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.GovernedEntityTypesGuard;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;

import java.util.List;

/**
 * Lets {@link CharacterizationPolicyCarrier} govern a type outside {@code GovernedEntityTypes.ALL}; exists only in
 * the contexts that register that carrier, so every other context runs the real guard. Re-declares the listener
 * interface: without it the typed listener lookup misses this bean, and the replaced guard runs anyway.
 */
@Singleton
@Replaces(GovernedEntityTypesGuard.class)
@Requires(property = CharacterizationPolicyCarrier.ENABLED_PROPERTY, value = "true")
public class CharacterizationGovernedTypesGuard extends GovernedEntityTypesGuard
		implements ApplicationEventListener<StartupEvent> {

	public CharacterizationGovernedTypesGuard(List<PolicyCarrier<?>> carriers) {
		super(carriers);
	}

	@Override
	protected void check(List<PolicyCarrier<?>> carriers) {
		// the characterization carrier's type is deliberately outside ALL
	}
}
