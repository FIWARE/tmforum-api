package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Has the PDP decide, at scope {@code contract.negotiation} and action {@code use}, whether the current request may
 * create or patch an order or quote referencing the given entities: their contract policies against the order or quote.
 * Entities are read from the adapter, so one hidden at {@code catalog} is still decided.
 */
@Slf4j
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ContractPolicyCheck {

	private static final String ANONYMOUS_IDENTITY = "anonymous";
	// never claims, token, PDP reason or the rendered resource: they may hold PII and credentials
	static final String OBSERVED_CONTRACT_DENIAL = "Observe mode admits a write enforce would refuse: resource {} {}, "
			+ "offering {}, subject {}, source {}, policy {}";
	private static final String NO_POLICY_UID = "none";
	static final String UNRENDERABLE_RESOURCE = "The contract check of {} denies {} {}: it cannot be rendered for the "
			+ "PDP ({}).";

	private final EntityRepository delegate;
	private final PolicyCarriers policyCarriers;
	private final PolicyResolver policyResolver;
	private final PolicyDecider decider;
	private final PolicyResourceRenderer renderer;
	private final AccessPolicyProperties properties;

	public ContractPolicyCheck(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers,
			PolicyResolver policyResolver, PolicyDecider decider, PolicyResourceRenderer renderer,
			AccessPolicyProperties properties) {
		this.delegate = delegate;
		this.policyCarriers = policyCarriers;
		this.policyResolver = policyResolver;
		this.decider = decider;
		this.renderer = renderer;
		this.properties = properties;
	}

	/**
	 * Completes empty when every contract policy of the {@code ids} permits {@code tmfResource}, the VO being written as
	 * {@code resourceType} {@code resourceId}. Errors with {@link ContractPolicyDeniedException} at the first denial, or
	 * {@link PolicyDecisionPointUnavailableException} for a PDP without verdict in {@code enforce}. An id that is not
	 * stored is skipped. Outside a request, or for an ungoverned {@code entityClass}, nothing is checked.
	 */
	public <T> Mono<Void> requireContractable(Collection<URI> ids, Class<T> entityClass, String resourceType,
			URI resourceId, Object tmfResource) {
		// read on the calling thread: the request context is not propagated into the delegate's pipeline
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty() || !policyCarriers.isGoverned(entityClass)) {
			return Mono.empty();
		}
		Subject subject = SubjectResolutionFilter.subjectOf(request.get()).orElse(Subject.ANONYMOUS);
		return Mono.defer(() -> {
			Set<URI> distinct = ids.stream().filter(Objects::nonNull)
					.collect(Collectors.toCollection(LinkedHashSet::new));
			// one render per call, shared by every offering's decision, and none when no contract policy is carried
			Supplier<ValidationRequest.Resource> resource = new RenderOnce(() -> new ValidationRequest.Resource(
					resourceType, resourceId.toString(), renderer.renderTmf(tmfResource)));
			// sequential, so the first denial ends the check before another PDP call
			return Flux.fromIterable(distinct)
					.concatMap(id -> delegate.get(id, entityClass)
							.flatMap(entity -> decider.decideOn(
									policyResolver.resolve(entity, id, PolicyScope.CONTRACT_NEGOTIATION),
									PolicyScope.CONTRACT_NEGOTIATION, PolicyDecider.ACTION_USE, resource, subject))
							.doOnNext(decision -> enforce(decision, id, resourceType, resourceId, subject)))
					.then();
		});
	}

	private void enforce(AccessDecision decision, URI id, String resourceType, URI resourceId, Subject subject) {
		if (decision.permitted()) {
			return;
		}
		if (decision.source() == AccessDecision.Source.ENTITY_UNRENDERABLE) {
			log.warn(UNRENDERABLE_RESOURCE, id, resourceType, resourceId, decision.reason());
		}
		// read per call, never cached, so the mode can change at runtime
		if (properties.getMode() == Mode.OBSERVE) {
			log.info(OBSERVED_CONTRACT_DENIAL, resourceType, resourceId, id,
					subject.isAnonymous() ? ANONYMOUS_IDENTITY : subject.identity(), decision.source(),
					Objects.toString(decision.policyUid(), NO_POLICY_UID));
			return;
		}
		if (decision.source() == AccessDecision.Source.PDP_FAILURE) {
			throw new PolicyDecisionPointUnavailableException(decision.policyUid(), decision.reason());
		}
		throw new ContractPolicyDeniedException(id, decision.policyUid(), decision.source());
	}

	/** Renders on first use and replays the result, or its failure, afterwards. */
	private static final class RenderOnce implements Supplier<ValidationRequest.Resource> {

		private final Supplier<ValidationRequest.Resource> render;
		private ValidationRequest.Resource rendered;
		private EntityUnrenderableException failure;

		private RenderOnce(Supplier<ValidationRequest.Resource> render) {
			this.render = render;
		}

		@Override
		public synchronized ValidationRequest.Resource get() {
			if (rendered == null && failure == null) {
				try {
					rendered = render.get();
				} catch (EntityUnrenderableException e) {
					failure = e;
				}
			}
			if (failure != null) {
				throw failure;
			}
			return rendered;
		}
	}
}
