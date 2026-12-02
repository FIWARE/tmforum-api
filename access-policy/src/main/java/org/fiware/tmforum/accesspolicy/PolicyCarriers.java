package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The registry of every {@link PolicyCarrier} bean. Answers per class whether it is governed, so an ungoverned entity
 * is never read; eager ({@code @Context}) so two carriers whose types are equal or related fail the boot.
 */
@Context
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyCarriers {

	private static final String RELATED_CARRIERS = "Policy carriers %s and %s govern related types %s and %s";
	private static final String AMBIGUOUS_CARRIERS = "ambiguous policy carriers: ";
	private static final String NO_COMPOSITION = "the carrier returned no composition list";
	private static final String INCOMPLETE_REFERENCE = "the carrier returned a composed reference without id or type";

	private final List<PolicyCarrier<?>> registered;
	private final ClassValue<List<PolicyCarrier<?>>> carriersByType;
	private final Map<String, Class<?>> governedByName = new ConcurrentHashMap<>();

	public PolicyCarriers(List<PolicyCarrier<?>> carriers) {
		this.registered = List.copyOf(carriers);
		for (int i = 0; i < registered.size(); i++) {
			for (int j = i + 1; j < registered.size(); j++) {
				requireUnrelated(registered.get(i), registered.get(j));
			}
		}
		this.carriersByType = new ClassValue<>() {
			@Override
			protected List<PolicyCarrier<?>> computeValue(Class<?> type) {
				return registered.stream().filter(carrier -> carrier.carriedType().isAssignableFrom(type)).toList();
			}
		};
	}

	private static void requireUnrelated(PolicyCarrier<?> first, PolicyCarrier<?> second) {
		Class<?> firstType = first.carriedType();
		Class<?> secondType = second.carriedType();
		if (firstType.isAssignableFrom(secondType) || secondType.isAssignableFrom(firstType)) {
			throw new ConfigurationException(RELATED_CARRIERS.formatted(first.getClass().getName(),
					second.getClass().getName(), firstType.getName(), secondType.getName()));
		}
	}

	/** True when a carrier governs {@code type} or one of its supertypes. */
	public boolean isGoverned(Class<?> type) {
		return !carriersByType.get(type).isEmpty();
	}

	/**
	 * The governed class named {@code typeName}, as {@link Class#getName()} wrote it into a cached
	 * {@link CompositionNode}; empty for an unknown or ungoverned name. Loads without initializing.
	 */
	Optional<Class<?>> governedType(String typeName) {
		if (typeName == null) {
			return Optional.empty();
		}
		Class<?> known = governedByName.get(typeName);
		if (known != null) {
			return Optional.of(known);
		}
		// a carrier's loader sees its own type and the subtypes next to it
		for (PolicyCarrier<?> carrier : registered) {
			try {
				Class<?> type = Class.forName(typeName, false, carrier.carriedType().getClassLoader());
				if (isGoverned(type)) {
					governedByName.put(typeName, type);
					return Optional.of(type);
				}
			} catch (ClassNotFoundException | LinkageError e) {
				// not visible to this carrier's loader; the next one may know it
			}
		}
		return Optional.empty();
	}

	/** The policies {@code entity} carries at {@code scope}; {@link ResolvedPolicies#NONE} for null or ungoverned. */
	public ResolvedPolicies resolve(Object entity, PolicyScope scope) {
		if (entity == null) {
			return ResolvedPolicies.NONE;
		}
		List<PolicyCarrier<?>> matching = carriersByType.get(entity.getClass());
		if (matching.isEmpty()) {
			return ResolvedPolicies.NONE;
		}
		if (matching.size() > 1) {
			return ResolvedPolicies.unreadable(ambiguous(entity, matching));
		}
		return resolve(matching.getFirst(), entity, scope);
	}

	private static <T> ResolvedPolicies resolve(PolicyCarrier<T> carrier, Object entity, PolicyScope scope) {
		return carrier.resolve(carrier.carriedType().cast(entity), scope);
	}

	/** {@code entity}'s id; empty for null, ungoverned, ambiguous, a null id or a failing carrier, never throws. */
	public Optional<URI> idOf(Object entity) {
		if (entity == null) {
			return Optional.empty();
		}
		List<PolicyCarrier<?>> matching = carriersByType.get(entity.getClass());
		if (matching.size() != 1) {
			return Optional.empty();
		}
		try {
			return Optional.ofNullable(id(matching.getFirst(), entity));
		} catch (RuntimeException e) {
			return Optional.empty();
		}
	}

	private static <T> URI id(PolicyCarrier<T> carrier, Object entity) {
		return carrier.id(carrier.carriedType().cast(entity));
	}

	/** {@code entity}'s unscoped view; {@link View#NONE} for null or ungoverned, never throws for a failing carrier. */
	View view(Object entity) {
		if (entity == null) {
			return View.NONE;
		}
		List<PolicyCarrier<?>> matching = carriersByType.get(entity.getClass());
		if (matching.isEmpty()) {
			return View.NONE;
		}
		if (matching.size() > 1) {
			return new View(List.of(), List.of(ambiguous(entity, matching)), List.of());
		}
		return view(matching.getFirst(), entity);
	}

	private static <T> View view(PolicyCarrier<T> carrier, Object entity) {
		T typed = carrier.carriedType().cast(entity);
		Walked<CarriedPolicy> carried = walk(carrier, () -> carrier.carriedPolicies(typed),
				ScopedPolicyResolution.NO_CARRIED_POLICIES);
		Walked<ComposedReference> composed = walk(carrier, () -> carrier.composedOf(typed), NO_COMPOSITION);
		List<UnreadablePolicy> unreadable = new ArrayList<>();
		Stream.of(carried.failure(), composed.failure()).filter(Objects::nonNull).forEach(unreadable::add);
		List<ComposedReference> references = new ArrayList<>();
		for (ComposedReference reference : composed.values()) {
			if (reference == null || reference.id() == null || reference.type() == null) {
				unreadable.add(failure(carrier, INCOMPLETE_REFERENCE));
			} else {
				references.add(reference);
			}
		}
		return new View(carried.values(), unreadable, references);
	}

	private static UnreadablePolicy ambiguous(Object entity, List<PolicyCarrier<?>> matching) {
		return new UnreadablePolicy(entity.getClass().getName(), null,
				AMBIGUOUS_CARRIERS + matching.stream().map(carrier -> carrier.carriedType().getName()).toList());
	}

	/** Runs one walk over a carrier's domain object; a null list or a thrown exception becomes the failure. */
	static <R> Walked<R> walk(PolicyCarrier<?> carrier, Supplier<List<R>> walk, String nullReason) {
		try {
			List<R> values = walk.get();
			return values == null ? new Walked<>(List.of(), failure(carrier, nullReason)) : new Walked<>(values, null);
		} catch (RuntimeException e) {
			return new Walked<>(List.of(), failure(carrier, ScopedPolicyResolution.CARRIER_FAILED + e));
		}
	}

	static UnreadablePolicy failure(PolicyCarrier<?> carrier, String reason) {
		return new UnreadablePolicy(carrier.carriedType().getName(), null, reason);
	}

	/** One carrier walk: its values, or empty with the {@code failure} standing in for them. */
	record Walked<R>(List<R> values, UnreadablePolicy failure) {
	}

	/**
	 * One entity's raw policies at every scope, the ones that failed before any could be read, and its direct
	 * composition. {@code carried} may hold nulls, which scoped resolution reports as unreadable.
	 */
	record View(List<CarriedPolicy> carried, List<UnreadablePolicy> unreadable, List<ComposedReference> composedOf) {

		static final View NONE = new View(List.of(), List.of(), List.of());
	}
}
