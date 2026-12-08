package org.fiware.tmforum.service.policyview;

import org.fiware.tmforum.common.test.PolicyViewCoverage;
import org.fiware.tmforum.service.ServiceSpecificationPolicyCarrier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every carrier in this module needs a view here, or each module holding the carrier would deny its type. */
class PolicyViewCoverageTest {

	@Test
	void everyCarriedTypeHasAView() {
		assertEquals(List.of(), PolicyViewCoverage.unviewedCarriedTypes(ServiceSpecificationPolicyCarrier.class));
	}

	@Test
	void everyCarriedTypeIsListedAsGoverned() {
		assertEquals(Set.of(), PolicyViewCoverage.entityTypesMissingFromAll(ServiceSpecificationPolicyCarrier.class));
	}
}
