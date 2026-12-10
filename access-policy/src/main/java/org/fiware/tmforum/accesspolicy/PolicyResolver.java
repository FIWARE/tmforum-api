package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Resolves an entity's policies together with those of the entities it is composed of (AP-11) and, at {@code read}
 * only, of the containers listing it, as one union keyed by {@code odrl:uid}: one uid carrying different bodies in two places is unreadable and
 * logged as an error. The walk reads the undecorated adapter, so a composed entity the caller may not see still passes
 * its restriction on; each composed node, and the {@link ContainerIndex}, comes from {@link CompositionCache} when it
 * holds one.
 */
@Slf4j
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyResolver {

	// every category parent hop counts, so this leaves room for a realistic category tree below an offering
	static final int MAX_COMPOSITION_DEPTH = 8;
	// a composed entity's locations name it, so a collision names both sources; the root's stay as they were
	static final String COMPOSED_LOCATION = "%s#%s";
	static final String COMPOSED_OF = "composedOf ";
	static final String CONTAINED_IN = "containedIn ";
	static final String CONTAINERS = "containers";
	static final String CONTAINERS_UNREADABLE = "containers unreadable: ";
	static final String STORED_COMPOSITION = "storedComposition";
	static final String TOO_DEEP = "composition deeper than " + MAX_COMPOSITION_DEPTH + " levels";
	static final String COMPOSED_UNREADABLE = "composed entity unreadable: ";
	static final String RESOLUTION_FAILED = "composition walk failed: ";
	static final String NO_INDEX = "the container index completed empty";
	// uid and locations only, never the policy body
	static final String UID_COLLISION = "Different policies share odrl:uid {} at {}; the entity is unreadable (denied, "
			+ "and permitted under fail-open only when every copy is its own). Give the policies at these locations "
			+ "different odrl:uid values, or make their bodies equal";
	static final String MISSING_COMPOSED = "Entity {} is composed of {}, which does not exist; it adds no policy";
	static final String OVER_LIMIT = "there are more than %d catalogs and categories together; raise "
			+ "access-policy.max-container-scan above that number (and the policy-compositions cache size and "
			+ "access-policy.index-load-timeout with it), or remove unused catalogs and categories";
	static final String NO_COUNT = "the scan of %s reported no total count at offset %d; general.countHeader is "
			+ "unset, or the broker does not send that header";
	// a container write during the scan is the usual cause, and the next attempt succeeds
	private static final String TRANSIENT_HINT = "; usually a catalog or category written during the scan, and the next "
			+ "attempt succeeds. If it repeats, the broker's count header disagrees with its pages";
	static final String COUNT_CHANGED = "the scan of %s reported %d containers on its first page and %d at offset %d"
			+ TRANSIENT_HINT;
	static final String SHORT_PAGE = "the scan of %s read %d of %d distinct containers before a short page at offset %d"
			+ TRANSIENT_HINT;
	static final String TOO_MANY = "the scan of %s read %d distinct containers, more than its total count of %d";
	static final String NO_PAGE = "the scan of %s returned no page at offset %d";
	static final String NO_CONTAINER_ID = "a scanned %s has no usable id: %s";
	private static final int FIRST_OFFSET = 0;
	// bounds the reads by id that follow a scan; the scan itself stays one page at a time
	static final int CONTAINER_READ_CONCURRENCY = 16;
	private static final String TYPE_SEPARATOR = ",";

	private final EntityRepository delegate;
	private final PolicyCarriers policyCarriers;
	private final CompositionCache compositionCache;
	private final AccessPolicyProperties properties;

	public PolicyResolver(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers,
			CompositionCache compositionCache, AccessPolicyProperties properties) {
		this.delegate = delegate;
		this.policyCarriers = policyCarriers;
		this.compositionCache = compositionCache;
		this.properties = properties;
	}

	/** The undecorated adapter, exposed so the wiring can be asserted on a running context. */
	EntityRepository getDelegate() {
		return delegate;
	}

	/**
	 * The union of {@code entity}'s own and its composed entities' policies for {@code action}; at {@code use} no
	 * container is walked, whichever link reaches it. Never errors and never completes empty: a failure comes back
	 * unreadable; {@link ResolvedPolicies#NONE} for null or ungoverned.
	 */
	public Mono<ResolvedPolicies> resolve(Object entity, URI id, PolicyAction action) {
		return resolve(entity, id, action, false);
	}

	/**
	 * {@link #resolve} for an entity a list returned, which may lack a relationship list of two or more elements
	 * ({@code KnownDeviation.MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY}): the root's policies and composition also come
	 * from its stored node, cached like a composed one, unless the storage lists complete entities.
	 */
	public Mono<ResolvedPolicies> resolveListed(Object entity, URI id, PolicyAction action) {
		return resolve(entity, id, action, true);
	}

	private Mono<ResolvedPolicies> resolve(Object entity, URI id, PolicyAction action, boolean listed) {
		if (entity == null || !policyCarriers.isGoverned(entity.getClass())) {
			return Mono.just(ResolvedPolicies.NONE);
		}
		return Mono.defer(() -> {
			PolicyCarriers.View root = policyCarriers.view(entity);
			// one index fetch per decision, a failed one included, however many of its nodes are contained; none at use,
			// which walks no container. An empty index would skip every container's policy, so it fails closed like a
			// failed one
			Mono<ContainerIndex> index = action == PolicyAction.USE ? Mono.empty()
					: compositionCache.index(Mono.defer(this::scanContainers))
							.switchIfEmpty(Mono.error(() -> new IllegalStateException(NO_INDEX)))
							.cache();
			Walk walk = new Walk(id.toString(), index, root.carried().size(), action, properties.isLegacyBindings());
			walk.carried.addAll(root.carried());
			walk.childHeld.addAll(root.carried());
			walk.unreadable.addAll(root.unreadable());
			walk.childHeldUnreadable = !root.unreadable().isEmpty();
			// a storage that lists complete entities lists nothing the stored node would add
			Mono<List<ComposedReference>> composedOf = listed && !delegate.listsCompleteEntities()
					? stored(walk, new ComposedReference(walk.rootId, entity.getClass()), root.composedOf())
					: Mono.just(root.composedOf());
			return composedOf.flatMap(references -> next(walk, walk.rootId, references, entity.getClass(), false))
					.flatMap(level -> walk(walk, level, 1))
					.then(Mono.fromSupplier(() -> union(walk)));
		}).onErrorResume(e -> Mono.just(ResolvedPolicies.unreadable(
				new UnreadablePolicy(String.valueOf(id), null, RESOLUTION_FAILED + e))));
	}

	// breadth-first, so an entity is first reached, and marked visited, at its smallest depth: a long path to it cannot
	// make it, or what it leads to, too deep; sequential (concatMap), so the walk's plain collections are never touched
	// concurrently
	private Mono<Void> walk(Walk walk, List<Step> level, int depth) {
		if (level.isEmpty()) {
			return Mono.empty();
		}
		List<Step> next = new ArrayList<>();
		return Flux.fromIterable(level)
				.concatMap(step -> visit(walk, step, depth).doOnNext(next::addAll))
				.then(Mono.defer(() -> walk(walk, next, depth + 1)));
	}

	/**
	 * The steps one level below {@code id}: its composition, then the containers listing it. {@code containerHeld}: the
	 * path to {@code id} already crossed a link a container holds.
	 */
	private Mono<List<Step>> next(Walk walk, String id, List<ComposedReference> composedOf, Class<?> type,
			boolean containerHeld) {
		return containers(walk, id, type).map(containers -> Stream.concat(
						composedOf.stream().map(reference -> new Step(id, reference, COMPOSED_OF, containerHeld)),
						containers.stream().map(container -> new Step(id, container, CONTAINED_IN, true)))
				.toList());
	}

	/** The containers listing {@code id}, whose type alone tells whether any can; reads no entity, none at use. */
	private Mono<List<ComposedReference>> containers(Walk walk, String id, Class<?> type) {
		if (walk.action == PolicyAction.USE || !policyCarriers.isContained(type)) {
			return Mono.just(List.of());
		}
		return walk.index
				.map(index -> index.containersOf(id).stream()
						.flatMap(container -> container.toComposed(policyCarriers).stream())
						.toList())
				.onErrorResume(e -> {
					// container writers can fail the index, so fail-open must not turn that into a permit
					walk.unreadable.add(new UnreadablePolicy(prefixed(id, CONTAINERS), null, CONTAINERS_UNREADABLE + e,
							true));
					return Mono.just(List.of());
				});
	}

	/** Adds {@code step}'s policies; emits the steps below it, nothing when it adds no entity. */
	private Mono<List<Step>> visit(Walk walk, Step step, int depth) {
		ComposedReference reference = step.reference();
		String id = reference.id();
		// a diamond's shared entity, a cycle's way back or a link held by both sides adds nothing new
		if (!policyCarriers.isGoverned(reference.type()) || walk.visited.contains(id)) {
			return Mono.empty();
		}
		// at use a container is left out by type, so neither its policies nor its failures count (AP-11)
		if (walk.action == PolicyAction.USE && policyCarriers.isContainerType(reference.type())) {
			return Mono.empty();
		}
		String location = COMPOSED_LOCATION.formatted(step.referringId(), step.relation() + id);
		if (depth > MAX_COMPOSITION_DEPTH) {
			// a container writer can deepen a category tree, so that depth denies even under fail-open
			walk.unreadable.add(new UnreadablePolicy(location, null, TOO_DEEP,
					CONTAINED_IN.equals(step.relation()) || policyCarriers.isContainerId(id)));
			walk.childHeldUnreadable |= !step.containerHeld();
			return Mono.empty();
		}
		walk.visited.add(id);
		return node(walk, reference)
				.map(Optional::of)
				.defaultIfEmpty(Optional.empty())
				.onErrorResume(e -> {
					walk.unreadable.add(new UnreadablePolicy(location, null, COMPOSED_UNREADABLE + e));
					walk.childHeldUnreadable |= !step.containerHeld();
					return Mono.empty();
				})
				.flatMap(found -> {
					// an empty read is a confirmed absence, and an absent entity carries no restriction
					if (found.isEmpty()) {
						log.warn(MISSING_COMPOSED, step.referringId(), id);
						return Mono.empty();
					}
					CompositionNode node = found.get();
					List<CarriedPolicy> carried = node.carried().stream().map(policy -> policy == null ? null
							: new CarriedPolicy(prefixed(id, policy.location()), policy.value(),
									policy.binding()))
							.toList();
					walk.carried.addAll(carried);
					if (!step.containerHeld()) {
						walk.childHeld.addAll(carried);
						walk.childHeldUnreadable |= !node.unreadable().isEmpty();
					}
					node.unreadable().stream().map(unreadable -> new UnreadablePolicy(
									prefixed(id, unreadable.location()), unreadable.policyUid(), unreadable.reason(),
									unreadable.failClosed()))
							.forEach(walk.unreadable::add);
					List<ComposedReference> children = node.composedOf().stream()
							.flatMap(child -> child.toComposed(policyCarriers).stream())
							.toList();
					return next(walk, id, children, reference.type(), step.containerHeld());
				});
	}

	/** {@code reference}'s node from the cache, else read by id; empty when the entity does not exist. */
	private Mono<CompositionNode> node(Walk walk, ComposedReference reference) {
		String id = reference.id();
		Mono<CompositionNode> read = Mono.defer(() -> delegate.get(URI.create(id), reference.type()))
				.map(entity -> CompositionNode.of(policyCarriers.view(entity)));
		// an index load caches every container's node, so a container waits for it rather than read itself twice; a
		// failed index is recorded where the walk asks it for containers
		Mono<Void> seeded = policyCarriers.isContainerId(id)
				? walk.index.onErrorResume(e -> Mono.empty()).then()
				: Mono.empty();
		return seeded.then(compositionCache.node(reference, read));
	}

	/**
	 * The listed root's references followed by its stored node's; the stored node's policies count as the root's own,
	 * so a property list the list dropped cannot hide the root's own policy either. Duplicates collapse. A root deleted
	 * since the list keeps the listed ones, and an unreadable node is recorded as unreadable.
	 */
	private Mono<List<ComposedReference>> stored(Walk walk, ComposedReference root, List<ComposedReference> listed) {
		return node(walk, root)
				.map(node -> {
					// nothing but the root's own policies is in the walk yet, so these still precede every inherited one
					walk.carried.addAll(node.carried());
					walk.childHeld.addAll(node.carried());
					walk.own += node.carried().size();
					walk.unreadable.addAll(node.unreadable());
					walk.childHeldUnreadable |= !node.unreadable().isEmpty();
					return Stream.concat(listed.stream(), node.composedOf().stream()
									.flatMap(child -> child.toComposed(policyCarriers).stream()))
							.toList();
				})
				.defaultIfEmpty(listed)
				.onErrorResume(e -> {
					walk.unreadable.add(new UnreadablePolicy(prefixed(root.id(), STORED_COMPOSITION), null,
							COMPOSED_UNREADABLE + e));
					walk.childHeldUnreadable = true;
					return Mono.just(listed);
				});
	}

	/**
	 * Builds the container index from an unfiltered scan of every container type: a filter on a list element does not
	 * match on every storage. The scan only yields ids; each container's links and node come from a read by id, because
	 * Orion-LD 1.9.0 leaves a list of two or more elements out of a query's entities
	 * ({@code KnownDeviation.MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY}). Fails, rather than miss a container, when a read
	 * fails or the containers exceed
	 * {@code max-container-scan} (checked on the first pages, before any further one) or a type's pages disagree with
	 * its first page's total count.
	 */
	private Mono<CompositionCache.ScannedIndex> scanContainers() {
		int window = properties.getMaxWindow();
		int limit = properties.getMaxContainerScan();
		AtomicLong counted = new AtomicLong();
		List<ListedContainer> listed = new ArrayList<>();
		return Flux.fromIterable(policyCarriers.containerTypes())
				.concatMap(type -> page(type, FIRST_OFFSET, window).map(first -> {
					int total = count(type, first, FIRST_OFFSET);
					if (counted.addAndGet(total) > limit) {
						throw new ContainerScanException(OVER_LIMIT.formatted(limit));
					}
					return new TypeScan(type, first, total);
				}))
				.collectList()
				.flatMap(scans -> Flux.fromIterable(scans)
						.concatMap(scan -> read(scan, scan.first(), FIRST_OFFSET, window, new HashSet<>(), listed))
						.then())
				.thenMany(Flux.defer(() -> Flux.fromIterable(listed))
						.flatMapSequential(this::linksOf, CONTAINER_READ_CONCURRENCY))
				.collectList()
				.map(PolicyResolver::index);
	}

	// sequential per page, so the plain collections are never touched concurrently
	private Mono<Void> read(TypeScan scan, PagedResult<?> page, int offset, int window, Set<String> ids,
			List<ListedContainer> listed) {
		int total = scan.total();
		int count = count(scan.type(), page, offset);
		if (count != total) {
			throw new ContainerScanException(COUNT_CHANGED.formatted(name(scan.type()), total, count, offset));
		}
		for (Object item : page.items()) {
			PolicyCarriers.ListedId listedId = policyCarriers.idOf(item);
			if (listedId.id() == null) {
				throw new ContainerScanException(NO_CONTAINER_ID.formatted(name(scan.type()),
						listedId.unusableReason()));
			}
			if (ids.add(listedId.id().toString())) {
				listed.add(new ListedContainer(listedId.id(), scan.type().type()));
			}
		}
		if (ids.size() > total) {
			throw new ContainerScanException(TOO_MANY.formatted(name(scan.type()), ids.size(), total));
		}
		if (ids.size() == total) {
			return Mono.empty();
		}
		if (page.items().size() < window) {
			throw new ContainerScanException(SHORT_PAGE.formatted(name(scan.type()), ids.size(), total, offset));
		}
		int next = offset + window;
		return page(scan.type(), next, window)
				.flatMap(nextPage -> read(scan, nextPage, next, window, ids, listed));
	}

	// a container deleted since the scan lists nothing any more, so it adds no link
	private Mono<ContainerLinks> linksOf(ListedContainer container) {
		return delegate.get(container.id(), container.type())
				.map(entity -> new ContainerLinks(
						new CompositionNode.Reference(container.id().toString(), container.type().getName()),
						policyCarriers.containedLinks(entity), CompositionNode.of(policyCarriers.view(entity))));
	}

	private static CompositionCache.ScannedIndex index(List<ContainerLinks> containers) {
		Map<String, List<CompositionNode.Reference>> containersByChild = new HashMap<>();
		Map<String, CompositionNode> nodes = new HashMap<>();
		for (ContainerLinks container : containers) {
			nodes.put(container.container().id(), container.node());
			for (ComposedReference link : container.links()) {
				List<CompositionNode.Reference> listing = containersByChild.computeIfAbsent(link.id(),
						child -> new ArrayList<>());
				if (!listing.contains(container.container())) {
					listing.add(container.container());
				}
			}
		}
		return new CompositionCache.ScannedIndex(
				new ContainerIndex(UUID.randomUUID().toString(), Map.copyOf(containersByChild)), Map.copyOf(nodes));
	}

	private Mono<PagedResult<?>> page(PolicyCarriers.ContainerType type, int offset, int window) {
		return Mono.defer(() -> delegate.findEntities(offset, window, type.type(), null, null,
						String.join(TYPE_SEPARATOR, new TreeSet<>(type.entityTypes()))))
				.<PagedResult<?>>map(page -> page)
				.switchIfEmpty(Mono.error(() -> new ContainerScanException(NO_PAGE.formatted(name(type), offset))));
	}

	private static int count(PolicyCarriers.ContainerType type, PagedResult<?> page, int offset) {
		Integer count = page.totalCount();
		if (count == null) {
			throw new ContainerScanException(NO_COUNT.formatted(name(type), offset));
		}
		return count;
	}

	private static String name(PolicyCarriers.ContainerType type) {
		return type.type().getSimpleName() + type.entityTypes();
	}

	private static String prefixed(String id, String location) {
		return COMPOSED_LOCATION.formatted(id, location);
	}

	private static ResolvedPolicies union(Walk walk) {
		ResolvedPolicies resolved = ScopedPolicyResolution.resolve(walk.carried, walk.own, walk.action,
				walk.legacyBindings);
		resolved.unreadable().stream()
				.filter(unreadable -> ScopedPolicyResolution.CONFLICTING_UID.equals(unreadable.reason()))
				.forEach(conflict -> log.error(UID_COLLISION, conflict.policyUid(), conflict.location()));
		resolved = resolved.withUnreadable(walk.unreadable);
		return isContainerHeldOnly(walk, resolved) ? resolved.asContainerHeldOnly() : resolved;
	}

	// a container write must not lift a deny default: nothing the entity's side holds may apply at this action; at use
	// no container was walked, so nothing is container-held
	private static boolean isContainerHeldOnly(Walk walk, ResolvedPolicies resolved) {
		return walk.action == PolicyAction.READ && !resolved.isEmpty() && !walk.childHeldUnreadable
				&& walk.childHeld.size() < walk.carried.size()
				&& ScopedPolicyResolution.resolve(walk.childHeld, walk.action, walk.legacyBindings).isEmpty();
	}

	/**
	 * One resolution's state: carried policies root first (the first {@code own}), then breadth-first, each node's
	 * composition before its containers. {@code index} is fetched at most once, never at use. {@code childHeld} and
	 * {@code childHeldUnreadable} cover what was reached without crossing a link a container holds.
	 */
	private static final class Walk {

		private final String rootId;
		private final Mono<ContainerIndex> index;
		private final List<CarriedPolicy> carried = new ArrayList<>();
		private final List<CarriedPolicy> childHeld = new ArrayList<>();
		private final List<UnreadablePolicy> unreadable = new ArrayList<>();
		private final Set<String> visited = new HashSet<>();
		private final PolicyAction action;
		private final boolean legacyBindings;
		private int own;
		private boolean childHeldUnreadable;

		private Walk(String rootId, Mono<ContainerIndex> index, int own, PolicyAction action, boolean legacyBindings) {
			this.rootId = rootId;
			this.index = index;
			this.own = own;
			this.action = action;
			this.legacyBindings = legacyBindings;
			visited.add(rootId);
		}
	}

	/**
	 * A link still to follow: {@code reference}, reached from {@code referringId} through {@code relation};
	 * {@code containerHeld} once the path crossed a link a container holds.
	 */
	private record Step(String referringId, ComposedReference reference, String relation, boolean containerHeld) {
	}

	/** A container type's first page and the total count every further page must repeat. */
	private record TypeScan(PolicyCarriers.ContainerType type, PagedResult<?> first, int total) {
	}

	/** A container the scan listed, still to be read for its links. */
	private record ListedContainer(URI id, Class<?> type) {
	}

	/** A container read by id, the links it holds and its node. */
	private record ContainerLinks(CompositionNode.Reference container, List<ComposedReference> links,
			CompositionNode node) {
	}

	/** A container scan that cannot vouch for having read every container. */
	private static final class ContainerScanException extends IllegalStateException {

		private ContainerScanException(String message) {
			super(message);
		}
	}
}
