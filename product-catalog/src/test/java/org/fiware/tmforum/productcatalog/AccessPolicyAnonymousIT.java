package org.fiware.tmforum.productcatalog;

import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpHeaders;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.createOffering;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * AP-09 criterion 2: a request without a usable bearer token goes to the PDP as anonymous, carrying neither identity
 * nor token, and its read follows the PDP's anonymous verdict. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyAnonymousIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String IDENTITY = "did:web:a.example.org";
	private static final String STUB_DENY_REASON = "stub: anonymous denied by the IT";
	private static final String BASIC_CREDENTIALS = "user:password";
	private static final String BASIC_SCHEME = "Basic ";

	private static final String OFFERING_NAME = "AP-09 anonymous offering";
	private static final String JSON_INPUT = "jsonInput";
	private static final String SUBJECT = "subject";
	private static final String IDENTITY_FIELD = "identity";
	private static final String TOKEN_FIELD = "token";

	/** The ways a request can arrive without a token the API accepts. */
	enum RequestKind {
		NO_AUTHORIZATION(request -> request),
		EXPIRED_TOKEN(request -> request.bearerAuth(
				AccessPolicyTestSupport.token(IDENTITY, AccessPolicyTestSupport.TOKEN_LIFETIME.negated()))),
		BASIC(request -> request.header(HttpHeaders.AUTHORIZATION, BASIC_SCHEME + Base64.getEncoder()
				.encodeToString(BASIC_CREDENTIALS.getBytes(StandardCharsets.UTF_8))));

		private final UnaryOperator<MutableHttpRequest<?>> authorization;

		RequestKind(UnaryOperator<MutableHttpRequest<?>> authorization) {
			this.authorization = authorization;
		}
	}

	/** The stub's verdict for an anonymous subject and the status it must produce. */
	enum Verdict {
		PERMIT(HttpStatus.OK),
		DENY(HttpStatus.NOT_FOUND);

		private final HttpStatus readStatus;

		Verdict(HttpStatus readStatus) {
			this.readStatus = readStatus;
		}

		void apply(StubPolicyDecisionPoint pdp) {
			if (this == PERMIT) {
				pdp.permit(UC1_ACCESS_POLICY_UID, null);
			} else {
				pdp.deny(UC1_ACCESS_POLICY_UID, null, STUB_DENY_REASON);
			}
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

	public AccessPolicyAnonymousIT() {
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

	/** Every case shares one DecisionKey, so a verdict cached by the previous case would answer this one. */
	@BeforeEach
	public void resetDecisions() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
	}

	private static Stream<Arguments> cases() {
		return Arrays.stream(RequestKind.values())
				.flatMap(kind -> Arrays.stream(Verdict.values()).map(verdict -> Arguments.of(kind, verdict)));
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("cases")
	public void tokenlessReadGoesToThePdpAsAnonymous(RequestKind kind, Verdict verdict) throws Exception {
		String id = createOffering(httpClient, jsonMapper, OFFERING_NAME);
		// the creation must not leave a request or a verdict behind
		resetDecisions();
		verdict.apply(pdp());

		HttpResponse<String> read = callAndCatch(() -> httpClient.toBlocking()
				.exchange(kind.authorization.apply(HttpRequest.GET(PRODUCT_OFFERING_PATH + "/" + id)), String.class));

		assertEquals(verdict.readStatus, read.getStatus(), "The read must follow the anonymous verdict.");
		List<Map<String, Object>> recorded = pdp().requests();
		assertEquals(1, recorded.size(), "The read must ask the PDP once.");
		Map<?, ?> subject = subject(recorded.getFirst());
		assertNull(subject.get(IDENTITY_FIELD), "An anonymous subject must carry no identity.");
		assertNull(subject.get(TOKEN_FIELD), "An anonymous subject must carry no token.");
	}

	private static Map<?, ?> subject(Map<String, Object> request) {
		if (request.get(JSON_INPUT) instanceof Map<?, ?> input && input.get(SUBJECT) instanceof Map<?, ?> subject) {
			return subject;
		}
		throw new AssertionError("The PDP request must carry a subject: " + request);
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}
}
