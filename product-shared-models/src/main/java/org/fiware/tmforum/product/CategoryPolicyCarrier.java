package org.fiware.tmforum.product;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import tools.jackson.databind.ObjectMapper;

/**
 * Governs a {@link Category} by its own top-level {@code accessPolicy} extension.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CategoryPolicyCarrier extends OwnAccessPolicyCarrier<Category> {

	public CategoryPolicyCarrier(ObjectMapper objectMapper) {
		super(objectMapper);
	}

	@Override
	public Class<Category> carriedType() {
		return Category.class;
	}
}
