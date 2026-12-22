package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;

/**
 * Has a reference whose id names a governed type validated as local in {@code enforce}, even under an external href.
 * Skipped as external, a hidden entity would be written unchecked, its contract policy included (AP-9). Decided on the
 * id alone, so a stored id and an unknown one answer alike; {@code observe} only logs.
 */
@Slf4j
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class GovernedExternalReferences {

	static final String OBSERVED_EXTERNAL = "Observe mode skips the external reference {} (href {}); enforce validates "
			+ "it as local, since its id names a governed type.";

	private final AccessPolicyProperties properties;

	public GovernedExternalReferences(AccessPolicyProperties properties) {
		this.properties = properties;
	}

	/** True when a reference to {@code id} under the external {@code href} must resolve locally anyway. */
	public boolean validatesLocally(URI id, URI href) {
		boolean governed = id != null && PolicyCarriers.typeSegment(id.toString())
				.filter(properties.governedTypes()::contains).isPresent();
		if (governed && properties.getMode() == AccessPolicyProperties.Mode.OBSERVE) {
			log.info(OBSERVED_EXTERNAL, id, href);
			return false;
		}
		return governed;
	}
}
