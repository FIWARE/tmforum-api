package org.fiware.tmforum.product;

import io.github.wistefan.mapping.UnmappedProperty;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Reads the top-level {@code accessPolicy} of a {@link ProductOffering}, the legacy {@code accessPolicy} on its terms,
 * and its {@code productSpecification} and {@code category} entries as its composition.
 * {@code ProductOfferingPrice.productOfferingTerm} is not read (AP-01).
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ProductOfferingPolicyCarrier extends OwnAccessPolicyCarrier<ProductOffering> {

	/** The term extension holding a legacy visibility policy, on any term name. */
	public static final String ACCESS_POLICY = PolicyValues.ACCESS_POLICY;

	private static final String TERM_LOCATION = "productOfferingTerm[%d]." + ACCESS_POLICY;

	public ProductOfferingPolicyCarrier(ObjectMapper objectMapper) {
		super(objectMapper);
	}

	@Override
	public Class<ProductOffering> carriedType() {
		return ProductOffering.class;
	}

	@Override
	public Set<String> entityTypes() {
		return IdHelper.entityTypesOf(carriedType());
	}

	@Override
	public List<CarriedPolicy> carriedPolicies(ProductOffering entity) {
		List<CarriedPolicy> carried = new ArrayList<>(super.carriedPolicies(entity));
		List<ProductOfferingTerm> terms = entity.getProductOfferingTerm();
		if (terms == null) {
			return carried;
		}
		for (int i = 0; i < terms.size(); i++) {
			ProductOfferingTerm term = terms.get(i);
			List<UnmappedProperty> properties = term == null ? null : term.getAdditionalProperties();
			if (properties == null) {
				continue;
			}
			for (UnmappedProperty property : properties) {
				if (property != null && ACCESS_POLICY.equals(property.getName())) {
					carried.add(PolicyValues.legacy(TERM_LOCATION.formatted(i), property.getValue(), objectMapper));
				}
			}
		}
		return carried;
	}

	@Override
	public List<ComposedReference> composedOf(ProductOffering entity) {
		List<ComposedReference> composed = new ArrayList<>();
		ProductSpecificationRef specification = entity.getProductSpecification();
		if (specification != null) {
			composed.add(new ComposedReference(Objects.toString(specification.getId(), null),
					ProductSpecification.class));
		}
		composed.addAll(OwnAccessPolicyCarrier.links(entity.getCategory(), CategoryRef::getId, Category.class));
		return composed;
	}
}
