package org.fiware.tmforum.productcatalog.storage;

import org.fiware.tmforum.storage.contract.KnownDeviation;
import org.fiware.tmforum.storage.postgresql.PostgresStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.fiware.tmforum.storage.contract.KnownDeviation.ANCHORED_REGEX_NEVER_MATCHES;
import static org.fiware.tmforum.storage.contract.KnownDeviation.EMPTIED_EXTENSION_LIST_READS_BACK_EXPANDED;
import static org.fiware.tmforum.storage.contract.KnownDeviation.EMPTIED_LIST_BREAKS_READS;
import static org.fiware.tmforum.storage.contract.KnownDeviation.EXTENSION_OVERRIDES_DECLARED_PROPERTY;
import static org.fiware.tmforum.storage.contract.KnownDeviation.MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY;
import static org.fiware.tmforum.storage.contract.KnownDeviation.MULTI_ELEMENT_LIST_NEVER_MATCHES;
import static org.fiware.tmforum.storage.contract.KnownDeviation.NUMBER_AND_BOOLEAN_FILTER_FAILS;
import static org.fiware.tmforum.storage.contract.KnownDeviation.REFERENCE_LIST_UPDATE_MERGES;
import static org.fiware.tmforum.storage.contract.KnownDeviation.REGEX_HOLDING_QUERY_SYNTAX_IS_REJECTED;
import static org.fiware.tmforum.storage.contract.KnownDeviation.SEPARATOR_IN_LITERAL_NEVER_MATCHES;
import static org.fiware.tmforum.storage.contract.KnownDeviation.SEVERAL_IDS_WITH_SEVERAL_TYPES_FAIL;
import static org.fiware.tmforum.storage.contract.KnownDeviation.SORT_IS_IGNORED;
import static org.fiware.tmforum.storage.contract.KnownDeviation.STRING_COMPARISON_IS_LINGUISTIC;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StorageContractDeviationsTest {

	private static final String CACHE_ENVIRONMENT = "in-memory";
	private static final String ORION_LD_ENVIRONMENT = "orion-ld";
	private static final String SCORPIO_ENVIRONMENT = "scorpio";

	private static final Set<KnownDeviation> NGSI_LD = EnumSet.of(EXTENSION_OVERRIDES_DECLARED_PROPERTY,
			SORT_IS_IGNORED, REGEX_HOLDING_QUERY_SYNTAX_IS_REJECTED);
	private static final Set<KnownDeviation> ORION_LD_REPLACE = union(NGSI_LD,
			EnumSet.of(SEVERAL_IDS_WITH_SEVERAL_TYPES_FAIL, MULTI_ELEMENT_LIST_NEVER_MATCHES,
					MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY));
	private static final Set<KnownDeviation> ORION_LD_APPEND = union(ORION_LD_REPLACE,
			EnumSet.of(EMPTIED_LIST_BREAKS_READS, REFERENCE_LIST_UPDATE_MERGES,
					EMPTIED_EXTENSION_LIST_READS_BACK_EXPANDED));
	private static final Set<KnownDeviation> SCORPIO = union(NGSI_LD,
			EnumSet.of(SEPARATOR_IN_LITERAL_NEVER_MATCHES, ANCHORED_REGEX_NEVER_MATCHES,
					STRING_COMPARISON_IS_LINGUISTIC, NUMBER_AND_BOOLEAN_FILTER_FAILS));

	private static Set<KnownDeviation> union(Set<KnownDeviation> base, Set<KnownDeviation> extra) {
		Set<KnownDeviation> union = EnumSet.copyOf(base);
		union.addAll(extra);
		return union;
	}

	static Stream<Arguments> deviationsPerStorage() {
		return Stream.of(
				Arguments.of(List.of(CACHE_ENVIRONMENT, PostgresStorage.ENVIRONMENT), false,
						EnumSet.noneOf(KnownDeviation.class)),
				Arguments.of(List.of(CACHE_ENVIRONMENT, PostgresStorage.ENVIRONMENT), true,
						EnumSet.noneOf(KnownDeviation.class)),
				Arguments.of(List.of(CACHE_ENVIRONMENT, ORION_LD_ENVIRONMENT), false, ORION_LD_APPEND),
				Arguments.of(List.of(CACHE_ENVIRONMENT, ORION_LD_ENVIRONMENT), true, ORION_LD_REPLACE),
				Arguments.of(List.of(CACHE_ENVIRONMENT, SCORPIO_ENVIRONMENT), false, SCORPIO),
				Arguments.of(List.of(CACHE_ENVIRONMENT, SCORPIO_ENVIRONMENT), true, SCORPIO));
	}

	@ParameterizedTest(name = "{0}, replaceOnUpdate={1}")
	@MethodSource("deviationsPerStorage")
	void declaresTheDeviationsOfTheSelectedStorage(List<String> activeEnvironments, boolean replaceOnUpdate,
			Set<KnownDeviation> expected) {
		assertEquals(expected, StorageContractDeviations.of(activeEnvironments, replaceOnUpdate));
	}
}
