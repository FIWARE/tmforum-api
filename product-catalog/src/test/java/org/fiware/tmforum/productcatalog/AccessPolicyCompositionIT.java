package org.fiware.tmforum.productcatalog;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CompositionCache;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.PolicyResolver;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.domain.Entity;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationRef;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.CharacteristicSpecification;
import org.fiware.tmforum.service.ServiceSpecificationRef;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.fixture;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.party;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-11 (UC-6): an offering's catalog decision covers the policies of the specifications it is composed of, read on
 * {@code GET} by id. Runs on every storage backend. The depth limit is unreachable with the production carriers (the
 * chain is 2 deep) and is covered by {@code PolicyResolverTest}.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyCompositionIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String PRODUCT_SPECIFICATION_PATH = "/productSpecification";
	private static final String UC6_POLICY_FIXTURE = "/access-policy/uc6-policy.json";
	private static final String SERVICE_POLICY_UID = "https://mp-operation.org/policy/service/k8s-eu/visibility";
	private static final String CHANGED_SERVICE_POLICY_UID = "https://mp-operation.org/policy/service/k8s-eu/changed";
	private static final String OWNER_POLICY_UID = "https://mp-operation.org/policy/specification/compute/owner";
	private static final String SPECIFICATION_POLICY_UID = "https://mp-operation.org/policy/specification/compute/visibility";
	private static final String POLICY_ID = "@id";
	private static final String POLICY_UID = "odrl:uid";
	private static final String POLICY_CHARACTERISTIC_NAME = "access";
	private static final String PROVIDER_ROLE = "provider";
	private static final String PARTY_A = "urn:ngsi-ld:organization:provider-a";
	private static final String PARTY_B = "urn:ngsi-ld:organization:provider-b";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String NAME = "name";
	private static final String SPECIFICATION_NAME = "AP-11 specification";
	private static final String OFFERING_NAME = "AP-11 offering";
	private static final String PRODUCT_SPEC_CHARACTERISTIC = "productSpecCharacteristic";
	private static final String PRODUCT_SPEC_CHARACTERISTIC_VALUE = "productSpecCharacteristicValue";
	private static final String VALUE_TYPE = "valueType";
	private static final String IS_DEFAULT = "isDefault";
	private static final String VALUE = "value";
	private static final URI ACCESS_POLICY_SCHEMA_LOCATION =
			URI.create("http://localhost:3000/schemas/tmf-access-policy.json");
	private static final String ENTITY_TYPES = String.join(",", ProductOffering.TYPE_PRODUCT_OFFERING,
			ProductSpecification.TYPE_PRODUCT_SPECIFICATION, ServiceSpecification.TYPE_SERVICE_SPECIFICATION);

	/** A, the identity the stub permits, and B, which it does not. */
	enum Caller {
		A(IDENTITY_A),
		B(IDENTITY_B);

		private final String identity;
		private final String token;

		Caller(String identity) {
			this.identity = identity;
			this.token = AccessPolicyTestSupport.token(identity);
		}
	}

	/** An HTTP write on the composed product specification, with what A reads on the offering around it. */
	enum SpecificationWrite {
		// the patch adds a policy A is not admitted by
		PATCH(HttpStatus.OK, HttpStatus.OK, HttpStatus.NOT_FOUND),
		// the deleted specification carried that policy
		DELETE(HttpStatus.NO_CONTENT, HttpStatus.NOT_FOUND, HttpStatus.OK);

		private final HttpStatus writeStatus;
		private final HttpStatus readBefore;
		private final HttpStatus readAfter;

		SpecificationWrite(HttpStatus writeStatus, HttpStatus readBefore, HttpStatus readAfter) {
			this.writeStatus = writeStatus;
			this.readBefore = readBefore;
			this.readAfter = readAfter;
		}
	}

	/** Where the service specification carries its policy: the AP-24 top-level extension or the legacy characteristic. */
	enum ServiceBinding {
		TOP_LEVEL, CHARACTERISTIC
	}

	/** One offering composed of a product specification, itself composed of a service specification. */
	private record Chain(ServiceSpecification service, String specificationId, String offeringId) {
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

	public AccessPolicyCompositionIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return ENTITY_TYPES;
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
		cacheManager.getCache(CompositionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(ServiceBinding.class)
	public void offeringInheritsTheServiceSpecificationPolicy(ServiceBinding binding) throws Exception {
		pdp().permit(SERVICE_POLICY_UID, IDENTITY_A);
		Chain chain = chain(servicePolicy(SERVICE_POLICY_UID), binding, false);

		assertEquals(HttpStatus.NOT_FOUND, getOffering(chain, Caller.B).getStatus(),
				"An identity the service policy does not admit must not find the offering.");
		assertEquals(HttpStatus.NOT_FOUND, get(specificationPath(chain.specificationId()), Caller.B).getStatus(),
				"An identity the service policy does not admit must not find the specification.");
		assertEquals(HttpStatus.OK, getOffering(chain, Caller.A).getStatus(),
				"An identity the service policy admits must read the offering.");
		assertEquals(HttpStatus.OK, get(specificationPath(chain.specificationId()), Caller.A).getStatus(),
				"An identity the service policy admits must read the specification.");

		// the service node is cached by now, so this proves a new chain sees it as well
		String specificationId = createProductSpecification(chain.service(), null, List.of());
		String offeringId = createOffering(specificationId, false);
		assertEquals(HttpStatus.NOT_FOUND, get(offeringPath(offeringId), Caller.B).getStatus(),
				"A new offering on the same service must be hidden on its first read.");
	}

	@ParameterizedTest(name = "permitted: {0}")
	@ValueSource(booleans = {true, false})
	public void sharedUidAcrossLevelsIsOnlyALabel(boolean permitted) throws Throwable {
		pdp().defaultAnswer(permitted);
		Chain chain = chain(servicePolicy(UC1_ACCESS_POLICY_UID), true);

		AtomicReference<HttpResponse<String>> read = new AtomicReference<>();
		List<String> errors = errorsLogged(() -> read.set(getOffering(chain, Caller.A)));

		assertEquals(permitted ? HttpStatus.OK : HttpStatus.NOT_FOUND, read.get().getStatus(),
				"Two bodies sharing a uid must both be decided, and both must permit.");
		// the first deny ends the read, so the second body is only asked when the first permits
		assertEquals(permitted ? 2 : 1, pdp().requestCount(UC1_ACCESS_POLICY_UID, IDENTITY_A),
				"Each distinct body must reach the PDP on its own.");
		assertTrue(errors.isEmpty(), "A shared uid is no error: " + errors);
	}

	/** Plan step 6: an equal body reached over two paths (offering and service specification) is decided once. */
	@ParameterizedTest(name = "permitted: {0}")
	@ValueSource(booleans = {true, false})
	public void equalBodiesOnTwoPathsMakeOnePdpCall(boolean permitted) throws Exception {
		if (permitted) {
			pdp().permit(SERVICE_POLICY_UID, IDENTITY_A);
		}
		Map<String, Object> policy = servicePolicy(SERVICE_POLICY_UID);
		ServiceSpecification service = createServiceSpecification(policy, ServiceBinding.TOP_LEVEL);
		String specificationId = createProductSpecification(service, null, List.of());
		String offeringId = AccessPolicyTestSupport.storeOffering(entityRepository, OFFERING_NAME, offering -> {
			offering.setProductSpecification(new ProductSpecificationRef(specificationId));
			return withTopLevelPolicy(offering, policy);
		});

		assertEquals(permitted ? HttpStatus.OK : HttpStatus.NOT_FOUND, get(offeringPath(offeringId), Caller.A)
				.getStatus(), "The shared body must decide the read.");
		assertEquals(1, pdp().requestCount(SERVICE_POLICY_UID, IDENTITY_A),
				"An equal body on the offering and the service specification must reach the PDP once.");
		assertEquals(1, pdp().requestCount(), "No other policy is in the chain.");
	}

	@Test
	public void restrictedSpecificationStaysResolvableToTheWalk() throws Exception {
		// the offering carries no relatedParty, so the entity rule stands in for "the forwarded offering is A's"
		pdp().permitRelatedParty(OWNER_POLICY_UID, PROVIDER_ROLE, PARTY_B, IDENTITY_B);
		ServiceSpecification service = createServiceSpecification(null);
		String specificationId = createProductSpecification(service, AccessPolicyTestSupport.ownerPolicy(jsonMapper),
				List.of(party(PARTY_B, PROVIDER_ROLE)));
		String offeringId = createOffering(specificationId, false);
		pdp().permitEntity(OWNER_POLICY_UID, offeringId, IDENTITY_A);

		assertEquals(HttpStatus.OK, get(offeringPath(offeringId), Caller.A).getStatus(),
				"The inherited policy, evaluated against A's offering, must admit A.");
		// the default decision admits a read with no policy, so only the forwarded request shows the walk kept P
		List<String> forwarded = pdp().forwardedEntityIds(OWNER_POLICY_UID, IDENTITY_A);
		assertTrue(forwarded.contains(offeringId),
				"The inherited policy must reach the PDP with the offering as the entity: " + forwarded);
		assertFalse(forwarded.contains(specificationId),
				"The offering read must not forward the specification that carries the policy: " + forwarded);
		assertEquals(HttpStatus.NOT_FOUND, get(specificationPath(specificationId), Caller.A).getStatus(),
				"A must not find B's specification.");
		assertEquals(HttpStatus.OK, get(specificationPath(specificationId), Caller.B).getStatus(),
				"B must read its own specification.");
		// B, the spec's owner, on the offering needs the spec's relatedParty resolved, which is the PAP's job, not
		// this API's (AP-11 criterion 4), so the stub cannot answer it here
	}

	@ParameterizedTest(name = "inherited policy permitted: {0}")
	@ValueSource(booleans = {false, true})
	public void decisionCoversTheUnionOfOwnAndInheritedPolicies(boolean inheritedPermitted) throws Exception {
		pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A);
		if (inheritedPermitted) {
			pdp().permit(SERVICE_POLICY_UID, IDENTITY_A);
		}
		Chain chain = chain(servicePolicy(SERVICE_POLICY_UID), true);

		HttpResponse<String> read = getOffering(chain, Caller.A);

		assertEquals(inheritedPermitted ? HttpStatus.OK : HttpStatus.NOT_FOUND, read.getStatus(),
				"Every policy in the union must permit the read.");
		if (inheritedPermitted) {
			assertEquals(1, pdp().requestCount(UC1_ACCESS_POLICY_UID, IDENTITY_A), "The own policy must be asked.");
			assertEquals(1, pdp().requestCount(SERVICE_POLICY_UID, IDENTITY_A), "The inherited policy must be asked.");
		}
	}

	/** A direct repository write evicts through the decorator, which covers the same-process ({@code all-in-one}) path only. */
	@Test
	public void changedServicePolicyIsSeenWithoutWaitingForTheTtl() throws Exception {
		pdp().permit(CHANGED_SERVICE_POLICY_UID, IDENTITY_A);
		Chain chain = chain(servicePolicy(SERVICE_POLICY_UID), false);
		assertEquals(HttpStatus.NOT_FOUND, getOffering(chain, Caller.A).getStatus(),
				"The original service policy must hide the offering.");

		ServiceSpecification service = chain.service();
		service.setSpecCharacteristic(List.of(serviceCharacteristic(servicePolicy(CHANGED_SERVICE_POLICY_UID))));
		entityRepository.updateDomainEntity(service.getId().toString(), service).block();

		assertEquals(HttpStatus.OK, getOffering(chain, Caller.A).getStatus(),
				"The changed service policy must decide the next read.");
	}

	/** The TMForum API write path: the committed write evicts the specification's node through the change listener. */
	@ParameterizedTest(name = "{0}")
	@EnumSource(SpecificationWrite.class)
	public void apiWriteOnAComposedSpecificationIsSeenWithoutWaitingForTheTtl(SpecificationWrite write)
			throws Exception {
		pdp().permit(SPECIFICATION_POLICY_UID, IDENTITY_B);
		Map<String, Object> policy = servicePolicy(SPECIFICATION_POLICY_UID);
		ServiceSpecification service = createServiceSpecification(null);
		String specificationId = createProductSpecification(service,
				write == SpecificationWrite.DELETE ? policy : null, List.of());
		String offeringId = createOffering(specificationId, false);
		assertEquals(write.readBefore, get(offeringPath(offeringId), Caller.A).getStatus(),
				"A's read before the write must reflect the specification's policy.");

		MutableHttpRequest<?> request = switch (write) {
			case PATCH -> HttpRequest.PATCH(specificationPath(specificationId), policyPatch(policy).toString());
			case DELETE -> HttpRequest.DELETE(specificationPath(specificationId));
		};
		HttpResponse<String> written = callAndCatch(() -> httpClient.toBlocking()
				.exchange(request.bearerAuth(Caller.B.token), String.class));
		assertEquals(write.writeStatus, written.getStatus(), "B's write must succeed: " + written.body());

		assertEquals(write.readAfter, get(offeringPath(offeringId), Caller.A).getStatus(),
				"The write must decide A's next read of the offering.");
	}

	@Test
	public void deletedServiceSpecificationLeavesNoLockout() throws Exception {
		Chain chain = chain(servicePolicy(SERVICE_POLICY_UID), false);
		assertEquals(HttpStatus.NOT_FOUND, getOffering(chain, Caller.A).getStatus(),
				"The service policy must hide the offering while the service exists.");

		entityRepository.deleteDomainEntity(chain.service().getId()).block();
		pdp().reset();

		for (Caller caller : Caller.values()) {
			assertEquals(HttpStatus.OK, getOffering(chain, caller).getStatus(),
					"A deleted service must not lock " + caller + " out of the offering.");
		}
		assertEquals(0, pdp().requestCount(), "Nothing left in the chain carries a policy to ask about.");
	}

	private Chain chain(Map<String, Object> servicePolicy, boolean offeringTerm) {
		return chain(servicePolicy, ServiceBinding.CHARACTERISTIC, offeringTerm);
	}

	private Chain chain(Map<String, Object> servicePolicy, ServiceBinding binding, boolean offeringTerm) {
		ServiceSpecification service = createServiceSpecification(servicePolicy, binding);
		String specificationId = createProductSpecification(service, null, List.of());
		return new Chain(service, specificationId, createOffering(specificationId, offeringTerm));
	}

	/** Stores a service specification through the repository; product-catalog serves no service API. */
	private ServiceSpecification createServiceSpecification(Map<String, Object> policy) {
		return createServiceSpecification(policy, ServiceBinding.CHARACTERISTIC);
	}

	private ServiceSpecification createServiceSpecification(Map<String, Object> policy, ServiceBinding binding) {
		ServiceSpecification service = new ServiceSpecification(UUID.randomUUID().toString());
		service.setName("AP-11 service");
		if (policy != null) {
			switch (binding) {
				case TOP_LEVEL -> withTopLevelPolicy(service, policy);
				case CHARACTERISTIC -> service.setSpecCharacteristic(List.of(serviceCharacteristic(policy)));
			}
		}
		entityRepository.createDomainEntity(service).block();
		return service;
	}

	/** Sets {@code policy} as the entity's own top-level {@code accessPolicy}, as a POST with the AP-24 schema would. */
	private static <T extends Entity> T withTopLevelPolicy(T entity, Map<String, Object> policy) {
		entity.setAtSchemaLocation(ACCESS_POLICY_SCHEMA_LOCATION);
		entity.addAdditionalProperties(PolicyValues.ACCESS_POLICY, policy);
		return entity;
	}

	private String createProductSpecification(ServiceSpecification service, Map<String, Object> policy,
			List<RelatedParty> parties) {
		return AccessPolicyTestSupport.createSpecification(entityRepository, SPECIFICATION_NAME, policy, parties,
				List.of(new ServiceSpecificationRef(service.getId().toString())));
	}

	/**
	 * Stores an offering on {@code specificationId}, with the UC-1 term when {@code withTerm}; returns its id. Through
	 * the repository, since a POST would have the reference to a specification the caller may not read rejected.
	 */
	private String createOffering(String specificationId, boolean withTerm) {
		return AccessPolicyTestSupport.storeOffering(entityRepository, OFFERING_NAME, offering -> {
			offering.setProductSpecification(new ProductSpecificationRef(specificationId));
			if (withTerm) {
				offering.setProductOfferingTerm(List.of(AccessPolicyTestSupport.uc1DomainTerm(jsonMapper)));
			}
			return offering;
		});
	}

	/** A PATCH body putting {@code policy} on a product specification. */
	private ObjectNode policyPatch(Map<String, Object> policy) {
		ObjectNode value = JsonNodeFactory.instance.objectNode().put(IS_DEFAULT, true);
		value.set(VALUE, jsonMapper.valueToTree(policy));
		ObjectNode characteristic = JsonNodeFactory.instance.objectNode()
				.put(NAME, POLICY_CHARACTERISTIC_NAME)
				.put(VALUE_TYPE, CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
		characteristic.putArray(PRODUCT_SPEC_CHARACTERISTIC_VALUE).add(value);
		ObjectNode patch = JsonNodeFactory.instance.objectNode();
		patch.putArray(PRODUCT_SPEC_CHARACTERISTIC).add(characteristic);
		return patch;
	}

	private static CharacteristicSpecification serviceCharacteristic(Map<String, Object> policy) {
		CharacteristicSpecification characteristic = new CharacteristicSpecification();
		characteristic.setName(POLICY_CHARACTERISTIC_NAME);
		characteristic.setValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
		characteristic.setCharacteristicValueSpecification(List.of(AccessPolicyTestSupport.policyValue(policy)));
		return characteristic;
	}

	/** The UC-6 service policy under {@code uid}. */
	private Map<String, Object> servicePolicy(String uid) {
		ObjectNode policy = (ObjectNode) fixture(UC6_POLICY_FIXTURE);
		policy.put(POLICY_ID, uid).put(POLICY_UID, uid);
		return jsonMapper.convertValue(policy, Map.class);
	}

	private HttpResponse<String> getOffering(Chain chain, Caller caller) throws Exception {
		return get(offeringPath(chain.offeringId()), caller);
	}

	private HttpResponse<String> get(String path, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path).bearerAuth(caller.token), String.class));
	}

	/** The ERROR messages the resolver logs while {@code call} runs. */
	private static List<String> errorsLogged(Executable call) throws Throwable {
		Logger logger = (Logger) LoggerFactory.getLogger(PolicyResolver.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			call.execute();
		} finally {
			logger.detachAppender(appender);
		}
		return appender.list.stream()
				.filter(event -> event.getLevel() == Level.ERROR)
				.map(ILoggingEvent::getFormattedMessage)
				.toList();
	}

	private static String offeringPath(String id) {
		return PRODUCT_OFFERING_PATH + "/" + id;
	}

	private static String specificationPath(String id) {
		return PRODUCT_SPECIFICATION_PATH + "/" + id;
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}
}
