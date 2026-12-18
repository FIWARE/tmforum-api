package org.fiware.tmforum.product;

import org.fiware.tmforum.common.validation.ReferencedEntity;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests {@link OfferingContractCheck} without access policies; the enabled path is covered by the order and quote ITs. */
class OfferingContractCheckTest {

	private static final URI OFFERING_ID = URI.create("urn:ngsi-ld:product-offering:1");
	private static final URI RESOURCE_ID = URI.create("urn:ngsi-ld:quote:1");
	private static final String RESOURCE_TYPE = "quote";

	@Test
	void withoutAccessPoliciesNothingIsValidatedOrChecked() {
		OfferingContractCheck check = OfferingContractCheck.prepare(Optional.empty(), RESOURCE_TYPE, RESOURCE_ID,
				new Object(), List.of(OFFERING_ID));
		List<ReferencedEntity> offerings = List.of(new ProductOfferingRef(OFFERING_ID.toString()));

		assertEquals(List.of(), check.offeringsToValidate(offerings));
		assertDoesNotThrow(() -> check.check(List.of(OFFERING_ID)).block());
	}
}
