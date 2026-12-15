package org.fiware.tmforum.productcatalog;

import io.github.wistefan.mapping.UnmappedProperty;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import org.fiware.tmforum.accesspolicy.AccessPolicyTestEnvironment;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationCharacteristic;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.service.ServiceSpecificationRef;
import org.fiware.tmforum.storage.EntityRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The catalog side of an access-policy IT: the {@link AccessPolicyTestEnvironment} plus offering, specification and
 * policy fixtures.
 */
final class AccessPolicyTestSupport implements AutoCloseable {

	static final Duration TOKEN_LIFETIME = AccessPolicyTestEnvironment.TOKEN_LIFETIME;
	static final String PRODUCT_OFFERING_PATH = "/productOffering";
	static final String PRODUCT_OFFERING_TERM = "productOfferingTerm";
	/** The catalog-scope access policy carried by {@link #uc1Term()}. */
	static final String UC1_ACCESS_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	/** Part of the body {@code TmForumExceptionHandler} answers for every NOT_FOUND. */
	static final String NOT_FOUND_MESSAGE = "The requested object could not be found";

	private static final String UC1_TERM_FIXTURE = "/access-policy/uc1-product-offering-term.json";
	private static final String OWNER_POLICY_FIXTURE = "/access-policy/owner-exemption-policy.json";
	private static final String POLICY_CHARACTERISTIC_NAME = "access";
	private static final String ORGANIZATION = "Organization";
	private static final String TERM_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/product-offering-term-policy-schema.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String ACCESS_POLICY_SCHEMA_LOCATION = "http://localhost:3000/schemas/tmf-access-policy.json";
	/** The fixture term's contract rules, no longer read on a term; they move to the offering's own accessPolicy. */
	private static final String FIXTURE_CONTRACT_POLICY = "contractPolicy";
	private static final String NAME = "name";
	private static final String ID = "id";

	private final AccessPolicyTestEnvironment environment;

	private AccessPolicyTestSupport() {
		environment = AccessPolicyTestEnvironment.start();
	}

	/** Starts the JWKS server and the stub PDP; {@link #close()} stops both. */
	static AccessPolicyTestSupport start() {
		return new AccessPolicyTestSupport();
	}

	/** The JWT validation and PDP properties, for {@code TestPropertyProvider#getProperties}. */
	Map<String, String> properties() {
		return environment.properties();
	}

	StubPolicyDecisionPoint pdp() {
		return environment.pdp();
	}

	int jwksFetches() {
		return environment.jwksFetches();
	}

	/** A valid token whose subject identity is {@code credentialIssuer}. */
	static String token(String credentialIssuer) {
		return AccessPolicyTestEnvironment.token(credentialIssuer);
	}

	/** A token signed with the published key; a negative {@code expiresIn} yields an expired one. */
	static String token(String credentialIssuer, Duration expiresIn) {
		return AccessPolicyTestEnvironment.token(credentialIssuer, expiresIn);
	}

	/** A token under the published kid that fails the signature check. */
	static String foreignToken(String credentialIssuer) {
		return AccessPolicyTestEnvironment.foreignToken(credentialIssuer);
	}

	@Override
	public void close() {
		environment.close();
	}

	/** The UC-1 offering term, its {@code @schemaLocation} pointing at the IT schema provider. */
	static ObjectNode uc1Term() {
		ObjectNode term = (ObjectNode) fixture(UC1_TERM_FIXTURE);
		term.put(SCHEMA_LOCATION, TERM_SCHEMA_LOCATION);
		return term;
	}

	/** A JSON fixture from the test classpath. */
	static JsonNode fixture(String path) {
		try (InputStream fixture = AccessPolicyTestSupport.class.getResourceAsStream(path)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + path);
			}
			return new ObjectMapper().readTree(fixture);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** An organization party in {@code role}, as listed on an owned specification. */
	static RelatedParty party(String id, String role) {
		RelatedParty party = new RelatedParty(id);
		party.setRole(role);
		party.setAtReferredType(ORGANIZATION);
		return party;
	}

	/**
	 * Stores a specification carrying the owner policy and {@code parties}, and returns its id. Goes through the
	 * repository, so no organization entity has to exist for the related parties on any backend.
	 */
	static String createOwnedSpecification(EntityRepository entityRepository, ObjectMapper jsonMapper, String name,
			List<RelatedParty> parties) {
		return createSpecification(entityRepository, name, ownerPolicy(jsonMapper), parties, List.of());
	}

	/**
	 * Stores a specification through the repository and returns its id. A null {@code policy} adds no policy
	 * characteristic; empty {@code parties} or {@code services} leave that field unset.
	 */
	static String createSpecification(EntityRepository entityRepository, String name, Map<String, Object> policy,
			List<RelatedParty> parties, List<ServiceSpecificationRef> services) {
		ProductSpecification specification = specification(name, policy, parties, services);
		entityRepository.createDomainEntity(specification).block();
		return specification.getId().toString();
	}

	/** The unsaved specification {@link #createSpecification} stores. */
	static ProductSpecification specification(String name, Map<String, Object> policy, List<RelatedParty> parties,
			List<ServiceSpecificationRef> services) {
		ProductSpecification specification = new ProductSpecification(UUID.randomUUID().toString());
		specification.setName(name);
		if (!parties.isEmpty()) {
			specification.setRelatedParty(parties);
		}
		if (!services.isEmpty()) {
			specification.setServiceSpecification(services);
		}
		if (policy != null) {
			ProductSpecificationCharacteristic characteristic = new ProductSpecificationCharacteristic();
			characteristic.setName(POLICY_CHARACTERISTIC_NAME);
			characteristic.setAtValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
			characteristic.setProductSpecCharacteristicValue(List.of(policyValue(policy)));
			specification.setProductSpecCharacteristic(List.of(characteristic));
		}
		return specification;
	}

	/** The default characteristic value carrying {@code policy}. */
	static CharacteristicValueSpecification policyValue(Map<String, Object> policy) {
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setIsDefault(true);
		value.setTmfValue(policy);
		return value;
	}

	/** The owner-exemption policy fixture as a map. */
	static Map<String, Object> ownerPolicy(ObjectMapper jsonMapper) {
		return jsonMapper.convertValue(fixture(OWNER_POLICY_FIXTURE), Map.class);
	}

	/** POSTs an unauthenticated offering carrying {@link #uc1Term()} and returns its id. */
	static String createOffering(HttpClient httpClient, ObjectMapper jsonMapper, String name) {
		return createOffering(httpClient, jsonMapper, name, UnaryOperator.identity());
	}

	/** POSTs an offering carrying {@link #uc1Term()}, after {@code authorization} has shaped the request. */
	static String createOffering(HttpClient httpClient, ObjectMapper jsonMapper, String name,
			UnaryOperator<MutableHttpRequest<?>> authorization) {
		return createOffering(httpClient, jsonMapper, name, authorization, AccessPolicyTestSupport::withUc1Term);
	}

	/** POSTs an offering named {@code name} after {@code body} shaped it and {@code authorization} the request. */
	static String createOffering(HttpClient httpClient, ObjectMapper jsonMapper, String name,
			UnaryOperator<MutableHttpRequest<?>> authorization, UnaryOperator<ObjectNode> body) {
		ObjectNode offering = body.apply(JsonNodeFactory.instance.objectNode().put(NAME, name));
		HttpResponse<String> created;
		try {
			created = httpClient.toBlocking().exchange(
					authorization.apply(HttpRequest.POST(PRODUCT_OFFERING_PATH, offering.toString())), String.class);
		} catch (HttpClientResponseException e) {
			throw new AssertionError("The offering must be created: " + e.getResponse().getBody(String.class)
					.orElse(""), e);
		}
		assertEquals(HttpStatus.CREATED, created.getStatus(), "The offering must be created: " + created.body());
		return jsonMapper.readTree(created.body()).get(ID).asString();
	}

	/** {@link #uc1Term()} as a domain term, for offerings stored through the repository. */
	static ProductOfferingTerm uc1DomainTerm(ObjectMapper jsonMapper) {
		ObjectNode json = uc1Term();
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setName(json.get(NAME).asString());
		term.setAtSchemaLocation(URI.create(TERM_SCHEMA_LOCATION));
		term.setAdditionalProperties(new ArrayList<>(List.of(new UnmappedProperty(
				ProductOfferingPolicyCarrier.ACCESS_POLICY,
				jsonMapper.convertValue(json.get(ProductOfferingPolicyCarrier.ACCESS_POLICY), Map.class)))));
		return term;
	}

	/**
	 * Stores an offering named {@code name} through the repository, after {@code shape} filled it, and returns its id.
	 * Unlike a POST, no reference on it is validated, so no decision gates the fixture.
	 */
	static String storeOffering(EntityRepository entityRepository, String name, UnaryOperator<ProductOffering> shape) {
		ProductOffering offering = new ProductOffering(UUID.randomUUID().toString());
		offering.setName(name);
		ProductOffering shaped = shape.apply(offering);
		entityRepository.createDomainEntity(shaped).block();
		return shaped.getId().toString();
	}

	/** Adds {@link #uc1Term()} to an offering body. */
	static ObjectNode withUc1Term(ObjectNode offering) {
		offering.putArray(PRODUCT_OFFERING_TERM).add(uc1Term());
		return offering;
	}

	/** Sets the UC-1 contract rules as the offering body's own top-level {@code accessPolicy}. */
	static ObjectNode withUc1ContractPolicy(ObjectNode offering) {
		offering.put(SCHEMA_LOCATION, ACCESS_POLICY_SCHEMA_LOCATION);
		offering.set(ProductOfferingPolicyCarrier.ACCESS_POLICY, fixture(UC1_TERM_FIXTURE).get(FIXTURE_CONTRACT_POLICY));
		return offering;
	}
}
