package org.fiware.tmforum.product;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.common.mapping.IdHelper;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Governs a {@link Category} by its own top-level {@code accessPolicy} extension and, through {@code parentId}, by
 * its parent categories', and passes them on to the offerings and sub-categories it lists.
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

	@Override
	public Set<String> entityTypes() {
		return IdHelper.entityTypesOf(carriedType());
	}

	@Override
	public List<ComposedReference> composedOf(Category entity) {
		CategoryRef parent = entity.getParentId();
		if (parent == null) {
			return List.of();
		}
		return List.of(new ComposedReference(Objects.toString(parent.getId(), null), Category.class));
	}

	@Override
	public Set<Class<?>> containedTypes() {
		return Set.of(ProductOffering.class, Category.class);
	}

	@Override
	public List<ComposedReference> containedLinks(Category entity) {
		List<ComposedReference> links = new ArrayList<>(
				links(entity.getProductOffering(), ProductOfferingRef::getId, ProductOffering.class));
		links.addAll(links(entity.getSubCategory(), CategoryRef::getId, Category.class));
		return links;
	}
}
