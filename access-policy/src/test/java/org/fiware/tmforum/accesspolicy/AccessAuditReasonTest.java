package org.fiware.tmforum.accesspolicy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class AccessAuditReasonTest {

	@DisplayName("Every decision source maps to an audit reason.")
	@ParameterizedTest
	@EnumSource(AccessDecision.Source.class)
	void everySourceMaps(AccessDecision.Source source) {
		assertNotNull(AccessAuditReason.of(source), String.format("%s must map to a reason.", source));
	}

	@DisplayName("No two decision sources share an audit reason.")
	@Test
	void mappingIsInjective() {
		long distinct = Arrays.stream(AccessDecision.Source.values()).map(AccessAuditReason::of).distinct().count();
		assertEquals(AccessDecision.Source.values().length, distinct, "Each source needs its own reason.");
	}
}
