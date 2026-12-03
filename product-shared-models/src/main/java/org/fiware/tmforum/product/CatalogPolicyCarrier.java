package org.fiware.tmforum.product;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;

/**
 * Governs a {@link Catalog} by its own top-level {@code accessPolicy} extension, and passes it on to the categories
 * it lists.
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

	@Override
	public Set<String> entityTypes() {
		return IdHelper.entityTypesOf(carriedType());
	}

	@Override
	public Set<Class<?>> containedTypes() {
		return Set.of(Category.class);
	}

	@Override
	public List<ComposedReference> containedLinks(Catalog entity) {
		return links(entity.getCategory(), CategoryRef::getId, Category.class);
	}
}
