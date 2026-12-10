package org.fiware.tmforum.accesspolicy;

import java.net.URI;
import java.util.List;
import java.util.Set;

/**
 * Finds the ODRL policies an entity type carries. Implementations only walk their domain object; action filtering,
 * uid keying and malformed handling live in {@link #resolve}, which implementations do not override.
 */
public interface PolicyCarrier<T> {

	/** The governed type; subclasses resolve through this carrier too. */
	Class<T> carriedType();

	/**
	 * The NGSI-LD type segments of the governed type's ids, so an id alone tells whether a write can change a cached
	 * composition. Must include every subclass's segment: a write to an id of an unlisted segment evicts nothing.
	 */
	Set<String> entityTypes();

	/** {@code entity}'s NGSI-LD id, so a listed entity can be decided; must only walk the domain object. */
	URI id(T entity);

	/**
	 * Whether {@code id}'s NGSI-LD type segment is one that {@code entity}'s class maps. False catches a document a
	 * client's {@code type} filter listed into another class, which must not be decided as that class.
	 */
	boolean hasOwnType(T entity, URI id);

	/** Every raw policy on {@code entity}, for any action, in a stable order. */
	List<CarriedPolicy> carriedPolicies(T entity);

	/**
	 * The entities {@code entity} is directly composed of, whose policies it inherits; never their references in turn.
	 * Must only walk the domain object, never read storage.
	 */
	default List<ComposedReference> composedOf(T entity) {
		return List.of();
	}

	/**
	 * The governed types whose entities this type lists and passes its policies to; empty when it contains nothing.
	 * Static, so containers and contained types are known without a read.
	 */
	default Set<Class<?>> containedTypes() {
		return Set.of();
	}

	/**
	 * The entities {@code entity} lists, as a container of {@link #containedTypes()}. Must only walk the domain object,
	 * never read storage.
	 */
	default List<ComposedReference> containedLinks(T entity) {
		return List.of();
	}

	/**
	 * The policies {@code entity} carries for {@code action}, legacy bindings only while {@code legacyBindings}; never
	 * throws, a failing walk comes back unreadable.
	 */
	default ResolvedPolicies resolve(T entity, PolicyAction action, boolean legacyBindings) {
		try {
			PolicyCarriers.Walked<CarriedPolicy> carried = PolicyCarriers.walk(this,
					() -> carriedPolicies(entity), ScopedPolicyResolution.NO_CARRIED_POLICIES);
			if (carried.failure() != null) {
				return ResolvedPolicies.unreadable(carried.failure());
			}
			return ScopedPolicyResolution.resolve(carried.values(), action, legacyBindings);
		} catch (RuntimeException e) {
			return ResolvedPolicies.unreadable(PolicyCarriers.failure(this, ScopedPolicyResolution.CARRIER_FAILED + e));
		}
	}
}
