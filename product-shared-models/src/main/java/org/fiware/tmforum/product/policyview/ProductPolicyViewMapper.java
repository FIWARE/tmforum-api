package org.fiware.tmforum.product.policyview;

import io.github.wistefan.mapping.MappingException;
import org.fiware.tmforum.common.domain.Money;
import org.fiware.tmforum.common.domain.TaxItem;
import org.fiware.tmforum.common.mapping.BaseMapper;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.CategoryRef;
import org.fiware.tmforum.product.PricingLogicAlgorithm;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationCharacteristic;
import org.fiware.tmforum.product.ProductSpecificationCharacteristicRelationship;
import org.fiware.tmforum.product.ProductSpecificationCharacteristicValueUse;
import org.fiware.tmforum.product.policyview.model.CatalogVO;
import org.fiware.tmforum.product.policyview.model.CategoryVO;
import org.fiware.tmforum.product.policyview.model.CharacteristicValueSpecificationVO;
import org.fiware.tmforum.product.policyview.model.MoneyVO;
import org.fiware.tmforum.product.policyview.model.PricingLogicAlgorithmVO;
import org.fiware.tmforum.product.policyview.model.ProductOfferingVO;
import org.fiware.tmforum.product.policyview.model.ProductSpecificationCharacteristicRelationshipVO;
import org.fiware.tmforum.product.policyview.model.ProductSpecificationCharacteristicVO;
import org.fiware.tmforum.product.policyview.model.ProductSpecificationCharacteristicValueUseVO;
import org.fiware.tmforum.product.policyview.model.ProductSpecificationVO;
import org.fiware.tmforum.product.policyview.model.TaxItemVO;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;

/**
 * The domain to VO half of product-catalog's {@code TMForumMapper}, for the governed types only; the two must stay
 * equal, which product-catalog's {@code ResourceViewEquivalenceTest} checks.
 */
@Mapper(componentModel = "jsr330", uses = IdHelper.class)
public abstract class ProductPolicyViewMapper extends BaseMapper {

	public abstract CatalogVO map(Catalog catalog);

	@Mapping(target = "parentId", qualifiedByName = "fromCategoryRef")
	public abstract CategoryVO map(Category category);

	public abstract ProductOfferingVO map(ProductOffering productOffering);

	public abstract ProductSpecificationVO map(ProductSpecification productSpecification);

	@Mapping(target = "value", source = "tmfValue")
	public abstract MoneyVO map(Money money);

	@Mapping(target = "id", source = "tmfId")
	public abstract PricingLogicAlgorithmVO map(PricingLogicAlgorithm pricingLogicAlgorithm);

	@Mapping(target = "id", source = "tmfId")
	public abstract TaxItemVO map(TaxItem taxItem);

	@Mapping(target = "id", source = "tmfId")
	@Mapping(target = "valueType", source = "atValueType")
	public abstract ProductSpecificationCharacteristicVO map(ProductSpecificationCharacteristic characteristic);

	@Mapping(target = "value", source = "tmfValue")
	public abstract CharacteristicValueSpecificationVO map(CharacteristicValueSpecification characteristic);

	@Mapping(target = "id", source = "tmfId")
	public abstract ProductSpecificationCharacteristicValueUseVO map(ProductSpecificationCharacteristicValueUse characteristic);

	@Mapping(target = "id", source = "tmfId")
	public abstract ProductSpecificationCharacteristicRelationshipVO map(ProductSpecificationCharacteristicRelationship characteristic);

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

	@Named("fromCategoryRef")
	public static String fromCategoryRef(CategoryRef parentId) {
		if (parentId == null || parentId.getEntityId() == null) {
			return null;
		}
		return parentId.getEntityId().toString();
	}
}
