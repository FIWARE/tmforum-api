package org.fiware.tmforum.productcatalog.storage;

import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.Map;

/**
 * {@link CatalogFixture} whose catalogs carry the UC-1 access policy as their own top-level {@code accessPolicy}
 * extension, which {@code CatalogPolicyCarrier} reads, so every reference to them is decided by the PDP. Versioned
 * catalogs carry it too, since {@link #withVersion} builds on {@link #newEntity}.
 */
class PolicyCarryingCatalogFixture extends CatalogFixture {

	/** Uid of the access policy every catalog of this fixture carries. */
	static final String ACCESS_POLICY_UID = PolicyCarryingOfferingReferenceFixture.ACCESS_POLICY_UID;

	private static final String UC1_TERM_RESOURCE = "/access-policy/uc1-product-offering-term.json";

	private final ObjectMapper objectMapper;
	private final JsonNode accessPolicy;

	PolicyCarryingCatalogFixture(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
		this.accessPolicy = readUc1Term(objectMapper).get(PolicyValues.ACCESS_POLICY);
	}

	@Override
	public Catalog newEntity(URI id) {
		Catalog catalog = super.newEntity(id);
		// a fresh map per entity, so no write path can alter the policy another entity carries
		catalog.addAdditionalProperties(PolicyValues.ACCESS_POLICY,
				objectMapper.convertValue(accessPolicy, Map.class));
		return catalog;
	}

	private static JsonNode readUc1Term(ObjectMapper objectMapper) {
		try (InputStream resource = PolicyCarryingCatalogFixture.class.getResourceAsStream(UC1_TERM_RESOURCE)) {
			if (resource == null) {
				throw new IllegalStateException("Missing fixture " + UC1_TERM_RESOURCE);
			}
			return objectMapper.readTree(resource);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
