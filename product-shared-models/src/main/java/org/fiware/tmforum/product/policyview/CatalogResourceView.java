package org.fiware.tmforum.product.policyview;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.productcatalog.domain.Catalog;

/** Renders a {@link Catalog} for the PDP as the VO {@code retrieveCatalog} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CatalogResourceView implements PolicyResourceView<Catalog> {

	private final ProductPolicyViewMapper mapper;

	public CatalogResourceView(ProductPolicyViewMapper mapper) {
		this.mapper = mapper;
	}

	@Override
	public Class<Catalog> viewedType() {
		return Catalog.class;
	}

	@Override
	public Object view(Catalog entity) {
		return mapper.map(entity);
	}
}
