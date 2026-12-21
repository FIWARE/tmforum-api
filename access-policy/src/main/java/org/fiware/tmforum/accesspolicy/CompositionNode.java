package org.fiware.tmforum.accesspolicy;

import java.util.List;
import java.util.Optional;

/**
 * One composed entity's own policies and direct references, as {@link CompositionCache} keeps it per entity id; never
 * its subtree, so evicting one changed id is exact. Plain components, so Jackson binds it for the Redis backend.
 */
public record CompositionNode(List<CarriedPolicy> carried, List<UnreadablePolicy> unreadable,
		List<Reference> composedOf) {

	static CompositionNode of(PolicyCarriers.View view) {
		return new CompositionNode(view.carried(), view.unreadable(),
				view.composedOf().stream().map(Reference::of).toList());
	}

	/** A {@link ComposedReference} with its type by name, since a {@link Class} does not survive the JSON cache. */
	public record Reference(String id, String typeName) {

		static Reference of(ComposedReference reference) {
			return new Reference(reference.id(), reference.type().getName());
		}

		/** The reference back; empty when {@code typeName} names no governed type, which then adds no policy. */
		Optional<ComposedReference> toComposed(PolicyCarriers policyCarriers) {
			return policyCarriers.governedType(typeName).map(type -> new ComposedReference(id, type));
		}
	}
}
