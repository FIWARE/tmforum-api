package org.fiware.tmforum.productcatalog.storage;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.storage.contract.ReferenceFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@link ProductOfferingReferenceFixture} whose offerings carry the UC-1 access policy on one term, so reading them
 * through the policy decorator consults the PDP. References are unchanged: the term is not a reference attribute.
 */
class PolicyCarryingOfferingReferenceFixture implements ReferenceFixture<ProductOffering> {

	/** Uid of the access policy every offering of this fixture carries. */
	static final String ACCESS_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";

	private static final String UC1_TERM_RESOURCE = "/access-policy/uc1-product-offering-term.json";
	private static final String TERM_NAME = "name";

	private final ProductOfferingReferenceFixture delegate = new ProductOfferingReferenceFixture();
	private final ObjectMapper objectMapper;
	private final JsonNode uc1Term;

	PolicyCarryingOfferingReferenceFixture(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
		this.uc1Term = readUc1Term(objectMapper);
	}

	@Override
	public Class<ProductOffering> entityClass() {
		return delegate.entityClass();
	}

	@Override
	public String storedType() {
		return delegate.storedType();
	}

	@Override
	public ProductOffering newEntity(URI id) {
		return withPolicyTerm(delegate.newEntity(id));
	}

	@Override
	public URI id(ProductOffering entity) {
		return delegate.id(entity);
	}

	@Override
	public URI newId() {
		return delegate.newId();
	}

	@Override
	public ProductOffering withOneReferenceReplaced(URI id) {
		return withPolicyTerm(delegate.withOneReferenceReplaced(id));
	}

	@Override
	public Map<String, List<?>> references(ProductOffering entity) {
		return delegate.references(entity);
	}

	@Override
	public URI targetId(ProductOffering entity) {
		return delegate.targetId(entity);
	}

	@Override
	public Object target(URI id, String name) {
		return delegate.target(id, name);
	}

	private ProductOffering withPolicyTerm(ProductOffering offering) {
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setName(uc1Term.get(TERM_NAME).asString());
		// a fresh map per entity, so no write path can alter the policy another entity carries
		Map<?, ?> accessPolicy = objectMapper.convertValue(
				uc1Term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY), Map.class);
		term.setAdditionalProperties(new ArrayList<>(
				List.of(new UnmappedProperty(ProductOfferingPolicyCarrier.ACCESS_POLICY, accessPolicy))));
		offering.setProductOfferingTerm(List.of(term));
		return offering;
	}

	private static JsonNode readUc1Term(ObjectMapper objectMapper) {
		try (InputStream resource = PolicyCarryingOfferingReferenceFixture.class.getResourceAsStream(
				UC1_TERM_RESOURCE)) {
			if (resource == null) {
				throw new IllegalStateException("Missing fixture " + UC1_TERM_RESOURCE);
			}
			return objectMapper.readTree(resource);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
