package org.fiware.tmforum.product;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import tools.jackson.databind.ObjectMapper;

/**
 * Governs a {@link Catalog} by its own top-level {@code accessPolicy} extension.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CatalogPolicyCarrier extends OwnAccessPolicyCarrier<Catalog> {

	public CatalogPolicyCarrier(ObjectMapper objectMapper) {
		super(objectMapper);
	}

	@Override
	public Class<Catalog> carriedType() {
		return Catalog.class;
	}
}
