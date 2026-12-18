package org.fiware.tmforum.accesspolicy;

import java.util.List;
import java.util.Map;

/**
 * Every container (catalog, category) that lists an entity, by the listed entity's id, from one unfiltered scan of the
 * container types. {@code stamp} is drawn per load, so a process can tell its local copy is still the cached one.
 * Plain components, so Jackson binds it for the Redis backend.
 */
public record ContainerIndex(String stamp, Map<String, List<CompositionNode.Reference>> containersByChild) {

	/** The containers listing {@code id}; empty when none does. */
	List<CompositionNode.Reference> containersOf(String id) {
		return containersByChild == null ? List.of() : containersByChild.getOrDefault(id, List.of());
	}
}
