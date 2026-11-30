package org.fiware.tmforum.servicecatalog.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.fiware.tmforum.servicecatalog.TMForumMapper;

/** Renders a {@link ServiceSpecification} for the PDP as the VO {@code retrieveServiceSpecification} returns. */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class ServiceSpecificationResourceView implements PolicyResourceView<ServiceSpecification> {

	private final TMForumMapper tmForumMapper;

	public ServiceSpecificationResourceView(TMForumMapper tmForumMapper) {
		this.tmForumMapper = tmForumMapper;
	}

	@Override
	public Class<ServiceSpecification> viewedType() {
		return ServiceSpecification.class;
	}

	@Override
	public Object view(ServiceSpecification entity) {
		return tmForumMapper.map(entity);
	}
}
