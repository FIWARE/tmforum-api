package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves an entity's policies together with those of the entities it is composed of (AP-11), as one union keyed by
 * {@code odrl:uid}: one uid carrying different bodies in two places is unreadable and logged as an error. The walk
 * reads the undecorated adapter, so a composed entity the caller may not see still passes its restriction on; each
 * composed node comes from {@link CompositionCache} when it holds one.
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
	static final String TOO_DEEP = "composition deeper than " + MAX_COMPOSITION_DEPTH + " levels";
	static final String COMPOSED_UNREADABLE = "composed entity unreadable: ";
	static final String RESOLUTION_FAILED = "composition walk failed: ";
	// uid and locations only, never the policy body
	static final String UID_COLLISION = "Different policies share odrl:uid {} at {}; the entity fails closed";
	static final String MISSING_COMPOSED = "Entity {} is composed of {}, which does not exist; it adds no policy";

	private final EntityRepository delegate;
	private final PolicyCarriers policyCarriers;
	private final CompositionCache compositionCache;

	public PolicyResolver(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers,
			CompositionCache compositionCache) {
		this.delegate = delegate;
		this.policyCarriers = policyCarriers;
		this.compositionCache = compositionCache;
	}

	/** The undecorated adapter, exposed so the wiring can be asserted on a running context. */
	EntityRepository getDelegate() {
		return delegate;
	}

	/**
	 * The union of {@code entity}'s own and its composed entities' policies at {@code scope}. Never errors and never
	 * completes empty: a failure comes back unreadable; {@link ResolvedPolicies#NONE} for null or ungoverned.
	 */
	public Mono<ResolvedPolicies> resolve(Object entity, URI id, PolicyScope scope) {
		if (entity == null || !policyCarriers.isGoverned(entity.getClass())) {
			return Mono.just(ResolvedPolicies.NONE);
		}
		return Mono.defer(() -> {
			Walk walk = new Walk(id.toString());
			PolicyCarriers.View root = policyCarriers.view(entity);
			walk.carried.addAll(root.carried());
			walk.unreadable.addAll(root.unreadable());
			return walk(walk, walk.rootId, root.composedOf(), 1).then(Mono.fromSupplier(() -> union(walk, scope)));
		}).onErrorResume(e -> Mono.just(ResolvedPolicies.unreadable(
				new UnreadablePolicy(String.valueOf(id), null, RESOLUTION_FAILED + e))));
	}

	// sequential (concatMap), so the walk's plain collections are never touched concurrently
	private Mono<Void> walk(Walk walk, String referringId, List<ComposedReference> references, int depth) {
		return Flux.fromIterable(references).concatMap(reference -> visit(walk, referringId, reference, depth)).then();
	}

	private Mono<Void> visit(Walk walk, String referringId, ComposedReference reference, int depth) {
		String id = reference.id();
		// a diamond's shared entity or a cycle's way back adds nothing new
		if (!policyCarriers.isGoverned(reference.type()) || walk.visited.contains(id)) {
			return Mono.empty();
		}
		String location = COMPOSED_LOCATION.formatted(referringId, COMPOSED_OF + id);
		if (depth > MAX_COMPOSITION_DEPTH) {
			walk.unreadable.add(new UnreadablePolicy(location, null, TOO_DEEP));
			return Mono.empty();
		}
		walk.visited.add(id);
		Mono<CompositionNode> read = Mono.defer(() -> delegate.get(URI.create(id), reference.type()))
				.map(entity -> CompositionNode.of(policyCarriers.view(entity)));
		return compositionCache.node(reference, read)
				.map(Optional::of)
				.defaultIfEmpty(Optional.empty())
				.onErrorResume(e -> {
					walk.unreadable.add(new UnreadablePolicy(location, null, COMPOSED_UNREADABLE + e));
					return Mono.empty();
				})
				.flatMap(found -> {
					// an empty read is a confirmed absence, and an absent entity carries no restriction
					if (found.isEmpty()) {
						log.warn(MISSING_COMPOSED, referringId, id);
						return Mono.empty();
					}
					CompositionNode node = found.get();
					node.carried().stream().map(carried -> carried == null ? null
							: new CarriedPolicy(prefixed(id, carried.location()), carried.value()))
							.forEach(walk.carried::add);
					node.unreadable().stream().map(unreadable -> new UnreadablePolicy(
									prefixed(id, unreadable.location()), unreadable.policyUid(), unreadable.reason()))
							.forEach(walk.unreadable::add);
					List<ComposedReference> children = node.composedOf().stream()
							.flatMap(child -> child.toComposed(policyCarriers).stream())
							.toList();
					return walk(walk, id, children, depth + 1);
				});
	}

	private static String prefixed(String id, String location) {
		return COMPOSED_LOCATION.formatted(id, location);
	}

	private static ResolvedPolicies union(Walk walk, PolicyScope scope) {
		ResolvedPolicies resolved = ScopedPolicyResolution.resolve(walk.carried, scope);
		resolved.unreadable().stream()
				.filter(unreadable -> ScopedPolicyResolution.CONFLICTING_UID.equals(unreadable.reason()))
				.forEach(conflict -> log.error(UID_COLLISION, conflict.policyUid(), conflict.location()));
		return resolved.withUnreadable(walk.unreadable);
	}

	/** One resolution's state: carried policies root first, then depth-first in reference order. */
	private static final class Walk {

		private final String rootId;
		private final List<CarriedPolicy> carried = new ArrayList<>();
		private final List<UnreadablePolicy> unreadable = new ArrayList<>();
		private final Set<String> visited = new HashSet<>();

		private Walk(String rootId) {
			this.rootId = rootId;
			visited.add(rootId);
		}
	}
}
