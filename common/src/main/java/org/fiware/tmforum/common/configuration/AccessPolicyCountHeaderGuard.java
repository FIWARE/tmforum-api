package org.fiware.tmforum.common.configuration;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.common.CommonConstants;

/**
 * Fails the startup when access policies run on a broker without {@code general.countHeader}: the container index
 * checks each scan against the reported total, and without one every contained offering and category fails closed.
 */
@Context
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Requires(notEnv = CommonConstants.POSTGRESQL_ENVIRONMENT)
public class AccessPolicyCountHeaderGuard {

	static final String NO_COUNT_HEADER = "general.countHeader is unset or blank, but "
			+ AccessPolicyProperties.ENABLED_PROPERTY + " is true: the catalog and category container index needs "
			+ "the broker's total count. Set general.countHeader (environment variable GENERAL_COUNT_HEADER) to the "
			+ "header your broker sends, NGSILD-Results-Count for Orion-LD and Scorpio.";

	public AccessPolicyCountHeaderGuard(NgsiLdBrokerProperties brokerProperties) {
		String countHeader = brokerProperties.getCountHeader();
		if (countHeader == null || countHeader.isBlank()) {
			throw new ConfigurationException(NO_COUNT_HEADER);
		}
	}
}
