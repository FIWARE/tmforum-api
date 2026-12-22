package org.fiware.tmforum.common.rest;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;

import java.net.URI;
import java.util.List;
import java.util.Set;

/**
 * Governs {@link CharacterizationEntity} without carrying a policy, so its composition node is cached and evicted:
 * the cache ignores ids of ungoverned types.
 */
@Singleton
@Requires(property = CharacterizationPolicyCarrier.ENABLED_PROPERTY, value = "true")
public class CharacterizationPolicyCarrier implements PolicyCarrier<CharacterizationEntity> {

	public static final String ENABLED_PROPERTY = "test.characterization-carrier.enabled";

	@Override
	public Class<CharacterizationEntity> carriedType() {
		return CharacterizationEntity.class;
	}

	@Override
	public Set<String> entityTypes() {
		return Set.of(CharacterizationEntity.TYPE);
	}

	@Override
	public URI id(CharacterizationEntity entity) {
		return entity.getId();
	}

	@Override
	public boolean hasOwnType(CharacterizationEntity entity, URI id) {
		return true;
	}

	@Override
	public List<CarriedPolicy> carriedPolicies(CharacterizationEntity entity) {
		return List.of();
	}
}
