package org.fiware.tmforum.product.policyview;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.product.ProductSpecification;

/** Renders a {@link ProductSpecification} for the PDP as the VO {@code retrieveProductSpecification} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ProductSpecificationResourceView implements PolicyResourceView<ProductSpecification> {

	private final ProductPolicyViewMapper mapper;

	public ProductSpecificationResourceView(ProductPolicyViewMapper mapper) {
		this.mapper = mapper;
	}

	@Override
	public Class<ProductSpecification> viewedType() {
		return ProductSpecification.class;
	}

	@Override
	public Object view(ProductSpecification entity) {
		return mapper.map(entity);
	}
}
