package org.fiware.tmforum.product;

import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.validation.ReferencedEntity;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The product offerings that order or quote items reference, and the ones a write of them must have contract-checked.
 * Items name an offering directly or inline on the product, nested items included; the inline one is not
 * reference-checked, so the contract check must see it.
 */
public record OfferingReferences<I>(Function<I, ? extends ReferencedEntity> offering,
		Function<I, ProductRefOrValue> product, Function<I, List<I>> children) {

	/** The offering ids of the items and their nested items, in item order; empty for null items. */
	public List<URI> offeringIds(List<I> items) {
		List<URI> offeringIds = new ArrayList<>();
		Optional.ofNullable(items).orElse(List.of()).forEach(item -> {
			Optional.ofNullable(offering.apply(item)).map(ReferencedEntity::getEntityId).ifPresent(offeringIds::add);
			Optional.ofNullable(product.apply(item)).map(ProductRefOrValue::getProductOffering)
					.map(ProductOfferingRef::getEntityId).ifPresent(offeringIds::add);
			offeringIds.addAll(offeringIds(children.apply(item)));
		});
		return offeringIds;
	}

	/**
	 * The offerings a patch must have decided. An offering already stored was decided when it was added, so deciding
	 * it again for whoever patches would lock e.g. the provider out; but a patch that changes the related parties
	 * repoints the order or quote, so every offering it ends up with is decided. Null patch fields are unchanged.
	 */
	public List<URI> offeringIdsToDecide(List<I> patchItems, List<RelatedParty> patchParties, List<I> storedItems,
			List<RelatedParty> storedParties) {
		List<URI> stored = offeringIds(storedItems);
		List<URI> resulting = patchItems == null ? stored : offeringIds(patchItems);
		if (patchParties != null && !partyRoles(patchParties).equals(partyRoles(storedParties))) {
			return resulting;
		}
		Set<URI> present = new HashSet<>(stored);
		return resulting.stream().filter(id -> !present.contains(id)).toList();
	}

	private static Set<PartyRole> partyRoles(List<RelatedParty> parties) {
		return Optional.ofNullable(parties).orElse(List.of()).stream().filter(Objects::nonNull)
				.map(party -> new PartyRole(party.getId(), party.getRole())).collect(Collectors.toSet());
	}

	private record PartyRole(URI id, String role) {
	}
}
