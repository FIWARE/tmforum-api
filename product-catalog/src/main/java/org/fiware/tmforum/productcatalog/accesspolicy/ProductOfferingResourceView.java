package org.fiware.tmforum.productcatalog.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.productcatalog.TMForumMapper;

/** Renders a {@link ProductOffering} for the PDP as the VO {@code retrieveProductOffering} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ProductOfferingResourceView implements PolicyResourceView<ProductOffering> {

	private final TMForumMapper tmForumMapper;

	public ProductOfferingResourceView(TMForumMapper tmForumMapper) {
		this.tmForumMapper = tmForumMapper;
	}

	@Override
	public Class<ProductOffering> viewedType() {
		return ProductOffering.class;
	}

	@Override
	public Object view(ProductOffering entity) {
		return tmForumMapper.map(entity);
	}
}
