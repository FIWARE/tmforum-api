package org.fiware.tmforum.common.accesspolicy;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.PolicyBinding;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Turns a domain field holding a policy into a {@link CarriedPolicy}, so carriers never cast the stored value.
 */
public final class PolicyValues {

	/** The top-level {@code @schemaLocation} extension holding an entity's access policy (AP-24). */
	public static final String ACCESS_POLICY = "accessPolicy";

	private PolicyValues() {
	}

	/** The top-level {@code accessPolicy} entries, bound {@link PolicyBinding#ACCESS_POLICY}; null-safe. */
	public static List<CarriedPolicy> ownAccessPolicies(List<UnmappedProperty> properties, ObjectMapper objectMapper) {
		if (properties == null) {
			return List.of();
		}
		return properties.stream()
				.filter(Objects::nonNull)
				.filter(property -> ACCESS_POLICY.equals(property.getName()))
				.map(property -> carried(ACCESS_POLICY, property.getValue(), PolicyBinding.ACCESS_POLICY, objectMapper))
				.toList();
	}

	/** A policy found on a pre-AP-24 binding, bound {@link PolicyBinding#LEGACY_VISIBILITY}. */
	public static CarriedPolicy legacy(String location, Object value, ObjectMapper objectMapper) {
		return carried(location, value, PolicyBinding.LEGACY_VISIBILITY, objectMapper);
	}

	/**
	 * Converts {@code value} to a JSON map through {@code objectMapper}; never throws. A value that does not convert
	 * stays raw, so resolution reports it as not a JSON object.
	 */
	public static CarriedPolicy carried(String location, Object value, PolicyBinding binding,
			ObjectMapper objectMapper) {
		if (value == null || value instanceof Map<?, ?>) {
			return new CarriedPolicy(location, value, binding);
		}
		try {
			Map<?, ?> converted = objectMapper.convertValue(value, Map.class);
			return new CarriedPolicy(location, converted == null ? value : converted, binding);
		} catch (RuntimeException e) {
			// a value Jackson cannot shape into an object is malformed authoring, reported downstream
			return new CarriedPolicy(location, value, binding);
		}
	}
}
