package org.fiware.tmforum.product;

import org.fiware.tmforum.accesspolicy.ContractPolicyCheck;
import org.fiware.tmforum.common.validation.ReferencedEntity;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The contract-policy wiring an order or quote write shares; without access policies it validates nothing extra and
 * permits every offering. Prepare it on the request thread, where the check reads the subject.
 */
public final class OfferingContractCheck {

	private static final OfferingContractCheck DISABLED = new OfferingContractCheck(ids -> Mono.empty(), false);

	private final Function<Collection<URI>, Mono<Void>> check;
	private final boolean enabled;

	private OfferingContractCheck(Function<Collection<URI>, Mono<Void>> check, boolean enabled) {
		this.check = check;
		this.enabled = enabled;
	}

	/**
	 * Throws {@code ContractOfferingLimitExceededException} when {@code bodyOfferingIds} name too many offerings, so
	 * an oversized body answers {@code 400} before any read.
	 */
	public static OfferingContractCheck prepare(Optional<ContractPolicyCheck> contractPolicyCheck,
			String resourceType, URI resourceId, Object tmfResource, Collection<URI> bodyOfferingIds) {
		return contractPolicyCheck.map(policyCheck -> {
			policyCheck.refuseExcessOfferings(ProductOffering.class, bodyOfferingIds);
			return new OfferingContractCheck(
					policyCheck.contractCheckFor(ProductOffering.class, resourceType, resourceId, tmfResource), true);
		}).orElse(DISABLED);
	}

	/**
	 * Errors with {@code 403} on a denial. Chain it outside a controller's checking mono, whose {@code onErrorMap}
	 * would turn that into a {@code 400}.
	 */
	public Mono<Void> check(Collection<URI> offeringIds) {
		return check.apply(offeringIds);
	}

	/**
	 * {@code offerings} with access policies, else none. The check skips an offering the caller may not see:
	 * unvalidated, a hidden one would skip it too, where validated it answers {@code 400} like an unknown id (AP-9).
	 */
	public List<ReferencedEntity> offeringsToValidate(List<ReferencedEntity> offerings) {
		return enabled ? offerings : List.of();
	}
}
