package org.fiware.tmforum.service.policyview;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;

/** Renders a {@link ServiceSpecification} for the PDP as the VO {@code retrieveServiceSpecification} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ServiceSpecificationResourceView implements PolicyResourceView<ServiceSpecification> {

	private final ServicePolicyViewMapper mapper;

	public ServiceSpecificationResourceView(ServicePolicyViewMapper mapper) {
		this.mapper = mapper;
	}

	@Override
	public Class<ServiceSpecification> viewedType() {
		return ServiceSpecification.class;
	}

	@Override
	public Object view(ServiceSpecification entity) {
		return mapper.map(entity);
	}
}
