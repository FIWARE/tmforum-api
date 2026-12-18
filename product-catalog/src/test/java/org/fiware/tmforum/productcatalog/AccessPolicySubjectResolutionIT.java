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

import java.util.List;
import java.util.Map;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.createOffering;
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

	private static final String OFFERING_NAME = "UC-9 offering";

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
		String id = createOffering(httpClient, jsonMapper, OFFERING_NAME);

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
		pdp().permit(UC1_ACCESS_POLICY_UID, TokenCase.A.identity);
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

	private String fingerprintOf(TokenCase tokenCase) {
		return httpClient.toBlocking()
				.retrieve(tokenCase.authorize(HttpRequest.GET(SubjectEchoController.PATH)), SubjectEcho.class)
				.fingerprint();
	}
}
