package org.fiware.tmforum.product;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.ServiceSpecificationRef;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Reads the top-level {@code accessPolicy} of a {@link ProductSpecification}, the legacy policies in its
 * {@code authorizationPolicy} characteristics, and its
 * {@code serviceSpecification}s as its composition. Bundled specifications and offerings are not walked (AP-11).
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ProductSpecificationPolicyCarrier extends OwnAccessPolicyCarrier<ProductSpecification> {

	private static final String VALUES_LOCATION = "productSpecCharacteristic[%d].productSpecCharacteristicValue";

	public ProductSpecificationPolicyCarrier(ObjectMapper objectMapper) {
		super(objectMapper);
	}

	@Override
	public Class<ProductSpecification> carriedType() {
		return ProductSpecification.class;
	}

	@Override
	public Set<String> entityTypes() {
		return IdHelper.entityTypesOf(carriedType());
	}

	@Override
	public List<CarriedPolicy> carriedPolicies(ProductSpecification entity) {
		List<CarriedPolicy> carried = new ArrayList<>(super.carriedPolicies(entity));
		List<ProductSpecificationCharacteristic> characteristics = entity.getProductSpecCharacteristic();
		if (characteristics == null) {
			return carried;
		}
		for (int i = 0; i < characteristics.size(); i++) {
			ProductSpecificationCharacteristic characteristic = characteristics.get(i);
			if (characteristic != null && CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE.equals(
					characteristic.getAtValueType())) {
				carried.addAll(CharacteristicPolicyValues.fromValues(VALUES_LOCATION.formatted(i),
						characteristic.getProductSpecCharacteristicValue(), objectMapper));
			}
		}
		return carried;
	}

	@Override
	public List<ComposedReference> composedOf(ProductSpecification entity) {
		List<ServiceSpecificationRef> services = entity.getServiceSpecification();
		if (services == null) {
			return List.of();
		}
		return services.stream().filter(Objects::nonNull)
				.map(service -> new ComposedReference(Objects.toString(service.getId(), null),
						ServiceSpecification.class))
				.toList();
	}
}
