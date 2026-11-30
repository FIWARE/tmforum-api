package org.fiware.tmforum.productcatalog;

import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationCharacteristic;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.NOT_FOUND_MESSAGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-09 criteria 1, 2 and 4: owner exemption is a policy over the forwarded entity's {@code relatedParty}, decided by
 * the PDP. Resolving a party id such as {@code urn:ngsi-ld:organization:<uuid>} to the caller's DID is assumed on the
 * PAP side (the stub takes the pairing as given), so this IT proves that the whole entity and the token reach the
 * PDP, not that a DID policy matches. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyOwnerExemptionIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String PRODUCT_SPECIFICATION_PATH = "/productSpecification";
	private static final String FIELDS_NAME_QUERY = "?fields=name";
	private static final String POLICY_FIXTURE = "/access-policy/owner-exemption-policy.json";
	private static final String RELATED_PARTY_FIXTURE = "/access-policy/owner-exemption-related-party.json";
	private static final String POLICY_UID = "https://mp-operation.org/policy/specification/compute/owner";
	private static final String PROVIDER_ROLE = "provider";
	private static final String CUSTOMER_ROLE = "customer";
	private static final String PROVIDER_PARTY = "urn:ngsi-ld:organization:provider-a";
	private static final String CUSTOMER_PARTY = "urn:ngsi-ld:organization:customer-c";
	private static final String ORGANIZATION = "Organization";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String IDENTITY_C = "did:web:c.example.org";
	private static final String SPECIFICATION_NAME = "AP-09 owned specification";
	private static final String CHARACTERISTIC_NAME = "access";

	private static final String JSON_INPUT = "jsonInput";
	private static final String PAYLOAD = "payload";
	private static final String RESOURCE = "resource";
	private static final String ENTITY = "entity";
	private static final String RELATED_PARTY = "relatedParty";
	private static final String ID = "id";
	private static final String HREF = "href";
	private static final String NAME = "name";
	/** The fields a {@code fields=name} response may carry: the selection plus the always-kept identifiers. */
	private static final Set<String> FIELDS_NAME_KEYS = Set.of(ID, HREF, NAME);

	/** The provider A, a caller not listed, and C, listed as customer only. */
	enum Caller {
		A(IDENTITY_A, HttpStatus.OK),
		B(IDENTITY_B, HttpStatus.NOT_FOUND),
		C(IDENTITY_C, HttpStatus.NOT_FOUND);

		private final String token;
		private final HttpStatus readStatus;

		Caller(String identity, HttpStatus readStatus) {
			this.token = AccessPolicyTestSupport.token(identity);
			this.readStatus = readStatus;
		}
	}

	private AccessPolicyTestSupport support;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	private CacheManager<Object> cacheManager;
	@Inject
	private EntityRepository entityRepository;

	public AccessPolicyOwnerExemptionIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return ProductSpecification.TYPE_PRODUCT_SPECIFICATION;
	}

	@Override
	public Map<String, String> getProperties() {
		support = AccessPolicyTestSupport.start();
		return support.properties();
	}

	@AfterAll
	public void stopSupport() {
		support.close();
	}

	@BeforeEach
	public void resetDecisions() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
		// C is listed on the specification, but as customer, so only a role-blind match would let it in
		pdp().permitRelatedParty(POLICY_UID, PROVIDER_ROLE, PROVIDER_PARTY, IDENTITY_A)
				.permitRelatedParty(POLICY_UID, PROVIDER_ROLE, CUSTOMER_PARTY, IDENTITY_C);
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Caller.class)
	public void ownerIsPermittedByThePolicy(Caller caller) throws Exception {
		String id = createSpecification();

		HttpResponse<String> read = get(specificationPath(id), caller);
		List<Map<String, Object>> recorded = pdp().requests();
		String recordedToken = pdp().lastToken();

		assertEquals(caller.readStatus, read.getStatus(), "The read must follow the PDP's decision.");
		assertEquals(1, recorded.size(), "The read must ask the PDP once.");
		assertEquals(caller.token, recordedToken, "The PDP must get the token the caller presented.");
		Map<?, ?> entity = recordedEntity(recorded.getFirst());
		assertEquals(fixture(RELATED_PARTY_FIXTURE), jsonMapper.valueToTree(entity.get(RELATED_PARTY)),
				"The PDP must see every related party, in TMF field names.");
		HttpResponse<String> ownerRead = caller == Caller.A ? read : get(specificationPath(id), Caller.A);
		assertEquals(HttpStatus.OK, ownerRead.getStatus(), "The owner must read the specification.");
		assertEquals(body(ownerRead), jsonMapper.valueToTree(entity),
				"The PDP must see the entity as the body GET returns.");
		if (caller.readStatus == HttpStatus.NOT_FOUND) {
			HttpResponse<String> missing = get(specificationPath(missingId()), caller);
			String deniedBody = read.getBody(String.class).orElse("");
			assertTrue(deniedBody.contains(NOT_FOUND_MESSAGE),
					"The denial must carry the standard not-found body, or the comparison proves nothing: " + deniedBody);
			assertEquals(missing.getBody(String.class).orElse(""), deniedBody, "A denial must answer the body of a miss.");
		}
	}

	@Test
	public void fieldsDoNotShapeWhatThePolicySees() throws Exception {
		String id = createSpecification();
		HttpResponse<String> fullRead = get(specificationPath(id), Caller.A);
		assertEquals(HttpStatus.OK, fullRead.getStatus(), "The owner must read the specification.");
		JsonNode full = body(fullRead);
		// a cached verdict would let the selected read skip the PDP
		resetDecisions();

		HttpResponse<String> selected = get(specificationPath(id) + FIELDS_NAME_QUERY, Caller.A);

		assertEquals(HttpStatus.OK, selected.getStatus(), "The owner must read the selection.");
		Set<String> expectedKeys = new HashSet<>(FIELDS_NAME_KEYS);
		expectedKeys.retainAll(full.propertyNames());
		assertEquals(expectedKeys, body(selected).propertyNames(), "The response must be cut to the selection.");
		List<Map<String, Object>> recorded = pdp().requests();
		assertEquals(1, recorded.size(), "The selected read must ask the PDP.");
		assertEquals(full, jsonMapper.valueToTree(recordedEntity(recorded.getFirst())),
				"The PDP must see the whole entity, whatever fields the caller selects.");
	}

	// through the repository, so no organization entity has to exist for the related parties on any backend
	private String createSpecification() {
		ProductSpecification specification = new ProductSpecification(UUID.randomUUID().toString());
		specification.setName(SPECIFICATION_NAME);
		specification.setRelatedParty(List.of(
				party(PROVIDER_PARTY, PROVIDER_ROLE),
				party(CUSTOMER_PARTY, CUSTOMER_ROLE)));
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setIsDefault(true);
		value.setTmfValue(jsonMapper.convertValue(fixture(POLICY_FIXTURE), Map.class));
		ProductSpecificationCharacteristic characteristic = new ProductSpecificationCharacteristic();
		characteristic.setName(CHARACTERISTIC_NAME);
		characteristic.setAtValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
		characteristic.setProductSpecCharacteristicValue(List.of(value));
		specification.setProductSpecCharacteristic(List.of(characteristic));
		entityRepository.createDomainEntity(specification).block();
		return specification.getId().toString();
	}

	private HttpResponse<String> get(String path, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path).bearerAuth(caller.token), String.class));
	}

	private static RelatedParty party(String id, String role) {
		RelatedParty party = new RelatedParty(id);
		party.setRole(role);
		party.setAtReferredType(ORGANIZATION);
		return party;
	}

	private static Map<?, ?> recordedEntity(Map<String, Object> request) {
		Object entity = request;
		for (String key : List.of(JSON_INPUT, PAYLOAD, RESOURCE, ENTITY)) {
			entity = entity instanceof Map<?, ?> node ? node.get(key) : null;
		}
		if (!(entity instanceof Map<?, ?> map)) {
			throw new AssertionError("The PDP request must carry the entity: " + request);
		}
		return map;
	}

	private static String missingId() {
		return new ProductSpecification(UUID.randomUUID().toString()).getId().toString();
	}

	private static String specificationPath(String id) {
		return PRODUCT_SPECIFICATION_PATH + "/" + id;
	}

	private JsonNode body(HttpResponse<String> response) {
		return jsonMapper.readTree(response.body());
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}

	private static JsonNode fixture(String path) {
		try (InputStream fixture = AccessPolicyOwnerExemptionIT.class.getResourceAsStream(path)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + path);
			}
			return new ObjectMapper().readTree(fixture);
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
