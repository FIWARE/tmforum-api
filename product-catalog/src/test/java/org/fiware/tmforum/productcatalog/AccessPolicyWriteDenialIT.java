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
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepository;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.NOT_FOUND_MESSAGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-23 (correction D6): a subject that cannot read an entity cannot delete or patch it, while the owner the policy
 * admits can, and {@code observe} mode lets the write through and logs it. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyWriteDenialIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String PRODUCT_SPECIFICATION_PATH = "/productSpecification";
	private static final String POLICY_FIXTURE = "/access-policy/owner-exemption-policy.json";
	private static final String POLICY_UID = "https://mp-operation.org/policy/specification/compute/owner";
	private static final String PROVIDER_ROLE = "provider";
	private static final String PROVIDER_PARTY = "urn:ngsi-ld:organization:provider-a";
	private static final String ORGANIZATION = "Organization";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String SPECIFICATION_NAME = "AP-23 owned specification";
	private static final String PATCHED_NAME = "AP-23 patched specification";
	private static final String CHARACTERISTIC_NAME = "access";
	private static final String NAME = "name";
	private static final String REQUEST_PREFIX = "request ";

	/** The write a caller attempts, with the status it answers when permitted. */
	enum Write {
		DELETE(HttpStatus.NO_CONTENT),
		PATCH(HttpStatus.OK);

		private final HttpStatus permittedStatus;

		Write(HttpStatus permittedStatus) {
			this.permittedStatus = permittedStatus;
		}

		MutableHttpRequest<?> request(String path) {
			return switch (this) {
				case DELETE -> HttpRequest.DELETE(path);
				case PATCH -> HttpRequest.PATCH(path,
						JsonNodeFactory.instance.objectNode().put(NAME, PATCHED_NAME).toString());
			};
		}
	}

	/** The owner A, admitted by the policy, and B, which is not listed on the specification. */
	enum Caller {
		A(IDENTITY_A, true),
		B(IDENTITY_B, false);

		private final String token;
		private final boolean owner;

		Caller(String identity, boolean owner) {
			this.token = AccessPolicyTestSupport.token(identity);
			this.owner = owner;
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
	@Inject
	private AccessPolicyProperties properties;

	public AccessPolicyWriteDenialIT() {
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
		pdp().permitRelatedParty(POLICY_UID, PROVIDER_ROLE, PROVIDER_PARTY, IDENTITY_A);
	}

	@AfterEach
	public void restoreMode() {
		properties.setMode(AccessPolicyProperties.Mode.ENFORCE);
	}

	static Stream<Arguments> writesAndCallers() {
		return Arrays.stream(Write.values())
				.flatMap(write -> Arrays.stream(Caller.values()).map(caller -> Arguments.of(write, caller)));
	}

	@ParameterizedTest(name = "{0} by {1}")
	@MethodSource("writesAndCallers")
	public void writeFollowsTheReadDecision(Write write, Caller caller) throws Exception {
		String id = createSpecification();

		HttpResponse<String> response = write(write, id, caller);

		if (caller.owner) {
			assertEquals(write.permittedStatus, response.getStatus(), "The owner's write must succeed.");
			assertWriteApplied(write, id);
			return;
		}
		assertEquals(HttpStatus.NOT_FOUND, response.getStatus(), "A caller that cannot read must not find the entity.");
		String body = response.getBody(String.class).orElse("");
		assertTrue(body.contains(NOT_FOUND_MESSAGE), "The denial must carry the standard not-found body: " + body);
		// so the owner's read-back is decided afresh
		resetDecisions();
		HttpResponse<String> readBack = get(id, Caller.A);
		assertEquals(HttpStatus.OK, readBack.getStatus(), "The denied write must leave the specification in place.");
		assertEquals(SPECIFICATION_NAME, name(readBack), "The denied write must change nothing.");
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Write.class)
	public void observeLetsTheWriteThroughAndLogsIt(Write write) throws Throwable {
		String id = createSpecification();
		properties.setMode(AccessPolicyProperties.Mode.OBSERVE);

		AtomicReference<HttpResponse<String>> written = new AtomicReference<>();
		List<String> logged = infoLogged(() -> written.set(write(write, id, Caller.B)));
		HttpResponse<String> response = written.get();

		assertEquals(write.permittedStatus, response.getStatus(), "Observe must let the denied write through.");
		List<String> observed = logged.stream().filter(message -> message.contains(id)).toList();
		assertEquals(1, observed.size(), "The would-be denial must be logged once: " + logged);
		assertTrue(observed.getFirst().contains(REQUEST_PREFIX + write.name()),
				"The log must name the request method: " + observed.getFirst());
		properties.setMode(AccessPolicyProperties.Mode.ENFORCE);
		resetDecisions();
		assertWriteApplied(write, id);
	}

	private void assertWriteApplied(Write write, String id) throws Exception {
		HttpResponse<String> readBack = get(id, Caller.A);
		switch (write) {
			case DELETE -> assertEquals(HttpStatus.NOT_FOUND, readBack.getStatus(), "The specification must be gone.");
			case PATCH -> {
				assertEquals(HttpStatus.OK, readBack.getStatus(), "The patched specification must be readable.");
				assertEquals(PATCHED_NAME, name(readBack), "The patch must be applied.");
			}
		}
	}

	// through the repository, so no organization entity has to exist for the related party on any backend
	private String createSpecification() {
		ProductSpecification specification = new ProductSpecification(UUID.randomUUID().toString());
		specification.setName(SPECIFICATION_NAME);
		RelatedParty provider = new RelatedParty(PROVIDER_PARTY);
		provider.setRole(PROVIDER_ROLE);
		provider.setAtReferredType(ORGANIZATION);
		specification.setRelatedParty(List.of(provider));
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

	private HttpResponse<String> write(Write write, String id, Caller caller) throws Exception {
		return exchange(write.request(specificationPath(id)), caller);
	}

	private HttpResponse<String> get(String id, Caller caller) throws Exception {
		return exchange(HttpRequest.GET(specificationPath(id)), caller);
	}

	private HttpResponse<String> exchange(MutableHttpRequest<?> request, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking().exchange(request.bearerAuth(caller.token), String.class));
	}

	private String name(HttpResponse<String> response) {
		return jsonMapper.readTree(response.body()).get(NAME).asString();
	}

	/** The INFO messages the policy decorator logs while {@code call} runs. */
	private static List<String> infoLogged(Executable call) throws Throwable {
		Logger logger = (Logger) LoggerFactory.getLogger(PolicyEnforcingEntityRepository.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			call.execute();
		} finally {
			logger.detachAppender(appender);
		}
		return appender.list.stream()
				.filter(event -> event.getLevel() == Level.INFO)
				.map(ILoggingEvent::getFormattedMessage)
				.toList();
	}

	private static String specificationPath(String id) {
		return PRODUCT_SPECIFICATION_PATH + "/" + id;
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}

	private static Object fixture(String path) {
		try (InputStream fixture = AccessPolicyWriteDenialIT.class.getResourceAsStream(path)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + path);
			}
			return new ObjectMapper().readTree(fixture);
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
