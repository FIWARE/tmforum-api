package org.fiware.tmforum.product;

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
 * Governs an entity by the {@code accessPolicy} it carries as a top-level {@code @schemaLocation} extension
 * ({@code tmf-access-policy.json}).
 */
abstract class OwnAccessPolicyCarrier<T extends EntityWithId> implements PolicyCarrier<T> {

	protected final ObjectMapper objectMapper;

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
		return PolicyValues.ownAccessPolicies(entity.getAdditionalProperties(), objectMapper);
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
