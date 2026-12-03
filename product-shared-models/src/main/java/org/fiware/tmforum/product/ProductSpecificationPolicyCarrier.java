package org.fiware.tmforum.product;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.ServiceSpecificationRef;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Reads the policies a {@link ProductSpecification} carries in its {@code authorizationPolicy} characteristics, and its
 * {@code serviceSpecification}s as its composition. Bundled specifications and offerings are not walked (AP-11).
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ProductSpecificationPolicyCarrier implements PolicyCarrier<ProductSpecification> {

	private static final String VALUES_LOCATION = "productSpecCharacteristic[%d].productSpecCharacteristicValue";

	private final ObjectMapper objectMapper;

	public ProductSpecificationPolicyCarrier(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
	}

	@Override
	public Class<ProductSpecification> carriedType() {
		return ProductSpecification.class;
	}

	@Override
	public Set<String> entityTypes() {
		return Set.of(ProductSpecification.TYPE_PRODUCT_SPECIFICATION);
	}

	@Override
	public URI id(ProductSpecification entity) {
		return entity.getId();
	}

	@Override
	public boolean hasOwnType(ProductSpecification entity, URI id) {
		return IdHelper.hasTypeSegmentOf(id, entity.getClass());
	}

	@Override
	public List<CarriedPolicy> carriedPolicies(ProductSpecification entity) {
		List<ProductSpecificationCharacteristic> characteristics = entity.getProductSpecCharacteristic();
		if (characteristics == null) {
			return List.of();
		}
		List<CarriedPolicy> carried = new ArrayList<>();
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
