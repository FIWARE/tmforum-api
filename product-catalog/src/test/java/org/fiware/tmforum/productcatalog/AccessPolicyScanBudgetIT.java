package org.fiware.tmforum.productcatalog;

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
import org.fiware.tmforum.common.exception.ErrorDetails;
import org.fiware.tmforum.common.exception.ScanBudgetExhaustedExceptionHandler;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-12's scan budget: a refilled page that would read more than {@code max-scan} entities answers {@code 400}, even
 * when every entity is permitted, unless a one-entity probe shows the match set ended at the budget. Runs on every
 * storage backend. The offerings carry no policy, so the shipped {@code default-decision: allow} permits them all.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = AccessPolicyProperties.PREFIX + ".max-scan", value = "" + AccessPolicyScanBudgetIT.MAX_SCAN)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyScanBudgetIT extends AbstractApiIT implements TestPropertyProvider {

	static final int MAX_SCAN = 10;
	private static final int LIMIT = 5;
	/** Twice the budget, so a page deep enough to skip a budget's worth of entities leaves more behind. */
	private static final int LARGE_FIXTURE_COUNT = 2 * MAX_SCAN;
	/** Ends exactly at the budget, so the probe finds nothing behind it. */
	private static final int EXACT_FIXTURE_COUNT = MAX_SCAN;
	/** Skips more entities than the budget allows. */
	private static final int DEEP_OFFSET = LARGE_FIXTURE_COUNT - LIMIT;

	private static final String TOKEN = AccessPolicyTestSupport.token("did:web:a.example.org");
	private static final String DESCRIPTION = "description";
	private static final String NAME_FORMAT = "ap12-budget-%03d";
	private static final String ID = "id";
	private static final String TOTAL_COUNT_HEADER = "X-Total-Count";

	private final String largeTag = runTag();
	private final String exactTag = runTag();
	private AccessPolicyTestSupport support;
	private boolean seeded;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;

	public AccessPolicyScanBudgetIT() {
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

	// replaces the per-test cleanup: the fixtures are shared by every case, the next IT class's cleanup removes them
	@BeforeEach
	@Override
	public void cleanUp() {
		if (seeded) {
			return;
		}
		super.cleanUp();
		createOfferings(largeTag, LARGE_FIXTURE_COUNT);
		createOfferings(exactTag, EXACT_FIXTURE_COUNT);
		seeded = true;
	}

	@Test
	public void pageWithinTheBudgetIsServed() throws Exception {
		HttpResponse<String> page = list(largeTag, 0);

		assertEquals(HttpStatus.OK, page.getStatus(), page.body());
		assertEquals(LIMIT, ids(page).size(), "The first page must be full.");
	}

	@Test
	public void pagePastTheBudgetIsRejected() throws Exception {
		HttpResponse<String> page = list(largeTag, DEEP_OFFSET);

		// an error response's body is only bound on request
		String body = page.getBody(String.class).orElse("");
		assertEquals(HttpStatus.BAD_REQUEST, page.getStatus(), body);
		ErrorDetails details = jsonMapper.readValue(body, ErrorDetails.class);
		assertEquals(String.format(ScanBudgetExhaustedExceptionHandler.MESSAGE, DEEP_OFFSET, LIMIT),
				details.message(), "The error must tell the caller why the page was not served.");
	}

	/**
	 * The budget runs out exactly at the end of the match set, which the probe detects: the page is served instead
	 * of refused, and empty. Its exact total is known within the budget, so {@code PaginationFilter} answers
	 * {@code 206} for a page past the match set, as it does for any offset beyond it.
	 */
	@Test
	public void pagePastAMatchSetEndingAtTheBudgetIsEmpty() throws Exception {
		HttpResponse<String> page = list(exactTag, EXACT_FIXTURE_COUNT);

		assertEquals(HttpStatus.PARTIAL_CONTENT, page.getStatus(), page.body());
		assertEquals(String.valueOf(EXACT_FIXTURE_COUNT), page.header(TOTAL_COUNT_HEADER), page.body());
		assertEquals(List.of(), ids(page));
	}

	private void createOfferings(String tag, int count) {
		for (int i = 0; i < count; i++) {
			AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, String.format(NAME_FORMAT, i),
					request -> request.bearerAuth(TOKEN), offering -> offering.put(DESCRIPTION, tag));
		}
	}

	private HttpResponse<String> list(String tag, int offset) throws Exception {
		String query = DESCRIPTION + "=" + tag + "&offset=" + offset + "&limit=" + LIMIT;
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(AccessPolicyTestSupport.PRODUCT_OFFERING_PATH + "?" + query).bearerAuth(TOKEN),
						String.class));
	}

	private List<String> ids(HttpResponse<String> response) {
		JsonNode body = jsonMapper.readTree(response.body());
		assertTrue(body.isArray(), "The list must answer an array: " + response.body());
		List<String> ids = new ArrayList<>();
		body.forEach(entity -> ids.add(entity.get(ID).asString()));
		return ids;
	}

	// alphanumeric, so it needs no encoding in the filter
	private static String runTag() {
		return "ap12budget" + UUID.randomUUID().toString().replace("-", "");
	}
}
