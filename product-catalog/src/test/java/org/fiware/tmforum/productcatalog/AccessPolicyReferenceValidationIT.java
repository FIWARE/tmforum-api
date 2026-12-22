package org.fiware.tmforum.productcatalog;

import io.github.wistefan.mapping.UnmappedProperty;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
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
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPrice;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.fiware.tmforum.common.validation.ReferenceValidationService.REFERENCES_METRIC;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.RESULT_RESOLVED;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.RESULT_SKIPPED;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.RESULT_TAG;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.RESULT_UNRESOLVED;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.SCOPE_EXTERNAL;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.SCOPE_LOCAL;
import static org.fiware.tmforum.common.validation.ReferenceValidationService.SCOPE_TAG;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.party;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-9 (D2): reference validation reads through the policy decorator of the reference port, so a reference to an
 * entity the caller may not read answers exactly like one to an unknown id, on POST and PATCH alike: same status, same
 * body apart from the id, no version label, the same metric. A is permitted by the UC-1 access policy and B denied, so
 * one stored entity is the permitted target for A and the hidden one for B. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = "references.external-hosts", value = AccessPolicyReferenceValidationIT.EXTERNAL_HOST)
// the module's test config turns metrics off, which leaves ReferenceValidationService without a registry
@Property(name = "micronaut.metrics.enabled", value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyReferenceValidationIT extends AbstractApiIT implements TestPropertyProvider {

	static final String EXTERNAL_HOST = "external-tmf.example.org";

	private static final String EXTERNAL_OFFERING_URL = "https://" + EXTERNAL_HOST
			+ "/tmf-api/productCatalog/v4/productOffering/";
	private static final String CLEANED_TYPES = String.join(",", ProductOffering.TYPE_PRODUCT_OFFERING,
			ProductSpecification.TYPE_PRODUCT_SPECIFICATION, Category.TYPE_CATEGORY,
			ProductOfferingPrice.TYPE_PRODUCT_OFFERING_PRICE);
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String STUB_DENY_REASON = "stub: denied by the IT";
	private static final String OWNER_POLICY_UID = "https://mp-operation.org/policy/specification/compute/owner";
	private static final String PROVIDER_ROLE = "provider";
	private static final String PROVIDER_PARTY = "urn:ngsi-ld:organization:provider-a";

	private static final String CURRENT_VERSION = "1.0";
	private static final String WRONG_VERSION = "2.0";
	private static final String VERSION_MISMATCH = "Reference version mismatch";
	private static final String MISMATCH_WORD = "mismatch";
	private static final String ID_PLACEHOLDER = "<id>";
	/** Every NGSI-LD id the bodies carry: the referenced one and the offering being created or patched. */
	private static final Pattern NGSI_LD_ID = Pattern.compile("urn:ngsi-ld:[a-z-]+:[0-9a-fA-F-]{36}");

	private static final String OFFERING_NAME = "Referencing offering";
	private static final String TARGET_NAME = "Reference target";
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String HREF = "href";
	private static final String VERSION = "version";
	private static final String BUNDLED_PRODUCT_OFFERING_FIELD = "bundledProductOffering";
	private static final String PRODUCT_SPECIFICATION_FIELD = "productSpecification";
	private static final String CATEGORY_FIELD = "category";
	private static final String PRODUCT_OFFERING_PRICE_FIELD = "productOfferingPrice";
	private static final int HIDDEN_TARGETS = 3;

	/** The permitted and the denied subject of the UC-1 access policy. */
	enum Caller {
		A(IDENTITY_A), B(IDENTITY_B);

		private final String identity;
		private final String token;

		Caller(String identity) {
			this.identity = identity;
			this.token = AccessPolicyTestSupport.token(identity);
		}
	}

	/** The request that carries the reference; a PATCH targets an unpoliced offering anyone may patch. */
	enum Operation {
		POST(HttpStatus.CREATED), PATCH(HttpStatus.OK);

		private final HttpStatus success;

		Operation(HttpStatus success) {
			this.success = success;
		}
	}

	/** A governed slot, the target type it references and the pin, if any. */
	enum Probe {
		BUNDLED_OFFERING(Target.OFFERING, null),
		SPECIFICATION_CURRENT(Target.SPECIFICATION, CURRENT_VERSION),
		SPECIFICATION_WRONG(Target.SPECIFICATION, WRONG_VERSION),
		CATEGORY_CURRENT(Target.CATEGORY, CURRENT_VERSION),
		CATEGORY_WRONG(Target.CATEGORY, WRONG_VERSION);

		private final Target target;
		private final String pin;

		Probe(Target target, String pin) {
			this.target = target;
			this.pin = pin;
		}

		boolean pinsAnotherVersion() {
			return WRONG_VERSION.equals(pin);
		}
	}

	/** The referenced types, their slot on the offering and how an unknown id of the type looks. */
	enum Target {
		OFFERING(ProductOffering.TYPE_PRODUCT_OFFERING, BUNDLED_PRODUCT_OFFERING_FIELD, true,
				ProductOffering::getBundledProductOffering),
		SPECIFICATION(ProductSpecification.TYPE_PRODUCT_SPECIFICATION, PRODUCT_SPECIFICATION_FIELD, false,
				ProductOffering::getProductSpecification),
		CATEGORY(Category.TYPE_CATEGORY, CATEGORY_FIELD, true, ProductOffering::getCategory),
		PRICE(ProductOfferingPrice.TYPE_PRODUCT_OFFERING_PRICE, PRODUCT_OFFERING_PRICE_FIELD, true,
				ProductOffering::getProductOfferingPrice);

		private final String type;
		private final String slot;
		private final boolean list;
		private final Function<ProductOffering, Object> stored;

		Target(String type, String slot, boolean list, Function<ProductOffering, Object> stored) {
			this.type = type;
			this.slot = slot;
			this.list = list;
			this.stored = stored;
		}

		String unknownId() {
			return "urn:ngsi-ld:" + type + ":" + UUID.randomUUID();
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
	private MeterRegistry meterRegistry;
	// the adapter, so fixtures are stored and read back without a decision
	@Inject
	@StorageAdapter
	private EntityRepository entityRepository;

	public AccessPolicyReferenceValidationIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return CLEANED_TYPES;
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
		pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A)
				.deny(UC1_ACCESS_POLICY_UID, IDENTITY_B, STUB_DENY_REASON)
				.permitRelatedParty(OWNER_POLICY_UID, PROVIDER_ROLE, PROVIDER_PARTY, IDENTITY_A);
	}

	/**
	 * A hidden target answers like an unknown id, version pins included, and is neither confirmed by
	 * "version mismatch" nor by its current version. The same reference from A behaves as without policies.
	 */
	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("probes")
	public void hiddenTargetAnswersLikeAnUnknownId(Operation operation, Probe probe) throws Exception {
		String target = createTarget(probe.target, uc1Policy());

		String patched = operation == Operation.PATCH ? createUnpolicedOffering() : null;
		HttpResponse<String> hidden = send(operation, patched, reference(probe.target, target, probe.pin, false),
				Caller.B);
		long hiddenDecisions = pdp().requestCount(UC1_ACCESS_POLICY_UID, IDENTITY_B);
		HttpResponse<String> unknown = send(operation, patched,
				reference(probe.target, probe.target.unknownId(), probe.pin, false), Caller.B);

		assertEquals(HttpStatus.BAD_REQUEST, hidden.getStatus(), "A hidden target must not resolve: " + hidden.body());
		assertEquals(HttpStatus.BAD_REQUEST, unknown.getStatus(), "An unknown id must not resolve: " + unknown.body());
		assertEquals(normalized(unknown), normalized(hidden), "A hidden target must answer the body of an unknown id.");
		assertFalse(hidden.body().contains(MISMATCH_WORD), "No version mismatch may confirm it: " + hidden.body());
		assertFalse(hidden.body().contains(CURRENT_VERSION), "No current version may leak: " + hidden.body());
		// a lost request would let the reference pass through without a decision, which this count rules out
		assertTrue(hiddenDecisions >= 1, "The hidden reference must have been decided for B.");
		if (patched != null) {
			assertNothingWritten(patched, probe.target);
		}

		HttpResponse<String> permitted = send(operation, patched, reference(probe.target, target, probe.pin, false),
				Caller.A);

		if (probe.pinsAnotherVersion()) {
			assertEquals(HttpStatus.BAD_REQUEST, permitted.getStatus(), permitted.body());
			assertTrue(permitted.body().contains(VERSION_MISMATCH) && permitted.body().contains(CURRENT_VERSION),
					"A wrong pin to a permitted target is a mismatch naming the current version: " + permitted.body());
		} else {
			assertEquals(operation.success, permitted.getStatus(), "A permitted target must resolve: "
					+ permitted.body());
		}
	}

	static Stream<Arguments> probes() {
		return Arrays.stream(Operation.values())
				.flatMap(operation -> Arrays.stream(Probe.values()).map(probe -> Arguments.of(operation, probe)));
	}

	/**
	 * The {@code tmforum.references} count of a hidden reference is that of an unknown id, locally
	 * and under an external href; an ungoverned reference never reaches the PDP and counts as before, external included.
	 */
	@ParameterizedTest(name = "{0}")
	@EnumSource(MetricCase.class)
	public void referenceIsCountedLikeItsVisibleState(MetricCase metricCase) throws Exception {
		String id = switch (metricCase.stored) {
			case NONE -> metricCase.target.unknownId();
			case POLICED -> createTarget(metricCase.target, uc1Policy());
			case UNPOLICED -> createTarget(metricCase.target, null);
		};
		Map<String, Double> before = counts();

		HttpResponse<String> response = send(Operation.POST, null,
				reference(metricCase.target, id, null, metricCase.external), metricCase.caller);

		assertEquals(metricCase.status, response.getStatus(), response.body());
		Map<String, Double> expected = new HashMap<>(before);
		expected.merge(key(metricCase.scope, metricCase.result), 1.0, Double::sum);
		assertEquals(expected, counts(), "Exactly the expected count must move.");
		if (metricCase.stored == StoredAs.UNPOLICED) {
			assertEquals(0, pdp().requestCount(), "An ungoverned reference must not reach the PDP.");
		}
	}

	enum StoredAs {NONE, POLICED, UNPOLICED}

	/** One reference, who sends it and where it must be counted. */
	enum MetricCase {
		PERMITTED(Caller.A, Target.OFFERING, StoredAs.POLICED, false, HttpStatus.CREATED, SCOPE_LOCAL,
				RESULT_RESOLVED),
		HIDDEN(Caller.B, Target.OFFERING, StoredAs.POLICED, false, HttpStatus.BAD_REQUEST, SCOPE_LOCAL,
				RESULT_UNRESOLVED),
		UNKNOWN(Caller.B, Target.OFFERING, StoredAs.NONE, false, HttpStatus.BAD_REQUEST, SCOPE_LOCAL,
				RESULT_UNRESOLVED),
		UNGOVERNED(Caller.B, Target.PRICE, StoredAs.UNPOLICED, false, HttpStatus.CREATED, SCOPE_LOCAL,
				RESULT_RESOLVED),
		UNGOVERNED_UNKNOWN(Caller.B, Target.PRICE, StoredAs.NONE, false, HttpStatus.BAD_REQUEST, SCOPE_LOCAL,
				RESULT_UNRESOLVED),
		// a governed id is validated as local under any href, so an external one hides and skips nothing (AP-9)
		HIDDEN_EXTERNAL(Caller.B, Target.OFFERING, StoredAs.POLICED, true, HttpStatus.BAD_REQUEST, SCOPE_LOCAL,
				RESULT_UNRESOLVED),
		UNKNOWN_EXTERNAL(Caller.B, Target.OFFERING, StoredAs.NONE, true, HttpStatus.BAD_REQUEST, SCOPE_LOCAL,
				RESULT_UNRESOLVED),
		PERMITTED_EXTERNAL(Caller.A, Target.OFFERING, StoredAs.POLICED, true, HttpStatus.CREATED, SCOPE_LOCAL,
				RESULT_RESOLVED),
		UNGOVERNED_UNKNOWN_EXTERNAL(Caller.B, Target.PRICE, StoredAs.NONE, true, HttpStatus.CREATED, SCOPE_EXTERNAL,
				RESULT_SKIPPED);

		private final Caller caller;
		private final Target target;
		private final StoredAs stored;
		private final boolean external;
		private final HttpStatus status;
		private final String scope;
		private final String result;

		MetricCase(Caller caller, Target target, StoredAs stored, boolean external, HttpStatus status, String scope,
				String result) {
			this.caller = caller;
			this.target = target;
			this.stored = stored;
			this.external = external;
			this.status = status;
			this.scope = scope;
			this.result = result;
		}
	}

	/**
	 * Valid only for the UC-1 policy, which constrains the subject alone (no owner clause, no
	 * {@code odrl:target}): its decision key leaves the resource out. A resource-constrained policy is decided once
	 * per referenced entity, so do not reuse this assertion with another fixture.
	 */
	@ParameterizedTest(name = "{0}")
	@EnumSource(Caller.class)
	public void referencesSharingAPolicyCostOneDecisionPerSubject(Caller caller) throws Exception {
		ObjectNode body = JsonNodeFactory.instance.objectNode().put(NAME, OFFERING_NAME);
		ArrayNode bundled = body.putArray(BUNDLED_PRODUCT_OFFERING_FIELD);
		for (int i = 0; i < HIDDEN_TARGETS; i++) {
			bundled.addObject().put(ID, createTarget(Target.OFFERING, uc1Policy()));
		}
		body.putArray(CATEGORY_FIELD).addObject().put(ID, createTarget(Target.CATEGORY, uc1Policy()));
		HttpStatus expected = caller == Caller.A ? HttpStatus.CREATED : HttpStatus.BAD_REQUEST;

		assertEquals(expected, post(body, caller).getStatus());
		assertEquals(1, pdp().requestCount(UC1_ACCESS_POLICY_UID, caller.identity),
				"References sharing a subject-side policy must cost one decision per subject.");

		assertEquals(expected, post(body, caller).getStatus());
		assertEquals(1, pdp().requestCount(UC1_ACCESS_POLICY_UID, caller.identity),
				"A repeated POST within the decision TTL must not ask the PDP again.");
	}

	/** The owning party may reference its own specification that hides from everyone else. */
	@Test
	public void ownerReferencesItsHiddenSpecification() throws Exception {
		String owned = AccessPolicyTestSupport.createOwnedSpecification(entityRepository, jsonMapper, TARGET_NAME,
				List.of(party(PROVIDER_PARTY, PROVIDER_ROLE)));

		HttpResponse<String> owner = send(Operation.POST, null, reference(Target.SPECIFICATION, owned, null, false),
				Caller.A);
		HttpResponse<String> other = send(Operation.POST, null, reference(Target.SPECIFICATION, owned, null, false),
				Caller.B);
		HttpResponse<String> unknown = send(Operation.POST, null,
				reference(Target.SPECIFICATION, Target.SPECIFICATION.unknownId(), null, false), Caller.B);

		assertEquals(HttpStatus.CREATED, owner.getStatus(), "The owner must reference its specification: "
				+ owner.body());
		assertEquals(HttpStatus.BAD_REQUEST, other.getStatus(), other.body());
		assertEquals(normalized(unknown), normalized(other), "To others it must look like an unknown id.");
	}

	private String createTarget(Target target, Map<String, Object> policy) {
		return switch (target) {
			case OFFERING -> {
				ProductOffering offering = new ProductOffering(UUID.randomUUID().toString());
				offering.setName(TARGET_NAME);
				offering.setVersion(CURRENT_VERSION);
				if (policy != null) {
					ProductOfferingTerm term = new ProductOfferingTerm();
					term.setName(TARGET_NAME);
					term.setAdditionalProperties(new ArrayList<>(
							List.of(new UnmappedProperty(PolicyValues.ACCESS_POLICY, policy))));
					offering.setProductOfferingTerm(List.of(term));
				}
				yield store(offering, offering.getId());
			}
			case SPECIFICATION -> {
				ProductSpecification specification = AccessPolicyTestSupport.specification(TARGET_NAME, policy,
						List.of(), List.of());
				specification.setVersion(CURRENT_VERSION);
				yield store(specification, specification.getId());
			}
			case CATEGORY -> {
				Category category = new Category(UUID.randomUUID().toString());
				category.setName(TARGET_NAME);
				category.setVersion(CURRENT_VERSION);
				if (policy != null) {
					category.addAdditionalProperties(PolicyValues.ACCESS_POLICY, policy);
				}
				yield store(category, category.getId());
			}
			case PRICE -> {
				ProductOfferingPrice price = new ProductOfferingPrice(UUID.randomUUID().toString());
				price.setName(TARGET_NAME);
				yield store(price, price.getId());
			}
		};
	}

	private String store(Object entity, URI id) {
		entityRepository.createDomainEntity(entity).block();
		return id.toString();
	}

	private String createUnpolicedOffering() {
		ProductOffering offering = new ProductOffering(UUID.randomUUID().toString());
		offering.setName(OFFERING_NAME);
		return store(offering, offering.getId());
	}

	// a fresh map per entity, so no write path can alter the policy another entity carries
	private Map<String, Object> uc1Policy() {
		return jsonMapper.convertValue(AccessPolicyTestSupport.uc1Term().get(PolicyValues.ACCESS_POLICY), Map.class);
	}

	private ObjectNode reference(Target target, String id, String pin, boolean external) {
		ObjectNode ref = JsonNodeFactory.instance.objectNode().put(ID, id);
		if (pin != null) {
			ref.put(VERSION, pin);
		}
		if (external) {
			ref.put(HREF, EXTERNAL_OFFERING_URL + id);
		}
		ObjectNode body = JsonNodeFactory.instance.objectNode();
		if (target.list) {
			body.putArray(target.slot).add(ref);
		} else {
			body.set(target.slot, ref);
		}
		return body;
	}

	private HttpResponse<String> send(Operation operation, String patched, ObjectNode references, Caller caller)
			throws Exception {
		return switch (operation) {
			case POST -> post(references.put(NAME, OFFERING_NAME), caller);
			case PATCH -> callAndCatch(() -> httpClient.toBlocking().exchange(
					authorize(HttpRequest.PATCH(PRODUCT_OFFERING_PATH + "/" + patched, references.toString()), caller),
					String.class));
		};
	}

	private HttpResponse<String> post(ObjectNode body, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking().exchange(
				authorize(HttpRequest.POST(PRODUCT_OFFERING_PATH, body.toString()), caller), String.class));
	}

	private void assertNothingWritten(String patched, Target target) {
		ProductOffering stored = entityRepository.get(URI.create(patched), ProductOffering.class).block();
		Object value = target.stored.apply(stored);
		assertTrue(value == null || value instanceof List<?> list && list.isEmpty(),
				"The rejected PATCH must not be written, but stored " + value);
	}

	private Map<String, Double> counts() {
		Map<String, Double> counts = new HashMap<>();
		for (String scope : List.of(SCOPE_LOCAL, SCOPE_EXTERNAL)) {
			for (String result : List.of(RESULT_RESOLVED, RESULT_UNRESOLVED, RESULT_SKIPPED)) {
				Counter counter = meterRegistry.find(REFERENCES_METRIC).tags(SCOPE_TAG, scope, RESULT_TAG, result)
						.counter();
				counts.put(key(scope, result), counter == null ? 0.0 : counter.count());
			}
		}
		return counts;
	}

	private static String key(String scope, String result) {
		return scope + "/" + result;
	}

	private static String normalized(HttpResponse<String> response) {
		return NGSI_LD_ID.matcher(response.getBody(String.class).orElse("")).replaceAll(ID_PLACEHOLDER);
	}

	private static <T> MutableHttpRequest<T> authorize(MutableHttpRequest<T> request, Caller caller) {
		return request.bearerAuth(caller.token);
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}
}
