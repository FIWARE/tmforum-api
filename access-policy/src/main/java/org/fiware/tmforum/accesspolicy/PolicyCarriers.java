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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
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
	static final String NO_ENTITY = "there is no entity";
	static final String UNGOVERNED = "no carrier governs its class";
	static final String NO_ID = "its carrier read no id";
	static final String ID_FAILED = "its carrier failed to read the id: ";
	static final String FOREIGN_TYPE = "its id names a type its class does not map";
	static final String NO_CONTAINED_LINKS = "the carrier returned no contained links";
	private static final String NGSI_LD_ID_PREFIX = "urn:ngsi-ld:";
	private static final char ID_SEPARATOR = ':';

	private final List<PolicyCarrier<?>> registered;
	private final ClassValue<List<PolicyCarrier<?>>> carriersByType;
	private final Map<String, Class<?>> governedByName = new ConcurrentHashMap<>();
	private final List<ContainerType> containerTypes;
	private final Set<String> containerEntityTypes;
	private final Set<String> governedEntityTypes;
	private final Map<String, Class<?>> governedTypesByEntityType;
	private final Set<Class<?>> containedTypes;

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
		this.containerTypes = registered.stream().filter(carrier -> !carrier.containedTypes().isEmpty())
				.map(carrier -> new ContainerType(carrier.carriedType(), Set.copyOf(carrier.entityTypes())))
				.toList();
		this.containerEntityTypes = containerTypes.stream().flatMap(container -> container.entityTypes().stream())
				.collect(Collectors.toUnmodifiableSet());
		this.governedEntityTypes = registered.stream().flatMap(carrier -> carrier.entityTypes().stream())
				.collect(Collectors.toUnmodifiableSet());
		// two carriers listing one entity type keep the first registered, so the type stays governed either way
		this.governedTypesByEntityType = registered.stream().flatMap(carrier -> carrier.entityTypes().stream()
						.map(entityType -> Map.<String, Class<?>>entry(entityType, carrier.carriedType())))
				.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue, (first, second) -> first));
		this.containedTypes = registered.stream().flatMap(carrier -> carrier.containedTypes().stream())
				.collect(Collectors.toUnmodifiableSet());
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

	/** The carriers that list other governed entities, in registration order; their scan builds the container index. */
	public List<ContainerType> containerTypes() {
		return containerTypes;
	}

	/** True when {@code type} or one of its supertypes is one of {@link #containerTypes()}. */
	public boolean isContainerType(Class<?> type) {
		return containerTypes.stream().anyMatch(container -> container.type().isAssignableFrom(type));
	}

	/** True when some container lists entities of {@code type} or one of its supertypes. */
	public boolean isContained(Class<?> type) {
		return containedTypes.stream().anyMatch(contained -> contained.isAssignableFrom(type));
	}

	/** True when {@code id}'s NGSI-LD type segment is a container's, so a write to it changes other entities' links. */
	public boolean isContainerId(String id) {
		return typeSegment(id).filter(containerEntityTypes::contains).isPresent();
	}

	/** True when {@code id}'s NGSI-LD type segment is one a carrier governs, so a node of it may be cached. */
	public boolean isGovernedId(String id) {
		return typeSegment(id).filter(governedEntityTypes::contains).isPresent();
	}

	/**
	 * The carried class whose carrier stores entities under NGSI-LD type {@code entityType}; empty for null or an
	 * ungoverned type. Pass the stored type, never an id's type segment, which need not match it.
	 */
	public Optional<Class<?>> governedTypeOf(String entityType) {
		return entityType == null ? Optional.empty() : Optional.ofNullable(governedTypesByEntityType.get(entityType));
	}

	/** True when {@code id}'s NGSI-LD type segment is one a carrier of {@code type} stores it under. */
	public boolean isIdOf(Class<?> type, String id) {
		return typeSegment(id).filter(segment -> carriersByType.get(type).stream()
				.anyMatch(carrier -> carrier.entityTypes().contains(segment))).isPresent();
	}

	/**
	 * The entities container {@code entity} lists; empty when no single carrier governs it. Entries without id or type
	 * are dropped, a failing or null walk throws, so a scan reading it fails rather than miss a link.
	 */
	public List<ComposedReference> containedLinks(Object entity) {
		List<PolicyCarrier<?>> matching = entity == null ? List.of() : carriersByType.get(entity.getClass());
		if (matching.size() != 1) {
			return List.of();
		}
		List<ComposedReference> links = containedLinks(matching.getFirst(), entity);
		if (links == null) {
			throw new IllegalStateException(failure(matching.getFirst(), NO_CONTAINED_LINKS).toString());
		}
		return links.stream().filter(link -> link != null && link.id() != null && link.type() != null).toList();
	}

	private static <T> List<ComposedReference> containedLinks(PolicyCarrier<T> carrier, Object entity) {
		return carrier.containedLinks(carrier.carriedType().cast(entity));
	}

	/** The {@code <type>} of {@code urn:ngsi-ld:<type>:<id>}; empty for null or any other shape. */
	static Optional<String> typeSegment(String id) {
		if (id == null || !id.startsWith(NGSI_LD_ID_PREFIX)) {
			return Optional.empty();
		}
		int end = id.indexOf(ID_SEPARATOR, NGSI_LD_ID_PREFIX.length());
		return end > NGSI_LD_ID_PREFIX.length() ? Optional.of(id.substring(NGSI_LD_ID_PREFIX.length(), end))
				: Optional.empty();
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

	/**
	 * The policies {@code entity} carries for {@code action}, legacy bindings only while {@code legacyBindings};
	 * {@link ResolvedPolicies#NONE} for null or ungoverned.
	 */
	public ResolvedPolicies resolve(Object entity, PolicyAction action, boolean legacyBindings) {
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
		return resolve(matching.getFirst(), entity, action, legacyBindings);
	}

	private static <T> ResolvedPolicies resolve(PolicyCarrier<T> carrier, Object entity, PolicyAction action,
			boolean legacyBindings) {
		return carrier.resolve(carrier.carriedType().cast(entity), action, legacyBindings);
	}

	/** {@code entity}'s id if it can decide the entity, else why not; never throws. */
	public ListedId idOf(Object entity) {
		if (entity == null) {
			return ListedId.unusable(NO_ENTITY);
		}
		List<PolicyCarrier<?>> matching = carriersByType.get(entity.getClass());
		if (matching.isEmpty()) {
			return ListedId.unusable(UNGOVERNED);
		}
		if (matching.size() > 1) {
			return ListedId.unusable(ambiguous(entity, matching).reason());
		}
		try {
			return idOf(matching.getFirst(), entity);
		} catch (RuntimeException e) {
			return ListedId.unusable(ID_FAILED + e);
		}
	}

	private static <T> ListedId idOf(PolicyCarrier<T> carrier, Object entity) {
		T typed = carrier.carriedType().cast(entity);
		URI id = carrier.id(typed);
		if (id == null) {
			return ListedId.unusable(NO_ID);
		}
		return carrier.hasOwnType(typed, id) ? new ListedId(id, null) : ListedId.unusable(FOREIGN_TYPE);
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

	/** A container carrier's governed class and the NGSI-LD types a scan of it lists. */
	public record ContainerType(Class<?> type, Set<String> entityTypes) {
	}

	/** A listed entity's id, or the reason it cannot decide the entity; exactly one is set. */
	public record ListedId(URI id, String unusableReason) {

		static ListedId unusable(String reason) {
			return new ListedId(null, reason);
		}
	}

	/** One carrier walk: its values, or empty with the {@code failure} standing in for them. */
	record Walked<R>(List<R> values, UnreadablePolicy failure) {
	}

	/**
	 * One entity's raw policies for every action, the ones that failed before any could be read, and its direct
	 * composition. {@code carried} may hold nulls, which scoped resolution reports as unreadable.
	 */
	record View(List<CarriedPolicy> carried, List<UnreadablePolicy> unreadable, List<ComposedReference> composedOf) {

		static final View NONE = new View(List.of(), List.of(), List.of());
	}
}
