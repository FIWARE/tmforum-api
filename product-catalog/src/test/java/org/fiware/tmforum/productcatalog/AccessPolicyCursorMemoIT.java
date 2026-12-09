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
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.CursorMemo;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.common.exception.ErrorDetails;
import org.fiware.tmforum.common.exception.ScanBudgetExhaustedExceptionHandler;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.BrokerOnly;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_TERM;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.uc1Term;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-19, the cursor memo: a sequential walk resumes each page where the previous one ended in storage, so pages past
 * {@code max-scan} storage entities are served, at about one window per page, until a governed write resets the walk.
 * Runs on every storage backend; only the broker-request count is broker-only.
 * <p>
 * The fixture denies B every second offering in the backend's list order, so page p ends at storage index
 * {@code 10p + 8}: a rescan from offset 0 reaches pages 0 and 1 (page 1 needs 19 reads), page 2 needs 29.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = AccessPolicyProperties.PREFIX + ".max-scan", value = "" + AccessPolicyCursorMemoIT.MAX_SCAN)
// exact would scan on to count the total, which the per-page request count must not see
@Property(name = AccessPolicyProperties.PREFIX + ".total-count", value = "OMIT")
// every memoised page must be served within min(ttl, decision-ttl) of the walk's page 0, so leave a slow node room
@Property(name = AccessPolicyProperties.PREFIX + ".cursor-memo.ttl", value = AccessPolicyCursorMemoIT.MEMO_LIFETIME)
@Property(name = AccessPolicyProperties.PREFIX + ".decision-ttl", value = AccessPolicyCursorMemoIT.MEMO_LIFETIME)
@Property(name = BrokerRequestRecorder.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyCursorMemoIT extends AbstractApiIT implements TestPropertyProvider {

	static final int MAX_SCAN = 20;
	static final String MEMO_LIFETIME = "5m";
	private static final int LIMIT = 5;
	/** Five times {@link #MAX_SCAN}, so most pages begin past it. */
	private static final int OFFERING_COUNT = 5 * MAX_SCAN;
	/** Every second offering in list order is permitted to B, starting with the first. */
	private static final int DENY_STRIDE = 2;
	private static final int PERMITTED_COUNT = OFFERING_COUNT / DENY_STRIDE;
	private static final int PAGE_COUNT = PERMITTED_COUNT / LIMIT;
	/** The last page a rescan from offset 0 can still fill within {@link #MAX_SCAN}. */
	private static final int LAST_PAGE_WITHIN_BUDGET = 1;
	/** Within reach of a rescan from offset 0. */
	private static final int PAGE_WITHIN_REACH = 1;
	/** Far past the reach of a rescan from offset 0. */
	private static final int PAGE_PAST_REACH = 5;
	/** Past {@link #MAX_SCAN} and off the walk's grid of multiples of {@link #LIMIT}, so no entry can serve it. */
	private static final int OFF_GRID_OFFSET = 17;
	/** One window, plus one in case a page's first window falls short. */
	private static final int MAX_LIST_REQUESTS_PER_PAGE = 2;

	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);
	/** A policy the PDP permits to both identities, so a late offering is permitted wherever it lands. */
	private static final String OPEN_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/memo-open";
	private static final String DESCRIPTION = "description";
	private static final String NAME_FORMAT = "ap19-memo-%03d";
	private static final String LATE_NAME = "ap19-memo-late";
	private static final String ID = "id";
	private static final String POLICY_UID = "odrl:uid";
	// a target makes the policy resource-side, so the decision cache keys each listed offering on its own
	private static final String POLICY_TARGET = "target";
	private static final String FIXTURE_TARGET = "urn:ngsi-ld:product-offering:ap-19-memo";
	private static final String ENTITIES_LIST_PATH = ".*/entities/?";
	private static final String OFFERING_TYPE_PARAMETER = "type=" + ProductOffering.TYPE_PRODUCT_OFFERING;
	private static final String QUERY_START = "?";
	private static final String QUERY_SEPARATOR = "&";

	// alphanumeric, so it needs no encoding in the filter
	private final String tag = "ap19memo" + UUID.randomUUID().toString().replace("-", "");
	private final List<String> lateOfferings = new ArrayList<>();
	private AccessPolicyTestSupport support;
	/** What B may read, in the backend's list order. */
	private List<String> permittedInListOrder;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	private AccessPolicyProperties properties;
	@Inject
	private CacheManager<Object> cacheManager;
	@Inject
	private BrokerRequestRecorder brokerRequestRecorder;

	public AccessPolicyCursorMemoIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return ProductOffering.TYPE_PRODUCT_OFFERING;
	}

	@Override
	public Map<String, String> getProperties() {
		support = AccessPolicyTestSupport.start();
		support.pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A)
				.permit(OPEN_POLICY_UID, IDENTITY_A)
				.permit(OPEN_POLICY_UID, IDENTITY_B);
		return support.properties();
	}

	@AfterAll
	public void stopSupport() {
		support.close();
	}

	// replaces the per-test cleanup: the fixture is shared by every case, the next IT class's cleanup removes it
	@BeforeEach
	@Override
	public void cleanUp() {
		if (permittedInListOrder == null) {
			super.cleanUp();
			permittedInListOrder = createFixture();
			cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		}
		properties.getCursorMemo().setEnabled(true);
		cacheManager.getCache(CursorMemo.CACHE_NAME).invalidateAll();
		brokerRequestRecorder.clear();
	}

	@AfterEach
	public void removeLateOfferings() throws Exception {
		for (String id : lateOfferings) {
			HttpResponse<String> deleted = callAndCatch(() -> httpClient.toBlocking()
					.exchange(HttpRequest.DELETE(PRODUCT_OFFERING_PATH + "/" + id).bearerAuth(TOKEN_A), String.class));
			assertTrue(deleted.getStatus().getCode() < HttpStatus.MULTIPLE_CHOICES.getCode(),
					"The late offering must be removed: " + id);
		}
		lateOfferings.clear();
	}

	@Test
	public void sequentialPagesPastTheBudgetAreServed() throws Exception {
		List<String> paged = walk(0, PAGE_COUNT);

		assertEquals(paged.size(), new HashSet<>(paged).size(), "No offering may show up on two pages.");
		assertEquals(permittedInListOrder, paged, "The pages must join to the permitted offerings in list order.");
	}

	/** The PostgreSQL adapter issues no broker requests, so there is nothing to count there. */
	@BrokerOnly
	@Test
	public void eachSequentialPageCostsAboutOneWindow() throws Exception {
		for (int page = 0; page < PAGE_COUNT; page++) {
			brokerRequestRecorder.clear();

			assertFullPage(list(page * LIMIT), page);

			List<String> requests = brokerRequestRecorder.requests().stream()
					.map(uri -> URLDecoder.decode(uri.toString(), StandardCharsets.UTF_8))
					.toList();
			long listRequests = requests.stream().filter(AccessPolicyCursorMemoIT::isOfferingListRequest).count();
			assertTrue(listRequests >= 1 && listRequests <= MAX_LIST_REQUESTS_PER_PAGE,
					"Page " + page + " must cost about one window, but listed offerings " + listRequests + " times: "
							+ requests);
		}
	}

	@Test
	public void deepOffsetOffTheWalkGridIsRejected() throws Exception {
		assertBudgetExhausted(list(OFF_GRID_OFFSET), OFF_GRID_OFFSET);
	}

	@Test
	public void withoutTheMemoADeepSequentialPageIsRejected() throws Exception {
		properties.getCursorMemo().setEnabled(false);

		walk(0, LAST_PAGE_WITHIN_BUDGET + 1);
		int deepOffset = (LAST_PAGE_WITHIN_BUDGET + 1) * LIMIT;

		assertBudgetExhausted(list(deepOffset), deepOffset);
	}

	/** The write makes the page-0 entry stale, so page 1 rescans from offset 0, which still reaches it. */
	@Test
	public void aWriteWithinReachMakesTheNextPageRescan() throws Exception {
		walk(0, PAGE_WITHIN_REACH);
		createLateOffering();
		int offset = PAGE_WITHIN_REACH * LIMIT;

		HttpResponse<String> rescanned = list(offset);
		assertFullPage(rescanned, PAGE_WITHIN_REACH);
		properties.getCursorMemo().setEnabled(false);
		HttpResponse<String> withoutMemo = list(offset);

		assertFullPage(withoutMemo, PAGE_WITHIN_REACH);
		assertEquals(ids(withoutMemo), ids(rescanned), "The rescanned page must equal the page without the memo.");
	}

	/** The documented reset: a write makes every entry stale, and a rescan cannot reach the next deep page. */
	@Test
	public void aWritePastReachResetsTheWalk() throws Exception {
		walk(0, PAGE_PAST_REACH);
		String late = createLateOffering();
		int deepOffset = PAGE_PAST_REACH * LIMIT;

		assertBudgetExhausted(list(deepOffset), deepOffset);

		List<String> restarted = walkToTheEnd();
		Set<String> expected = new HashSet<>(permittedInListOrder);
		expected.add(late);
		assertEquals(restarted.size(), new HashSet<>(restarted).size(), "No offering may show up on two pages.");
		assertEquals(expected, Set.copyOf(restarted), "A walk restarted from offset 0 must reach the end again.");
	}

	/**
	 * Creates the offerings, then permits B every second one in list order, which only a list can tell: creation
	 * order need not be list order. The list runs in {@code observe}, which the budget does not bound.
	 */
	private List<String> createFixture() {
		for (int i = 0; i < OFFERING_COUNT; i++) {
			AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, String.format(NAME_FORMAT, i),
					request -> request.bearerAuth(TOKEN_A), offering -> {
						offering.put(DESCRIPTION, tag);
						offering.putArray(PRODUCT_OFFERING_TERM).add(targetedUc1Term());
						return offering;
					});
		}
		properties.setMode(Mode.OBSERVE);
		List<String> listOrder;
		try {
			listOrder = ids(httpClient.toBlocking().exchange(HttpRequest.GET(PRODUCT_OFFERING_PATH + "?" + filter()
					+ "&offset=0&limit=" + OFFERING_COUNT).bearerAuth(TOKEN_A), String.class));
		} finally {
			properties.setMode(Mode.ENFORCE);
		}
		assertEquals(OFFERING_COUNT, listOrder.size(), "The observed list must hold the whole fixture.");
		List<String> permitted = IntStream.range(0, OFFERING_COUNT)
				.filter(position -> position % DENY_STRIDE == 0)
				.mapToObj(listOrder::get)
				.toList();
		// B has no (uid, identity) rule, so the stub denies every other offering by default
		permitted.forEach(id -> support.pdp().permitEntity(UC1_ACCESS_POLICY_UID, id, IDENTITY_B));
		return permitted;
	}

	private static ObjectNode targetedUc1Term() {
		ObjectNode term = uc1Term();
		((ObjectNode) term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY)).put(POLICY_TARGET, FIXTURE_TARGET);
		return term;
	}

	/** A governed write under the open policy: B may read it wherever the backend lists it. */
	private String createLateOffering() {
		ObjectNode term = uc1Term();
		term.remove(ProductOfferingPolicyCarrier.CONTRACT_POLICY);
		((ObjectNode) term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY)).put(POLICY_UID, OPEN_POLICY_UID);
		String id = AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, LATE_NAME,
				request -> request.bearerAuth(TOKEN_A), offering -> {
					offering.put(DESCRIPTION, tag);
					offering.putArray(PRODUCT_OFFERING_TERM).add(term);
					return offering;
				});
		lateOfferings.add(id);
		return id;
	}

	/** Pages {@code [from, to)} in order, each answering a full page, and joins them. */
	private List<String> walk(int from, int to) throws Exception {
		List<String> paged = new ArrayList<>();
		for (int page = from; page < to; page++) {
			HttpResponse<String> response = list(page * LIMIT);
			assertFullPage(response, page);
			paged.addAll(ids(response));
		}
		return paged;
	}

	/** Pages from offset 0 up to the first short page, each answering {@code 200}. */
	private List<String> walkToTheEnd() throws Exception {
		List<String> paged = new ArrayList<>();
		List<String> page;
		int offset = 0;
		do {
			HttpResponse<String> response = list(offset);
			assertEquals(HttpStatus.OK, response.getStatus(), "offset " + offset + ": " + response.body());
			page = ids(response);
			paged.addAll(page);
			offset += LIMIT;
		} while (page.size() == LIMIT);
		return paged;
	}

	private void assertFullPage(HttpResponse<String> response, int page) {
		String where = "page " + page + ": " + response.body();
		assertEquals(HttpStatus.OK, response.getStatus(), where);
		assertEquals(LIMIT, ids(response).size(), "The page must be full, " + where);
	}

	private void assertBudgetExhausted(HttpResponse<String> response, int offset) {
		// an error response's body is only bound on request
		String body = response.getBody(String.class).orElse("");
		assertEquals(HttpStatus.BAD_REQUEST, response.getStatus(), "offset " + offset + ": " + body);
		assertEquals(String.format(ScanBudgetExhaustedExceptionHandler.MESSAGE, offset, LIMIT),
				jsonMapper.readValue(body, ErrorDetails.class).message(), "The budget must be what rejected the page.");
	}

	/** A broker list of offerings; the policy resolver's container-index scans list other types. */
	private static boolean isOfferingListRequest(String request) {
		int queryStart = request.indexOf(QUERY_START);
		// the client sends the list path with a trailing slash
		return queryStart >= 0 && request.substring(0, queryStart).matches(ENTITIES_LIST_PATH)
				&& Arrays.asList(request.substring(queryStart + 1).split(QUERY_SEPARATOR))
				.contains(OFFERING_TYPE_PARAMETER);
	}

	private String filter() {
		return DESCRIPTION + "=" + tag;
	}

	private HttpResponse<String> list(int offset) throws Exception {
		String query = filter() + "&offset=" + offset + "&limit=" + LIMIT;
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(PRODUCT_OFFERING_PATH + "?" + query).bearerAuth(TOKEN_B), String.class));
	}

	private List<String> ids(HttpResponse<String> response) {
		JsonNode body = jsonMapper.readTree(response.body());
		assertTrue(body.isArray(), "The list must answer an array: " + response.body());
		List<String> ids = new ArrayList<>();
		body.forEach(entity -> ids.add(entity.get(ID).asString()));
		return ids;
	}
}
