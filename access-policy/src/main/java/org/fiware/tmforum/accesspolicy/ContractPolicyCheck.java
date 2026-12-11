package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Has the PDP decide, at action {@code use}, whether the current request may create or patch an order or quote
 * referencing the given entities: their access policies against the order or quote. Entities are read through the
 * {@code read} gate, so one the caller may not read is skipped like an unknown id instead of confirming its existence
 * with a {@code 403}; a read decision the PDP fails answers {@code 503}, as the use decision would. A policy whose
 * rules (only its {@code use}-applicable ones under {@code pdp.matches-action}) are not provably subject-only is
 * denied without asking the PDP, even under {@code fail-open}.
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
	static final String RESOURCE_SIDE_POLICY = "Access policy {} of {} is refused for use: its verdict may depend on the "
			+ "order or quote, which the caller writes. Its use rules must constrain subject attributes only.";
	private static final String NO_REQUEST = "The contract check of {} {} runs outside a request: it decides as anonymous.";
	private static final String RESOURCE_SIDE_REASON = "a use rule must constrain subject attributes only";

	private final EntityRepository delegate;
	private final PolicyEnforcingEntityRepository entityDecorator;
	private final PolicyCarriers policyCarriers;
	private final PolicyResolver policyResolver;
	private final PolicyDecider decider;
	private final PolicyResourceRenderer renderer;
	private final AccessPolicyProperties properties;
	private final AccessAuditPublisher auditPublisher;
	private final ResourceConstraintDetector detector;

	public ContractPolicyCheck(@StorageAdapter EntityRepository delegate,
			PolicyEnforcingEntityRepository entityDecorator, PolicyCarriers policyCarriers,
			PolicyResolver policyResolver, PolicyDecider decider, PolicyResourceRenderer renderer,
			AccessPolicyProperties properties, AccessAuditPublisher auditPublisher,
			ResourceConstraintDetector detector) {
		this.delegate = delegate;
		this.entityDecorator = entityDecorator;
		this.policyCarriers = policyCarriers;
		this.policyResolver = policyResolver;
		this.decider = decider;
		this.renderer = renderer;
		this.properties = properties;
		this.auditPublisher = auditPublisher;
		this.detector = detector;
	}

	/**
	 * Completes empty when every id's access policies permit the write, else errors with
	 * {@link ContractPolicyDeniedException} or {@link PolicyDecisionPointUnavailableException}, the latter also when the
	 * {@code read} decision fails. Ids not stored as {@code entityClass}, or denied to the caller at {@code read},
	 * are skipped. Callers reference-validate every id first, and a governed id is validated as local under any href,
	 * so no skipped id is written (AP-9). Call on the request thread: without a request it reads unfiltered and decides
	 * as anonymous.
	 */
	public <T> Function<Collection<URI>, Mono<Void>> contractCheckFor(Class<T> entityClass, String resourceType,
			URI resourceId, Object tmfResource) {
		if (!policyCarriers.isGoverned(entityClass)) {
			return ids -> Mono.empty();
		}
		// read on the calling thread: the request context is not propagated into the delegate's pipeline
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty()) {
			log.warn(NO_REQUEST, resourceType, resourceId);
		}
		Subject subject = request.flatMap(SubjectResolutionFilter::subjectOf).orElse(Subject.ANONYMOUS);
		// reference validation of the same request has usually cached the read decision; a miss costs a PDP call.
		// A failing one answers 503 instead of skipping, so a decision expiring between validation and this check
		// cannot leave the offering unchecked.
		Function<URI, Mono<T>> read = request.<Function<URI, Mono<T>>>map(
				r -> id -> entityDecorator.gatedOrUnavailable(r, id, entityClass))
				.orElse(id -> delegate.get(id, entityClass));
		// one render per write, shared by every offering's decision, and none when no policy is carried
		Supplier<ValidationRequest.Resource> resource = new RenderOnce(() -> new ValidationRequest.Resource(
				resourceType, resourceId.toString(), renderer.renderTmf(tmfResource)));
		return ids -> Mono.defer(() -> {
			Set<URI> distinct = withinLimit(entityClass, ids);
			// sequential, so the first denial ends the check before another PDP call
			return Flux.fromIterable(distinct)
					.concatMap(id -> read.apply(id)
							.flatMap(entity -> decider.decideOn(
									policyResolver.resolve(entity, id, PolicyAction.USE)
											.map(resolved -> subjectSideOnly(resolved, id)),
									PolicyAction.USE, resource, subject))
							.doOnNext(decision -> enforce(decision, request.orElse(null), id,
									PolicyEnforcingEntityRepository.resourceType(id, entityClass), resourceType, resourceId,
									subject)))
					.then();
		});
	}

	/**
	 * Throws {@link ContractOfferingLimitExceededException} when {@code ids} name more than {@code max-contract-offerings}
	 * distinct {@code entityClass} ids. Synchronous and on the body alone, so callers run it before any read.
	 */
	public void refuseExcessOfferings(Class<?> entityClass, Collection<URI> ids) {
		if (policyCarriers.isGoverned(entityClass)) {
			withinLimit(entityClass, ids);
		}
	}

	private Set<URI> withinLimit(Class<?> entityClass, Collection<URI> ids) {
		// an id of another type is never stored as entityClass, and reading it could fail rather than come back empty
		Set<URI> distinct = ids.stream().filter(Objects::nonNull)
				.filter(id -> policyCarriers.isIdOf(entityClass, id.toString()))
				.collect(Collectors.toCollection(LinkedHashSet::new));
		if (distinct.size() > properties.getMaxContractOfferings()) {
			throw new ContractOfferingLimitExceededException(distinct.size(), properties.getMaxContractOfferings());
		}
		return distinct;
	}

	/**
	 * Refuses, fail-closed, every policy whose {@code use} verdict may depend on the resource: here that is the caller's
	 * own order or quote, so such a policy (an owner clause, an item constraint, an odrl:target) is one the caller can
	 * satisfy. Only {@code use}-applicable rules are checked when {@code pdp.matches-action} is set, else every rule.
	 */
	private ResolvedPolicies subjectSideOnly(ResolvedPolicies resolved, URI id) {
		Map<String, ResolvedPolicy> subjectSide = new LinkedHashMap<>();
		List<UnreadablePolicy> refused = new ArrayList<>();
		resolved.policies().forEach((digest, policy) -> {
			// without a PDP known to match on action, a read rule could be satisfied by the caller-written resource
			boolean resourceSide = properties.getPdp().isMatchesAction()
					? detector.constrainsResourceFor(policy.body(), PolicyAction.USE)
					: detector.constrainsResource(policy.body());
			if (resourceSide) {
				log.warn(RESOURCE_SIDE_POLICY, policy.label(), id);
				refused.add(new UnreadablePolicy(id.toString(), policy.label(), RESOURCE_SIDE_REASON, true));
			} else {
				subjectSide.put(digest, policy);
			}
		});
		return refused.isEmpty() ? resolved
				: new ResolvedPolicies(subjectSide, resolved.unreadable(), resolved.containerHeldOnly())
						.withUnreadable(refused);
	}

	/** Audits the decision before enforcing it, so a refused write still leaves its record. */
	private void enforce(AccessDecision decision, @Nullable HttpRequest<?> request, URI id, String offeringType,
			String resourceType, URI resourceId, Subject subject) {
		// one read for the record and the observe line, so a toggle in between cannot drop both or log both
		boolean audited = auditPublisher.isEnabled();
		if (audited) {
			auditPublisher.publish(AccessAuditRecord.decision(decision, PolicyAction.USE, offeringType,
					id, subject, request, resourceType, resourceId));
		}
		if (decision.permitted()) {
			return;
		}
		if (decision.source() == AccessDecision.Source.ENTITY_UNRENDERABLE) {
			log.warn(UNRENDERABLE_RESOURCE, id, resourceType, resourceId, decision.reason());
		}
		// read per call, never cached, so the mode can change at runtime
		if (properties.getMode() == Mode.OBSERVE) {
			if (audited) {
				return;
			}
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
