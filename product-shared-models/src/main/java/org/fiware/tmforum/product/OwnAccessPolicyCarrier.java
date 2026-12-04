package org.fiware.tmforum.product;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.common.mapping.IdHelper;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Governs an entity by the {@code accessPolicy} it carries as a top-level {@code @schemaLocation} extension. A
 * {@code contractPolicy} there is not read.
 */
abstract class OwnAccessPolicyCarrier<T extends EntityWithId> implements PolicyCarrier<T> {

	private final ObjectMapper objectMapper;

	OwnAccessPolicyCarrier(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
	}

	@Override
	public URI id(T entity) {
		return entity.getId();
	}

	@Override
	public boolean hasOwnType(T entity, URI id) {
		return IdHelper.hasTypeSegmentOf(id, entity.getClass());
	}

	@Override
	public List<CarriedPolicy> carriedPolicies(T entity) {
		List<UnmappedProperty> properties = entity.getAdditionalProperties();
		if (properties == null) {
			return List.of();
		}
		return properties.stream()
				.filter(Objects::nonNull)
				.filter(property -> ProductOfferingPolicyCarrier.ACCESS_POLICY.equals(property.getName()))
				.map(property -> PolicyValues.carried(ProductOfferingPolicyCarrier.ACCESS_POLICY,
						property.getValue(), objectMapper))
				.toList();
	}

	/** {@code refs} as links to {@code type}; null lists and entries without id are skipped. */
	static <R> List<ComposedReference> links(List<R> refs, Function<R, Object> id, Class<?> type) {
		if (refs == null) {
			return List.of();
		}
		return refs.stream()
				.filter(Objects::nonNull)
				.map(id)
				.filter(Objects::nonNull)
				.map(refId -> new ComposedReference(refId.toString(), type))
				.toList();
	}
}
