package org.fiware.tmforum.productcatalog;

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
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.productcatalog.SubjectEchoController.SubjectEcho;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With access policies enabled, every request gets a subject from its optional bearer token, and no token, valid,
 * invalid or missing, fails the request. UC-9: in {@code observe} the PDP is asked exactly as in {@code enforce}, but
 * nothing is filtered.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = SubjectEchoController.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class AccessPolicySubjectResolutionIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String PRODUCT_OFFERING_PATH = "/productOffering";
	private static final String UC1_TERM_FIXTURE = "/access-policy/uc1-product-offering-term.json";
	private static final String TERM_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/product-offering-term-policy-schema.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String ACCESS_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	private static final String OFFERING_NAME = "UC-9 offering";
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String PRODUCT_OFFERING_TERM = "productOfferingTerm";

	/**
	 * The presented tokens. {@link #A} comes first, so it meets the cold JWKS cache.
	 */
	enum TokenCase {
		A(AccessPolicyTestSupport.token("did:web:a.example.org"), "did:web:a.example.org"),
		B(AccessPolicyTestSupport.token("did:web:b.example.org"), "did:web:b.example.org"),
		NONE(null, null),
		EXPIRED(AccessPolicyTestSupport.token("did:web:a.example.org", AccessPolicyTestSupport.TOKEN_LIFETIME.negated()),
				null),
		WRONG_SIGNATURE(AccessPolicyTestSupport.foreignToken("did:web:a.example.org"), null);

		private final String token;
		/** The resolved identity; {@code null} for an anonymous subject. */
		private final String identity;

		TokenCase(String token, String identity) {
			this.token = token;
			this.identity = identity;
		}

		<T> MutableHttpRequest<T> authorize(MutableHttpRequest<T> request) {
			return token == null ? request : request.bearerAuth(token);
		}
	}

	private AccessPolicyTestSupport support;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private AccessPolicyProperties properties;
	@Inject
	private CacheManager<Object> cacheManager;
	@Inject
	private ObjectMapper jsonMapper;

	public AccessPolicySubjectResolutionIT() {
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

	@AfterEach
	public void restoreMode() {
		properties.setMode(AccessPolicyProperties.Mode.ENFORCE);
	}

	@Order(1)
	@ParameterizedTest
	@EnumSource(TokenCase.class)
	public void resolvesTheSubjectOfTheToken(TokenCase tokenCase) {
		SubjectEcho echo = httpClient.toBlocking()
				.retrieve(tokenCase.authorize(HttpRequest.GET(SubjectEchoController.PATH)), SubjectEcho.class);

		assertTrue(echo.resolved(), "Every request must get a subject.");
		assertTrue(echo.propagated(),
				"The subject must survive a scheduler thread switch through the propagated request context.");
		assertEquals(tokenCase.identity == null, echo.anonymous(), "Only a valid token may resolve to an identity.");
		assertEquals(tokenCase.identity, echo.identity(), "The identity must be the token's credential issuer.");
	}

	@Order(2)
	@Test
	public void distinctCredentialsGetDistinctFingerprints() {
		String fingerprintA = fingerprintOf(TokenCase.A);
		String fingerprintB = fingerprintOf(TokenCase.B);

		assertNotNull(fingerprintA, "An identified subject must carry a fingerprint.");
		assertNotNull(fingerprintB, "An identified subject must carry a fingerprint.");
		assertNotEquals(fingerprintA, fingerprintB, "Different credentials must not share a fingerprint.");
	}

	@Order(3)
	@ParameterizedTest
	@EnumSource(TokenCase.class)
	public void listIsServedWhateverTheToken(TokenCase tokenCase) throws Exception {
		HttpResponse<String> response = callAndCatch(() -> httpClient.toBlocking()
				.exchange(tokenCase.authorize(HttpRequest.GET(PRODUCT_OFFERING_PATH)), String.class));

		assertEquals(HttpStatus.OK, response.getStatus(), "A token, valid or not, must never fail the request.");
	}

	@Order(4)
	@Test
	public void keySetIsFetchedOnce() {
		assertEquals(1, support.jwksFetches(), "The key set must be fetched once and served from the cache afterwards.");
	}

	@Order(5)
	@ParameterizedTest
	@EnumSource(value = TokenCase.class, names = {"A", "B", "NONE"})
	public void observeAsksThePdpAsEnforceButFiltersNothing(TokenCase tokenCase) throws Exception {
		String id = createOffering();

		resetDecisions();
		HttpResponse<String> enforced = getOffering(id, tokenCase);
		List<Map<String, Object>> enforceRequests = pdp().requests();
		// without this the observe read is served from the cache and records no PDP request
		resetDecisions();
		properties.setMode(AccessPolicyProperties.Mode.OBSERVE);
		HttpResponse<String> observed = getOffering(id, tokenCase);
		List<Map<String, Object>> observeRequests = pdp().requests();

		assertEquals(tokenCase == TokenCase.A ? HttpStatus.OK : HttpStatus.NOT_FOUND, enforced.getStatus(),
				"Enforce must follow the PDP's decision.");
		assertEquals(HttpStatus.OK, observed.getStatus(), "Observe must filter nothing.");
		assertEquals(1, enforceRequests.size(), "Enforce must ask the PDP once.");
		assertEquals(enforceRequests, observeRequests, "Observe must ask the PDP exactly as enforce does.");
		assertEquals(body(getOffering(id, TokenCase.A)), body(observed),
				"Observe must answer a denied caller the body of a permitted one.");
	}

	/** A cold decision cache and a stub permitting {@link TokenCase#A} only. */
	private void resetDecisions() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
		pdp().permit(ACCESS_POLICY_UID, TokenCase.A.identity);
	}

	private String createOffering() throws Exception {
		ObjectNode offering = JsonNodeFactory.instance.objectNode().put(NAME, OFFERING_NAME);
		offering.putArray(PRODUCT_OFFERING_TERM).add(uc1Term());
		HttpResponse<String> created = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.POST(PRODUCT_OFFERING_PATH, offering.toString()), String.class));
		assertEquals(HttpStatus.CREATED, created.getStatus(), "The offering must be created: " + created.body());
		return body(created).get(ID).asString();
	}

	private HttpResponse<String> getOffering(String id, TokenCase tokenCase) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(tokenCase.authorize(HttpRequest.GET(PRODUCT_OFFERING_PATH + "/" + id)), String.class));
	}

	private JsonNode body(HttpResponse<String> response) {
		return jsonMapper.readTree(response.body());
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}

	private static ObjectNode uc1Term() {
		try (InputStream fixture = AccessPolicySubjectResolutionIT.class.getResourceAsStream(UC1_TERM_FIXTURE)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + UC1_TERM_FIXTURE);
			}
			ObjectNode term = (ObjectNode) new ObjectMapper().readTree(fixture);
			term.put(SCHEMA_LOCATION, TERM_SCHEMA_LOCATION);
			return term;
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private String fingerprintOf(TokenCase tokenCase) {
		return httpClient.toBlocking()
				.retrieve(tokenCase.authorize(HttpRequest.GET(SubjectEchoController.PATH)), SubjectEcho.class)
				.fingerprint();
	}
}
