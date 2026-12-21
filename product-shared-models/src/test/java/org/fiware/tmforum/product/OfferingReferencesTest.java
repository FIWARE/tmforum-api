package org.fiware.tmforum.product;

import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.validation.ReferencedEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OfferingReferencesTest {

	private static final String OFFERING_PREFIX = "urn:ngsi-ld:product-offering:";
	private static final URI STORED = URI.create(OFFERING_PREFIX + "stored");
	private static final URI ADDED = URI.create(OFFERING_PREFIX + "added");
	private static final URI INLINE = URI.create(OFFERING_PREFIX + "inline");
	private static final URI NESTED = URI.create(OFFERING_PREFIX + "nested");
	private static final String CUSTOMER = "urn:ngsi-ld:organization:customer";
	private static final String OTHER_CUSTOMER = "urn:ngsi-ld:organization:other";
	private static final String CUSTOMER_ROLE = "customer";
	private static final String SELLER_ROLE = "seller";

	private static final OfferingReferences<QuoteItem> OFFERINGS = new OfferingReferences<>(
			QuoteItem::getProductOffering, QuoteItem::getProduct, QuoteItem::getQuoteItem);

	private static QuoteItem item(URI offeringId) {
		QuoteItem item = new QuoteItem();
		item.setProductOffering(new ProductOfferingRef(offeringId.toString()));
		return item;
	}

	private static QuoteItem inlineItem(URI offeringId, QuoteItem... children) {
		ProductRefOrValue product = new ProductRefOrValue();
		product.setProductOffering(new ProductOfferingRef(offeringId.toString()));
		QuoteItem item = new QuoteItem();
		item.setProduct(product);
		item.setQuoteItem(List.of(children));
		return item;
	}

	private static List<RelatedParty> parties(String id, String role) {
		RelatedParty party = new RelatedParty(id);
		party.setRole(role);
		return List.of(party);
	}

	@Test
	void collectsDirectInlineAndNestedOfferings() {
		assertEquals(List.of(STORED, INLINE, NESTED),
				OFFERINGS.offeringIds(List.of(item(STORED), inlineItem(INLINE, item(NESTED)))));
	}

	@Test
	void validatesOnlyTheInlineOfferingsOfACreate() {
		assertEquals(List.of(INLINE, NESTED), ids(OFFERINGS.offeringsToValidate(
				List.of(item(STORED), inlineItem(INLINE, inlineItem(NESTED))))));
	}

	static Stream<Arguments> patchesToValidate() {
		return Stream.of(
				Arguments.of("items replaced", List.of(item(ADDED), inlineItem(INLINE)), null, List.of(INLINE)),
				Arguments.of("items replaced, customer repointed", List.of(inlineItem(INLINE)),
						parties(OTHER_CUSTOMER, CUSTOMER_ROLE), List.of(INLINE)),
				Arguments.of("customer repointed, items untouched", null, parties(OTHER_CUSTOMER, CUSTOMER_ROLE),
						List.of(STORED, NESTED)),
				Arguments.of("nothing repointed", null, parties(CUSTOMER, CUSTOMER_ROLE), List.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("patchesToValidate")
	void validatesWhatThePatchDecidesAndItsItemsDoNotCheck(String name, List<QuoteItem> patchItems,
			List<RelatedParty> patchParties, List<URI> expected) {
		assertEquals(expected, ids(OFFERINGS.offeringsToValidate(patchItems, patchParties,
				List.of(item(STORED), inlineItem(NESTED)), parties(CUSTOMER, CUSTOMER_ROLE))));
	}

	private static List<URI> ids(List<ReferencedEntity> offerings) {
		return offerings.stream().map(ReferencedEntity::getEntityId).toList();
	}

	static Stream<Arguments> patches() {
		return Stream.of(
				Arguments.of("items unchanged", List.of(item(STORED)), null, List.of()),
				Arguments.of("an item added", List.of(item(STORED), item(ADDED)), null, List.of(ADDED)),
				Arguments.of("same parties resent", List.of(item(STORED), item(ADDED)),
						parties(CUSTOMER, CUSTOMER_ROLE), List.of(ADDED)),
				Arguments.of("customer repointed, items untouched", null, parties(OTHER_CUSTOMER, CUSTOMER_ROLE),
						List.of(STORED)),
				Arguments.of("customer's role changed", null, parties(CUSTOMER, SELLER_ROLE), List.of(STORED)),
				Arguments.of("parties cleared", null, List.of(), List.of(STORED)),
				Arguments.of("customer repointed, items replaced", List.of(item(ADDED)),
						parties(OTHER_CUSTOMER, CUSTOMER_ROLE), List.of(ADDED)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("patches")
	void decidesTheAddedOfferingsOrAllOfThemWhenThePartiesChange(String name, List<QuoteItem> patchItems,
			List<RelatedParty> patchParties, List<URI> expected) {
		assertEquals(expected, OFFERINGS.offeringIdsToDecide(patchItems, patchParties, List.of(item(STORED)),
				parties(CUSTOMER, CUSTOMER_ROLE)));
	}
}
