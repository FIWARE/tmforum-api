package org.fiware.tmforum.service.policyview;

import io.github.wistefan.mapping.MappingException;
import org.fiware.tmforum.common.mapping.BaseMapper;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.resource.ResourceSpecificationRef;
import org.fiware.tmforum.service.CharacteristicSpecification;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.service.FeatureSpecification;
import org.fiware.tmforum.service.FeatureSpecificationCharacteristic;
import org.fiware.tmforum.service.ServiceCategoryRef;
import org.fiware.tmforum.service.ServiceSpecificationRelationship;
import org.fiware.tmforum.service.policyview.model.CharacteristicSpecificationVO;
import org.fiware.tmforum.service.policyview.model.CharacteristicValueSpecificationVO;
import org.fiware.tmforum.service.policyview.model.FeatureSpecificationCharacteristicVO;
import org.fiware.tmforum.service.policyview.model.FeatureSpecificationVO;
import org.fiware.tmforum.service.policyview.model.ServiceSpecificationVO;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;

/**
 * The domain to VO half of service-catalog's {@code TMForumMapper}, for the governed type only; the two must stay
 * equal, which service-catalog's {@code ServiceSpecificationViewEquivalenceTest} checks.
 */
@Mapper(componentModel = "jsr330", uses = IdHelper.class)
public abstract class ServicePolicyViewMapper extends BaseMapper {

	public abstract ServiceSpecificationVO map(ServiceSpecification serviceSpecification);

	@Mapping(target = "id", source = "tmfId")
	public abstract FeatureSpecificationVO map(FeatureSpecification feature);

	@Mapping(target = "id", source = "tmfId")
	public abstract FeatureSpecificationCharacteristicVO map(FeatureSpecificationCharacteristic feature);

	@Mapping(target = "id", source = "tmfId")
	public abstract CharacteristicSpecificationVO map(CharacteristicSpecification characteristicSpecification);

	@Mapping(target = "value", source = "tmfValue")
	public abstract CharacteristicValueSpecificationVO map(CharacteristicValueSpecification characteristic);

	public URL map(String value) {
		if (value == null) {
			return null;
		}
		try {
			return new URL(value);
		} catch (MalformedURLException e) {
			throw new MappingException(String.format("%s is not a URL.", value), e);
		}
	}

	public String map(URL value) {
		if (value == null) {
			return null;
		}
		return value.toString();
	}

	public URI mapToURI(String value) {
		if (value == null) {
			return null;
		}
		return URI.create(value);
	}

	public String mapFromURI(URI value) {
		if (value == null) {
			return null;
		}
		return value.toString();
	}

	public String mapFromServiceSpecificationRelationship(ServiceSpecificationRelationship relationship) {
		if (relationship == null) {
			return null;
		}
		return relationship.getEntityId().toString();
	}

	public String mapFromServiceCategoryRef(ServiceCategoryRef serviceCategoryRef) {
		if (serviceCategoryRef == null) {
			return null;
		}
		return serviceCategoryRef.getEntityId().toString();
	}

	public String mapFromResourceSpecificationRef(ResourceSpecificationRef resourceSpecificationRef) {
		if (resourceSpecificationRef == null) {
			return null;
		}
		return resourceSpecificationRef.getEntityId().toString();
	}
}
