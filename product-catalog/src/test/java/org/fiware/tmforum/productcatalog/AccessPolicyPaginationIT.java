package org.fiware.tmforum.productcatalog;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.Environment;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.runtime.server.EmbeddedServer;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.common.CommonConstants;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.common.test.TestEntityCleaner;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_TERM;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.uc1Term;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * AP-12 and AP-13, UC-12: a list refills its pages, so {@code offset} and {@code limit} index the entities the caller
 * may read, and its total, {@code Link} and status follow {@code access-policy.total-count}. Runs on every storage
 * backend, once per {@link PaginationCase}, each with its own application context over one shared fixture.
 */
@ParameterizedClass(name = "{0}")
@MethodSource("paginationCases")
public class AccessPolicyPaginationIT extends AbstractApiIT {

	private static final String PACKAGE = "org.fiware.tmforum.productcatalog";

	/** A policy the PDP permits to both identities. */
	private static final String OPEN_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/open";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";

	private static final int OFFERING_COUNT = 100;
	/** Every offering whose index modulo this falls into {@link #DENIED_SLOTS} is denied to B: 40 %. */
	private static final int FIXTURE_CYCLE = 5;
	private static final Set<Integer> DENIED_SLOTS = Set.of(0, 2);
	/** What B may read of the {@link #OFFERING_COUNT}, following {@link #DENIED_SLOTS}. */
	private static final int PERMITTED_COUNT = 60;
	private static final int OPEN_POLICY_SLOT = 1;
	/** Below {@link #OFFERING_COUNT}, so an {@code exact} total degrades to none. */
	private static final int DEGRADED_MAX_SCAN = 50;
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
	private static final String TOTAL_COUNT_HEADER = "X-Total-Count";
	private static final String NEXT = "next";
	private static final String LAST = "last";
	private static final Pattern LINK_ENTRY = Pattern.compile("<([^>]*)>;\\s*rel=\"([^\"]+)\"");
	private static final Pattern OFFSET_PARAM = Pattern.compile("[?&]offset=(\\d+)");
	private static final String CATEGORY_PATH = "/category";
	private static final String TYPE = "type";
	private static final String CURSOR_MEMO_ENABLED_PROPERTY = AccessPolicyProperties.PREFIX + ".cursor-memo.enabled";

	/** Keeps the lists clear of other tests' offerings. */
	private static final String RUN_TAG = "ap12" + UUID.randomUUID().toString().replace("-", "");

	private static AccessPolicyTestSupport support;
	// created by the first invocation and paged by every one, the next IT class's cleanup removes it
	private static List<String> allIds;
	private static Set<String> deniedToB;
	private static ApplicationContext context;
	private static EmbeddedServer server;
	private static HttpClient httpClient;
	private static ObjectMapper jsonMapper;

	@Parameter
	PaginationCase paginationCase;

	/**
	 * One {@code access-policy.total-count} configuration under test. {@code cursorMemo} is off only where a test pages
	 * sequentially up to the budget and expects the next page to fail, which a memo hit would serve.
	 */
	record PaginationCase(TotalCount totalCount, int maxScan, boolean cursorMemo) {

		/** {@code exact} with a budget below the fixture, so every total degrades to none. */
		boolean degraded() {
			return totalCount == TotalCount.EXACT && maxScan < OFFERING_COUNT;
		}

		/** The total a list under {@code token} answers, {@code null} for none; never read back from a response. */
		Integer expectedTotal(String token) {
			int permitted = TOKEN_A.equals(token) ? OFFERING_COUNT : PERMITTED_COUNT;
			return switch (totalCount) {
				case EXACT -> degraded() ? null : permitted;
				case OMIT -> null;
				// deliberately the unfiltered count: the size of the hidden set leaks
				case UPSTREAM -> OFFERING_COUNT;
			};
		}
	}

	static Stream<PaginationCase> paginationCases() {
		return Stream.of(
				new PaginationCase(TotalCount.EXACT, AccessPolicyProperties.DEFAULT_MAX_SCAN, true),
				new PaginationCase(TotalCount.EXACT, DEGRADED_MAX_SCAN, false),
				new PaginationCase(TotalCount.OMIT, AccessPolicyProperties.DEFAULT_MAX_SCAN, true),
				new PaginationCase(TotalCount.UPSTREAM, AccessPolicyProperties.DEFAULT_MAX_SCAN, true));
	}

	public AccessPolicyPaginationIT() {
		super(null, null, null);
	}

	@BeforeAll
	static void startSupport() {
		support = AccessPolicyTestSupport.start();
		support.pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A)
				.deny(UC1_ACCESS_POLICY_UID, IDENTITY_B, STUB_DENY_REASON)
				.permit(OPEN_POLICY_UID, IDENTITY_A)
				.permit(OPEN_POLICY_UID, IDENTITY_B);
	}

	@AfterAll
	static void stopSupport() {
		support.close();
	}

	@BeforeParameterizedClassInvocation
	static void start(PaginationCase paginationCase) {
		Map<String, Object> properties = new HashMap<>(support.properties());
		properties.put(AccessPolicyProperties.ENABLED_PROPERTY, String.valueOf(true));
		properties.put(AccessPolicyProperties.PREFIX + ".total-count", paginationCase.totalCount().name());
		properties.put(AccessPolicyProperties.PREFIX + ".max-scan", String.valueOf(paginationCase.maxScan()));
		properties.put(CURSOR_MEMO_ENABLED_PROPERTY, String.valueOf(paginationCase.cursorMemo()));
		// micronaut.environments (cache, storage) comes from the failsafe argLine, as for every @MicronautTest
		context = new FirstMatchConfigContextBuilder()
				.packages(PACKAGE)
				.environments(Environment.TEST)
				.properties(properties)
				.start();
		server = context.getBean(EmbeddedServer.class).start();
		httpClient = context.createBean(HttpClient.class, server.getURL());
		jsonMapper = context.getBean(ObjectMapper.class);
		if (allIds == null) {
			createFixture();
		}
	}

	@AfterParameterizedClassInvocation
	static void stop() {
		// null-guarded and reset, so a failed start() reports only its own cause and never re-closes the last invocation
		if (httpClient != null) {
			httpClient.close();
			httpClient = null;
		}
		if (server != null) {
			server.stop();
			server = null;
		}
		if (context != null) {
			context.close();
			context = null;
		}
	}

	@Override
	protected String getEntityType() {
		return ProductOffering.TYPE_PRODUCT_OFFERING;
	}

	// replaces the per-test cleanup: every case pages the fixture start() created once
	@BeforeEach
	@Override
	public void cleanUp() {
	}

	@ParameterizedTest(name = "limit={0}")
	@ValueSource(ints = {1, 5, 7})
	public void pagesIndexThePermittedSubsequence(int limit) throws Exception {
		if (paginationCase.degraded()) {
			pagesWithinTheBudgetFillAndThenFail(limit);
			return;
		}
		Set<String> permitted = permittedToB();
		assertEquals(PERMITTED_COUNT, permitted.size(), "The fixture must permit B the expected count.");
		List<String> paged = new ArrayList<>();

		for (int offset = 0; offset < PERMITTED_COUNT; offset += limit) {
			HttpResponse<String> page = list(TOKEN_B, filter() + "&offset=" + offset + "&limit=" + limit);
			List<String> ids = ids(page);
			int expectedSize = Math.min(limit, PERMITTED_COUNT - offset);

			// under upstream, the total, last and next point into the hidden set: a deliberate leak check
			assertPage(page, offset, limit, expectedSize, paginationCase.expectedTotal(TOKEN_B));
			ids.forEach(id -> assertTrue(permitted.contains(id), "A denied or foreign offering was listed: " + id));
			paged.addAll(ids);
		}

		assertEquals(paged.size(), new HashSet<>(paged).size(), "No offering may show up on two pages.");
		assertEquals(permitted, Set.copyOf(paged), "The pages must join to the permitted set.");
	}

	/**
	 * A page past the permitted count is empty. Under {@code exact} it answers {@code 206} with the permitted total, as
	 * {@code PaginationFilter.isPartial} answers any list past its end, so the status does not reveal the filtering.
	 */
	@ParameterizedTest(name = "offset=permitted+{0}")
	@ValueSource(ints = {0, 1, OFFERING_COUNT})
	public void pagePastThePermittedCountIsEmpty(int beyond) throws Exception {
		int offset = PERMITTED_COUNT + beyond;

		HttpResponse<String> page = list(TOKEN_B, filter() + "&offset=" + offset + "&limit=" + FIXTURE_CYCLE);

		if (paginationCase.degraded()) {
			assertEquals(HttpStatus.BAD_REQUEST, page.getStatus(), "The budget cannot reach offset " + offset);
			return;
		}
		assertEquals(List.of(), ids(page));
		assertPage(page, offset, FIXTURE_CYCLE, 0, paginationCase.expectedTotal(TOKEN_B));
	}

	/** Under the degraded case the refill reads the budget, falls short of the page and probes more: {@code 400}. */
	@Test
	public void permittedSubjectSeesEveryOffering() throws Exception {
		HttpResponse<String> page = list(TOKEN_A, filter() + "&limit=" + OFFERING_COUNT);

		if (paginationCase.degraded()) {
			assertEquals(HttpStatus.BAD_REQUEST, page.getStatus(), page.body());
			return;
		}
		assertPage(page, 0, OFFERING_COUNT, OFFERING_COUNT, paginationCase.expectedTotal(TOKEN_A));
		assertEquals(Set.copyOf(allIds), Set.copyOf(ids(page)), "A must see every offering.");
	}

	/**
	 * QueryParser makes {@code type} an extension-attribute filter for every domain class, which no category matches,
	 * so an offering is never listed through the category endpoint. Should one leak in, CategoryPolicyCarrier rejects
	 * its product-offering id as a foreign type and the decorator denies it. Should QueryParser ever route
	 * {@code type} to the listed types, AbstractApiController#narrowTypes answers 400 and this test fails, so the
	 * change is reviewed.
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
		// the window is clamped to the degraded budget, below max-window, so the broker cap is never reached
		assumeFalse(paginationCase.degraded(), "The degraded budget keeps the window below the broker cap.");

		HttpResponse<String> page = list(TOKEN_B, filter() + "&limit=" + LIMIT_ABOVE_BROKER_CAP);

		assertPage(page, 0, LIMIT_ABOVE_BROKER_CAP, PERMITTED_COUNT, paginationCase.expectedTotal(TOKEN_B));
		assertEquals(permittedToB(), Set.copyOf(ids(page)), "B must get the whole permitted set.");
	}

	/**
	 * Filtering keeps the backend's order. Asserted on PostgreSQL only: both brokers ignore {@code orderBy}
	 * (KnownDeviation.SORT_IS_IGNORED, pending acceptance (ticket 0)).
	 */
	@Test
	public void refillKeepsTheSortOrder() throws Exception {
		assumeTrue(context.getEnvironment().getActiveNames().contains(CommonConstants.POSTGRESQL_ENVIRONMENT),
				"Only PostgreSQL sorts.");
		String sorted = filter() + "&sort=" + SORT_BY_NAME_DESCENDING;
		HttpResponse<String> reference = list(TOKEN_A, sorted + "&limit=" + OFFERING_COUNT);
		if (paginationCase.degraded()) {
			assertEquals(HttpStatus.BAD_REQUEST, reference.getStatus(), reference.body());
			assumeTrue(false, "The degraded budget cannot list the sorted reference.");
		}
		assertPage(reference, 0, OFFERING_COUNT, OFFERING_COUNT, paginationCase.expectedTotal(TOKEN_A));
		List<String> expected = ids(reference).stream()
				.filter(id -> !deniedToB.contains(id))
				.toList();
		// PostgreSQL's unsorted order is creation order, so only a reversed list shows the sort reached storage
		List<String> permittedInCreationOrder = allIds.stream().filter(id -> !deniedToB.contains(id)).toList();
		assertEquals(permittedInCreationOrder.reversed(), expected, "A's list must be sorted by name, descending.");

		List<String> paged = new ArrayList<>();
		for (int offset = 0; offset < expected.size(); offset += SORTED_PAGE_SIZE) {
			HttpResponse<String> page = list(TOKEN_B, sorted + "&offset=" + offset + "&limit=" + SORTED_PAGE_SIZE);
			assertPage(page, offset, SORTED_PAGE_SIZE, Math.min(SORTED_PAGE_SIZE, expected.size() - offset),
					paginationCase.expectedTotal(TOKEN_B));
			paged.addAll(ids(page));
		}

		assertEquals(expected, paged, "The permitted pages must keep the sorted order.");
	}

	/**
	 * The degraded case: a B page fills iff {@code offset + limit} permitted offerings lie within the first
	 * {@code max-scan} of storage. Brokers do not keep creation order, so that count is taken from A's budget page.
	 */
	private void pagesWithinTheBudgetFillAndThenFail(int limit) throws Exception {
		HttpResponse<String> budgetPage = list(TOKEN_A, filter() + "&offset=0&limit=" + DEGRADED_MAX_SCAN);
		assertPage(budgetPage, 0, DEGRADED_MAX_SCAN, DEGRADED_MAX_SCAN, null);
		Set<String> permittedWithinBudget = new HashSet<>(ids(budgetPage));
		permittedWithinBudget.removeAll(deniedToB);
		List<String> paged = new ArrayList<>();

		int offset = 0;
		for (; offset + limit <= permittedWithinBudget.size(); offset += limit) {
			HttpResponse<String> page = list(TOKEN_B, filter() + "&offset=" + offset + "&limit=" + limit);
			assertPage(page, offset, limit, limit, null);
			paged.addAll(ids(page));
		}
		HttpResponse<String> pastTheBudget = list(TOKEN_B, filter() + "&offset=" + offset + "&limit=" + limit);

		assertEquals(HttpStatus.BAD_REQUEST, pastTheBudget.getStatus(), "offset " + offset + ": " + pastTheBudget.body());
		assertEquals(paged.size(), new HashSet<>(paged).size(), "No offering may show up on two pages.");
		assertEquals(offset, paged.size(), "Every page within the budget must be full.");
		assertTrue(permittedWithinBudget.containsAll(paged), "Only permitted offerings within the budget may be listed.");
	}

	/**
	 * Asserts the status, {@code X-Result-Count}, {@code X-Total-Count} and {@code Link} that {@code PaginationFilter}
	 * derives from {@code expectedTotal}: {@code 206} iff a total exceeds the page, {@code last} iff there is a total,
	 * {@code next} iff {@code offset + limit} stays below the total, or without one iff the page is full.
	 */
	private static void assertPage(HttpResponse<String> page, int offset, int limit, int expectedSize,
			Integer expectedTotal) {
		String where = "offset " + offset + ", limit " + limit + ": " + page.body();
		boolean partial = expectedTotal != null && expectedSize < expectedTotal;
		assertEquals(partial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK, page.getStatus(), where);
		assertEquals(String.valueOf(expectedSize), page.header(RESULT_COUNT_HEADER), where);
		assertEquals(expectedTotal == null ? null : String.valueOf(expectedTotal), page.header(TOTAL_COUNT_HEADER),
				where);

		Map<String, Integer> links = linkOffsets(page);
		boolean hasNext = expectedTotal != null ? offset + limit < expectedTotal : expectedSize == limit;
		if (hasNext) {
			assertEquals(offset + limit, links.get(NEXT), "next, " + where);
		} else {
			assertFalse(links.containsKey(NEXT), "No next, " + where);
		}
		if (expectedTotal != null) {
			assertEquals(((expectedTotal - 1) / limit) * limit, links.get(LAST), "last, " + where);
		} else {
			assertNull(links.get(LAST), "No last without a total, " + where);
		}
	}

	/** The {@code offset} of every {@code Link} entry, by relation. */
	private static Map<String, Integer> linkOffsets(HttpResponse<String> page) {
		String link = page.header(HttpHeaders.LINK);
		assertTrue(link != null, "A list must carry a Link header.");
		Map<String, Integer> offsets = new HashMap<>();
		Matcher entry = LINK_ENTRY.matcher(link);
		while (entry.find()) {
			Matcher offset = OFFSET_PARAM.matcher(entry.group(1));
			assertTrue(offset.find(), "Every link must carry an offset: " + entry.group(1));
			offsets.put(entry.group(2), Integer.parseInt(offset.group(1)));
		}
		return offsets;
	}

	private static void createFixture() {
		context.getBean(TestEntityCleaner.class).deleteAll(ProductOffering.TYPE_PRODUCT_OFFERING);
		List<String> created = new ArrayList<>();
		Set<String> denied = new HashSet<>();
		for (int i = 0; i < OFFERING_COUNT; i++) {
			String id = createOffering(i);
			created.add(id);
			if (DENIED_SLOTS.contains(i % FIXTURE_CYCLE)) {
				denied.add(id);
			}
		}
		// published only once complete, so a failed creation is retried by the next invocation
		allIds = created;
		deniedToB = denied;
	}

	private static String createOffering(int index) {
		int slot = index % FIXTURE_CYCLE;
		return AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, String.format(NAME_FORMAT, index),
				request -> request.bearerAuth(TOKEN_A), offering -> {
					offering.put(DESCRIPTION, RUN_TAG);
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

	private static Set<String> permittedToB() {
		Set<String> permitted = new HashSet<>(allIds);
		permitted.removeAll(deniedToB);
		return permitted;
	}

	private static String filter() {
		return DESCRIPTION + "=" + URLEncoder.encode(RUN_TAG, StandardCharsets.UTF_8);
	}

	private HttpResponse<String> list(String token, String query) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(PRODUCT_OFFERING_PATH + "?" + query).bearerAuth(token), String.class));
	}

	private static List<String> ids(HttpResponse<String> response) {
		JsonNode body = jsonMapper.readTree(response.body());
		assertTrue(body.isArray(), "The list must answer an array: " + response.body());
		List<String> ids = new ArrayList<>();
		body.forEach(entity -> ids.add(entity.get(ID).asString()));
		return ids;
	}
}
