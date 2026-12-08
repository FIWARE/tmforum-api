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
 * Items name an offering directly or inline on the product, nested items included. The items' own reference check
 * covers only the direct one, so with access policies the rest is validated through {@code offeringsToValidate}.
 */
public record OfferingReferences<I>(Function<I, ? extends ReferencedEntity> offering,
		Function<I, ProductRefOrValue> product, Function<I, List<I>> children) {

	/** The offering ids of the items and their nested items, in item order; empty for null items. */
	public List<URI> offeringIds(List<I> items) {
		return offerings(items, true).stream().map(ReferencedEntity::getEntityId).toList();
	}

	/**
	 * The offerings a create decides that its items' reference check does not cover: the inline ones. Validating them
	 * first makes a hidden one answer like an unknown id instead of skipping the contract check.
	 */
	public List<ReferencedEntity> offeringsToValidate(List<I> items) {
		return offerings(items, false);
	}

	/**
	 * As {@link #offeringsToValidate(List)} for a patch: a patch that repoints the order or quote without replacing its
	 * items has every stored offering decided, so all of them are validated.
	 */
	public List<ReferencedEntity> offeringsToValidate(List<I> patchItems, List<RelatedParty> patchParties,
			List<I> storedItems, List<RelatedParty> storedParties) {
		if (patchItems != null) {
			return offeringsToValidate(patchItems);
		}
		return repoints(patchParties, storedParties) ? offerings(storedItems, true) : List.of();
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
		if (repoints(patchParties, storedParties)) {
			return resulting;
		}
		Set<URI> present = new HashSet<>(stored);
		return resulting.stream().filter(id -> !present.contains(id)).toList();
	}

	// item order, nested items included; references without an id are left out
	private List<ReferencedEntity> offerings(List<I> items, boolean withDirect) {
		List<ReferencedEntity> offerings = new ArrayList<>();
		Optional.ofNullable(items).orElse(List.of()).forEach(item -> {
			if (withDirect) {
				Optional.ofNullable(offering.apply(item)).filter(ref -> ref.getEntityId() != null)
						.ifPresent(offerings::add);
			}
			Optional.ofNullable(product.apply(item)).map(ProductRefOrValue::getProductOffering)
					.filter(ref -> ref.getEntityId() != null).ifPresent(offerings::add);
			offerings.addAll(offerings(children.apply(item), withDirect));
		});
		return offerings;
	}

	private static boolean repoints(List<RelatedParty> patchParties, List<RelatedParty> storedParties) {
		return patchParties != null && !partyRoles(patchParties).equals(partyRoles(storedParties));
	}

	private static Set<PartyRole> partyRoles(List<RelatedParty> parties) {
		return Optional.ofNullable(parties).orElse(List.of()).stream().filter(Objects::nonNull)
				.map(party -> new PartyRole(party.getId(), party.getRole())).collect(Collectors.toSet());
	}

	private record PartyRole(URI id, String role) {
	}
}
