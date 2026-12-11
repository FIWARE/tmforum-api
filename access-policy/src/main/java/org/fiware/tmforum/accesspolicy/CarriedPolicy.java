package org.fiware.tmforum.accesspolicy;

import java.util.Objects;

/**
 * One raw policy found on an entity. {@code location} is a diagnostic path such as {@code accessPolicy};
 * {@code value} is the JSON tree (maps, lists, scalars). {@code binding} is never null, so a re-wrap cannot drop it.
 */
public record CarriedPolicy(String location, Object value, PolicyBinding binding) {

	public CarriedPolicy {
		Objects.requireNonNull(binding, "binding");
	}
}
