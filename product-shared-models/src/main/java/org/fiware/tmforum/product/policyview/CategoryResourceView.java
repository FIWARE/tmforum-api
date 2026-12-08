package org.fiware.tmforum.product.policyview;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.product.Category;

/** Renders a {@link Category} for the PDP as the VO {@code retrieveCategory} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CategoryResourceView implements PolicyResourceView<Category> {

	private final ProductPolicyViewMapper mapper;

	public CategoryResourceView(ProductPolicyViewMapper mapper) {
		this.mapper = mapper;
	}

	@Override
	public Class<Category> viewedType() {
		return Category.class;
	}

	@Override
	public Object view(Category entity) {
		return mapper.map(entity);
	}
}
