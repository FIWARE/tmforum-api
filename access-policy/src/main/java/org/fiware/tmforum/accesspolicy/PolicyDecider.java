package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.function.Supplier;

/**
 * The decision loop shared by the read gate and the contract check: one outcome per entity over its resolved
 * policies, at a given scope and action. The resource is rendered lazily, so an entity without policies costs none.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
class PolicyDecider {

	static final String ACTION_READ = "read";
	// the ODRL action of a contract.negotiation rule
	static final String ACTION_USE = "use";

	private final DecisionCache decisionCache;
	private final AccessPolicyProperties properties;

	PolicyDecider(DecisionCache decisionCache, AccessPolicyProperties properties) {
		this.decisionCache = decisionCache;
		this.properties = properties;
	}

	/** {@link #decide} once {@code policies} resolve, published on boundedElastic for the possibly blocking render. */
	Mono<AccessDecision> decideOn(Mono<ResolvedPolicies> policies, PolicyScope scope, String action,
			Supplier<ValidationRequest.Resource> resource, Subject subject) {
		return policies
				// the composition walk may complete on the adapter's I/O thread, and the render below may block
				.publishOn(Schedulers.boundedElastic())
				.flatMap(resolved -> decide(resolved, scope, action, resource, subject));
	}

	/**
	 * The default, an unrenderable resource, or the first denial, else the last permit. {@code resource} may throw
	 * {@link EntityUnrenderableException}, and is called at most once, only when a policy is carried.
	 */
	Mono<AccessDecision> decide(ResolvedPolicies resolved, PolicyScope scope, String action,
			Supplier<ValidationRequest.Resource> resource, Subject subject) {
		boolean defaultAllows = properties.getDefaultDecision() == Decision.ALLOW;
		// a container's policy may narrow but never widen the default: no container writer can expose an entity
		if (resolved.isEmpty() || (resolved.containerHeldOnly() && !defaultAllows)) {
			return Mono.just(AccessDecision.defaultDecision(defaultAllows));
		}
		ValidationRequest.Resource rendered;
		try {
			// once per entity, shared by every carried policy; synchronous and may load a @schemaLocation schema, so
			// decideOn publishes it on boundedElastic
			rendered = resource.get();
		} catch (EntityUnrenderableException e) {
			return Mono.just(AccessDecision.entityUnrenderable(e.getMessage()));
		}
		// unreadable first: they cost no PDP call and, failing closed, spare every other one
		Flux<AccessDecision> unreadable = Flux.fromIterable(resolved.unreadable())
				.map(policy -> policy.decision(properties.isFailOpen()));
		Flux<AccessDecision> carried = Flux.fromIterable(resolved.policies().entrySet())
				.concatMap(policy -> decisionCache.decide(policy.getKey(), policy.getValue(), scope.value(), action,
						rendered, subject));
		// the first denial ends the check, so no further PDP call is made
		return Flux.concat(unreadable, carried).takeUntil(decision -> !decision.permitted()).last();
	}
}
