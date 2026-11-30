package org.fiware.tmforum.productcatalog.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.productcatalog.TMForumMapper;

/** Renders a {@link ProductSpecification} for the PDP as the VO {@code retrieveProductSpecification} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ProductSpecificationResourceView implements PolicyResourceView<ProductSpecification> {

	private final TMForumMapper tmForumMapper;

	public ProductSpecificationResourceView(TMForumMapper tmForumMapper) {
		this.tmForumMapper = tmForumMapper;
	}

	@Override
	public Class<ProductSpecification> viewedType() {
		return ProductSpecification.class;
	}

	@Override
	public Object view(ProductSpecification entity) {
		return tmForumMapper.map(entity);
	}
}
