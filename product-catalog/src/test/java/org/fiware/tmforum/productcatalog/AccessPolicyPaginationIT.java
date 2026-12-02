package org.fiware.tmforum.productcatalog;

import io.micronaut.context.annotation.Property;
import io.micronaut.context.env.Environment;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.CommonConstants;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_TERM;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.uc1Term;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * AP-12, the body half of UC-12: a list refills its pages, so {@code offset} and {@code limit} index the entities the
 * caller may read. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyPaginationIT extends AbstractApiIT implements TestPropertyProvider {

	/** A policy the PDP permits to both identities. */
	private static final String OPEN_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/open";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";

	private static final int OFFERING_COUNT = 25;
	/** Every offering whose index modulo this falls into {@link #DENIED_SLOTS} is denied to B: 40 %. */
	private static final int FIXTURE_CYCLE = 5;
	private static final Set<Integer> DENIED_SLOTS = Set.of(0, 2);
	private static final int OPEN_POLICY_SLOT = 1;
	/** {@code LIMIT_ABOVE_BROKER_CAP × overfetch-factor} exceeds the brokers' page cap of 1000. */
	private static final int LIMIT_ABOVE_BROKER_CAP = 300;
	private static final int SORTED_PAGE_SIZE = 4;

	private static final String DESCRIPTION = "description";
	private static final String NAME_FORMAT = "ap12-%03d";
	/** Descending, so the sorted order is the reverse of {@link #NAME_FORMAT}'s creation order. */
	private static final String SORT_BY_NAME_DESCENDING = "-name";
	private static final String ID = "id";
	private static final String POLICY_UID = "odrl:uid";
	private static final String RESULT_COUNT_HEADER = "X-Result-Count";
	private static final String CATEGORY_PATH = "/category";
	private static final String TYPE = "type";

	/** Keeps the lists clear of other tests' offerings. */
	private final String runTag = "ap12" + UUID.randomUUID().toString().replace("-", "");
	private AccessPolicyTestSupport support;
	private List<String> allIds;
	private Set<String> deniedToB;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	private Environment environment;

	public AccessPolicyPaginationIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return ProductOffering.TYPE_PRODUCT_OFFERING;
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

	// replaces the per-test cleanup: every case pages the same fixture, which the next IT class's cleanup removes
	@BeforeEach
	@Override
	public void cleanUp() {
		if (allIds != null) {
			return;
		}
		super.cleanUp();
		support.pdp().reset();
		support.pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A)
				.deny(UC1_ACCESS_POLICY_UID, IDENTITY_B, STUB_DENY_REASON)
				.permit(OPEN_POLICY_UID, IDENTITY_A)
				.permit(OPEN_POLICY_UID, IDENTITY_B);
		allIds = new ArrayList<>();
		deniedToB = new HashSet<>();
		for (int i = 0; i < OFFERING_COUNT; i++) {
			String id = createOffering(i);
			allIds.add(id);
			if (DENIED_SLOTS.contains(i % FIXTURE_CYCLE)) {
				deniedToB.add(id);
			}
		}
	}

	@ParameterizedTest(name = "limit={0}")
	@ValueSource(ints = {1, 5, 7})
	public void pagesIndexThePermittedSubsequence(int limit) throws Exception {
		Set<String> permitted = permittedToB();
		List<String> paged = new ArrayList<>();

		for (int offset = 0; offset < permitted.size(); offset += limit) {
			HttpResponse<String> page = list(TOKEN_B, filter() + "&offset=" + offset + "&limit=" + limit);
			List<String> ids = ids(page);
			int expectedSize = Math.min(limit, permitted.size() - offset);

			assertEquals(HttpStatus.OK, page.getStatus(), "offset " + offset);
			assertEquals(expectedSize, ids.size(), "Every page but the last must be full, offset " + offset);
			assertEquals(String.valueOf(expectedSize), page.header(RESULT_COUNT_HEADER), "offset " + offset);
			ids.forEach(id -> assertTrue(permitted.contains(id), "A denied or foreign offering was listed: " + id));
			paged.addAll(ids);
		}

		assertEquals(paged.size(), new HashSet<>(paged).size(), "No offering may show up on two pages.");
		assertEquals(permitted, Set.copyOf(paged), "The pages must join to the permitted set.");
	}

	/**
	 * The refilled list has no total yet, so the page answers 200. AP-13 brings a total back, and then
	 * {@code PaginationFilter.isPartial} answers this page with 206.
	 */
	@ParameterizedTest(name = "offset=permitted+{0}")
	@ValueSource(ints = {0, 1, OFFERING_COUNT})
	public void pagePastThePermittedCountIsEmpty(int beyond) throws Exception {
		int offset = permittedToB().size() + beyond;

		HttpResponse<String> page = list(TOKEN_B, filter() + "&offset=" + offset + "&limit=" + FIXTURE_CYCLE);

		assertEquals(HttpStatus.OK, page.getStatus(), page.body());
		assertEquals(List.of(), ids(page));
		assertEquals("0", page.header(RESULT_COUNT_HEADER));
	}

	@Test
	public void permittedSubjectSeesEveryOffering() throws Exception {
		HttpResponse<String> page = list(TOKEN_A, filter() + "&limit=" + OFFERING_COUNT);

		assertEquals(HttpStatus.OK, page.getStatus(), page.body());
		assertEquals(Set.copyOf(allIds), Set.copyOf(ids(page)), "A must see every offering.");
	}

	/**
	 * Storage maps every listed document into the endpoint's class, so offerings listed through the ungoverned
	 * category endpoint would pass the policy undecided. QueryParser makes {@code type} an extension-attribute filter
	 * for every domain class, which no category matches. Should it ever route {@code type} to the listed types,
	 * AbstractApiController#narrowTypes answers 400 and this test fails, so the change is reviewed.
	 */
	@Test
	public void aTypeFilterIsAnAttributeFilterAndListsNoOfferingAsACategory() throws Exception {
		HttpResponse<String> page = callAndCatch(() -> httpClient.toBlocking().exchange(HttpRequest.GET(CATEGORY_PATH
				+ "?" + TYPE + "=" + ProductOffering.TYPE_PRODUCT_OFFERING + "&" + filter()).bearerAuth(TOKEN_B),
				String.class));

		assertEquals(HttpStatus.OK, page.getStatus(), page.body());
		assertEquals(List.of(), ids(page), "No offering may be listed as a category.");
	}

	/** The uncapped window would be 1200, which Orion-LD rejects with 400 and Scorpio with 403. */
	@Test
	public void windowStaysWithinTheBrokerPageCap() throws Exception {
		HttpResponse<String> page = list(TOKEN_B, filter() + "&limit=" + LIMIT_ABOVE_BROKER_CAP);

		assertEquals(HttpStatus.OK, page.getStatus(), page.body());
		List<String> ids = ids(page);
		assertEquals(permittedToB().size(), ids.size(), "B must get the whole permitted set.");
		assertEquals(permittedToB(), Set.copyOf(ids));
	}

	/**
	 * Filtering keeps the backend's order. Asserted on PostgreSQL only: both brokers ignore {@code orderBy}
	 * (KnownDeviation.SORT_IS_IGNORED, pending acceptance (ticket 0)).
	 */
	@Test
	public void refillKeepsTheSortOrder() throws Exception {
		assumeTrue(environment.getActiveNames().contains(CommonConstants.POSTGRESQL_ENVIRONMENT), "Only PostgreSQL sorts.");
		String sorted = filter() + "&sort=" + SORT_BY_NAME_DESCENDING;
		List<String> expected = ids(list(TOKEN_A, sorted + "&limit=" + OFFERING_COUNT)).stream()
				.filter(id -> !deniedToB.contains(id))
				.toList();
		// PostgreSQL's unsorted order is creation order, so only a reversed list shows the sort reached storage
		List<String> permittedInCreationOrder = allIds.stream().filter(id -> !deniedToB.contains(id)).toList();
		assertEquals(permittedInCreationOrder.reversed(), expected, "A's list must be sorted by name, descending.");

		List<String> paged = new ArrayList<>();
		for (int offset = 0; offset < expected.size(); offset += SORTED_PAGE_SIZE) {
			paged.addAll(ids(list(TOKEN_B, sorted + "&offset=" + offset + "&limit=" + SORTED_PAGE_SIZE)));
		}

		assertEquals(expected, paged, "The permitted pages must keep the sorted order.");
	}

	private String createOffering(int index) {
		int slot = index % FIXTURE_CYCLE;
		return AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, String.format(NAME_FORMAT, index),
				request -> request.bearerAuth(TOKEN_A), offering -> {
					offering.put(DESCRIPTION, runTag);
					if (DENIED_SLOTS.contains(slot)) {
						offering.putArray(PRODUCT_OFFERING_TERM).add(uc1Term());
					} else if (slot == OPEN_POLICY_SLOT) {
						offering.putArray(PRODUCT_OFFERING_TERM).add(openTerm());
					}
					return offering;
				});
	}

	// the UC-1 term under a policy both identities are permitted, the contract policy dropped
	private static ObjectNode openTerm() {
		ObjectNode term = uc1Term();
		term.remove(ProductOfferingPolicyCarrier.CONTRACT_POLICY);
		((ObjectNode) term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY)).put(POLICY_UID, OPEN_POLICY_UID);
		return term;
	}

	private Set<String> permittedToB() {
		Set<String> permitted = new HashSet<>(allIds);
		permitted.removeAll(deniedToB);
		return permitted;
	}

	private String filter() {
		return DESCRIPTION + "=" + URLEncoder.encode(runTag, StandardCharsets.UTF_8);
	}

	private HttpResponse<String> list(String token, String query) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(PRODUCT_OFFERING_PATH + "?" + query).bearerAuth(token), String.class));
	}

	private List<String> ids(HttpResponse<String> response) {
		JsonNode body = jsonMapper.readTree(response.body());
		assertTrue(body.isArray(), "The list must answer an array: " + response.body());
		List<String> ids = new ArrayList<>();
		body.forEach(entity -> ids.add(entity.get(ID).asString()));
		return ids;
	}
}
