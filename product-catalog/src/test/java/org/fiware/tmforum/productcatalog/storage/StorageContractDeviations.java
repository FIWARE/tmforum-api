package org.fiware.tmforum.productcatalog.storage;

import org.fiware.tmforum.storage.contract.KnownDeviation;
import org.fiware.tmforum.storage.postgresql.PostgresStorage;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;

/**
 * The port contract deviations of the storage the IT profile selects, shared by every contract IT on that storage.
 */
final class StorageContractDeviations {

	private static final String ORION_LD_ENVIRONMENT = "orion-ld";

	private StorageContractDeviations() {
	}

	// PostgreSQL has none; the NGSI-LD defects are recorded on the port Javadoc
	static Set<KnownDeviation> of(Collection<String> activeEnvironments, boolean replaceOnUpdate) {
		if (activeEnvironments.contains(PostgresStorage.ENVIRONMENT)) {
			return EnumSet.noneOf(KnownDeviation.class);
		}
		Set<KnownDeviation> deviations = EnumSet.of(KnownDeviation.EXTENSION_OVERRIDES_DECLARED_PROPERTY,
				KnownDeviation.SORT_IS_IGNORED,
				KnownDeviation.REGEX_HOLDING_QUERY_SYNTAX_IS_REJECTED);
		if (!activeEnvironments.contains(ORION_LD_ENVIRONMENT)) {
			deviations.add(KnownDeviation.SEPARATOR_IN_LITERAL_NEVER_MATCHES);
			deviations.add(KnownDeviation.ANCHORED_REGEX_NEVER_MATCHES);
			deviations.add(KnownDeviation.STRING_COMPARISON_IS_LINGUISTIC);
			deviations.add(KnownDeviation.NUMBER_AND_BOOLEAN_FILTER_FAILS);
			return deviations;
		}
		deviations.add(KnownDeviation.SEVERAL_IDS_WITH_SEVERAL_TYPES_FAIL);
		deviations.add(KnownDeviation.MULTI_ELEMENT_LIST_NEVER_MATCHES);
		deviations.add(KnownDeviation.MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY);
		if (!replaceOnUpdate) {
			deviations.add(KnownDeviation.EMPTIED_LIST_BREAKS_READS);
			deviations.add(KnownDeviation.REFERENCE_LIST_UPDATE_MERGES);
			deviations.add(KnownDeviation.EMPTIED_EXTENSION_LIST_READS_BACK_EXPANDED);
		}
		return deviations;
	}
}
