package org.fiware.tmforum.productcatalog;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationCharacteristic;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.service.ServiceSpecificationRef;
import org.fiware.tmforum.storage.EntityRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The outside world of an access-policy IT: a JWKS endpoint for the token validator, a {@link StubPolicyDecisionPoint}
 * and the {@code access-policy.*} properties pointing at both. Tokens are signed with a key shared by every instance.
 */
final class AccessPolicyTestSupport implements AutoCloseable {

	static final Duration TOKEN_LIFETIME = Duration.ofHours(1);
	static final String PRODUCT_OFFERING_PATH = "/productOffering";
	static final String PRODUCT_OFFERING_TERM = "productOfferingTerm";
	/** The catalog-scope access policy carried by {@link #uc1Term()}. */
	static final String UC1_ACCESS_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	/** Part of the body {@code TmForumExceptionHandler} answers for every NOT_FOUND. */
	static final String NOT_FOUND_MESSAGE = "The requested object could not be found";

	private static final String UC1_TERM_FIXTURE = "/access-policy/uc1-product-offering-term.json";
	private static final String OWNER_POLICY_FIXTURE = "/access-policy/owner-exemption-policy.json";
	private static final String POLICY_CHARACTERISTIC_NAME = "access";
	private static final String ORGANIZATION = "Organization";
	private static final String TERM_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/product-offering-term-policy-schema.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String NAME = "name";
	private static final String ID = "id";

	private static final String JWKS_PATH = "/jwks";
	private static final String JWK_SET_MEDIA_TYPE = "application/jwk-set+json";
	private static final String ISSUER = "https://issuer.it.example.org";
	private static final String AUDIENCE = "tmforum-it";
	private static final String KID = "it-key";
	private static final int RSA_KEY_SIZE = 2048;
	private static final int EPHEMERAL_PORT = 0;
	private static final int SERVER_BACKLOG = 0;
	private static final int STOP_DELAY_SECONDS = 0;

	private static final RSAKey PUBLISHED_KEY = rsaKey();
	/** Another key under the published kid, so its tokens fail on the signature, never on an unknown kid. */
	private static final RSAKey FOREIGN_KEY = rsaKey();

	private final AtomicInteger jwksFetches = new AtomicInteger();
	private final HttpServer jwksServer;
	private final StubPolicyDecisionPoint pdp;

	private AccessPolicyTestSupport() {
		jwksServer = startJwksServer();
		pdp = StubPolicyDecisionPoint.start();
	}

	/** Starts the JWKS server and the stub PDP; {@link #close()} stops both. */
	static AccessPolicyTestSupport start() {
		return new AccessPolicyTestSupport();
	}

	/** The JWT validation and PDP properties, for {@code TestPropertyProvider#getProperties}. */
	Map<String, String> properties() {
		String jwksUri = "http://" + jwksServer.getAddress().getHostString() + ":" + jwksServer.getAddress().getPort()
				+ JWKS_PATH;
		return Map.of(
				AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", jwksUri,
				AccessPolicyProperties.PREFIX + ".jwt.issuer", ISSUER,
				AccessPolicyProperties.PREFIX + ".jwt.audience", AUDIENCE,
				AccessPolicyProperties.PREFIX + ".pdp.url", pdp.url());
	}

	StubPolicyDecisionPoint pdp() {
		return pdp;
	}

	int jwksFetches() {
		return jwksFetches.get();
	}

	/** A valid token whose subject identity is {@code credentialIssuer}. */
	static String token(String credentialIssuer) {
		return token(credentialIssuer, TOKEN_LIFETIME);
	}

	/** A token signed with the published key; a negative {@code expiresIn} yields an expired one. */
	static String token(String credentialIssuer, Duration expiresIn) {
		return token(PUBLISHED_KEY, credentialIssuer, expiresIn);
	}

	/** A token under the published kid that fails the signature check. */
	static String foreignToken(String credentialIssuer) {
		return token(FOREIGN_KEY, credentialIssuer, TOKEN_LIFETIME);
	}

	@Override
	public void close() {
		jwksServer.stop(STOP_DELAY_SECONDS);
		pdp.close();
	}

	private HttpServer startJwksServer() {
		try {
			HttpServer server = HttpServer.create(
					new InetSocketAddress(InetAddress.getLoopbackAddress(), EPHEMERAL_PORT), SERVER_BACKLOG);
			byte[] body = new JWKSet(PUBLISHED_KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
			server.createContext(JWKS_PATH, exchange -> serve(exchange, body));
			server.start();
			return server;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private void serve(HttpExchange exchange, byte[] body) throws IOException {
		jwksFetches.incrementAndGet();
		exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, JWK_SET_MEDIA_TYPE);
		exchange.sendResponseHeaders(HttpStatus.OK.getCode(), body.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(body);
		}
	}

	private static String token(RSAKey key, String credentialIssuer, Duration expiresIn) {
		Instant expiry = Instant.now().plus(expiresIn);
		JWTClaimsSet claims = new JWTClaimsSet.Builder()
				.issuer(ISSUER)
				.audience(AUDIENCE)
				.issueTime(Date.from(expiry.minus(TOKEN_LIFETIME)))
				.expirationTime(Date.from(expiry))
				.claim("verifiableCredential", Map.of(
						"issuer", credentialIssuer,
						"credentialSubject", Map.of("roles", List.of(credentialIssuer))))
				.build();
		try {
			SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KID).build(), claims);
			jwt.sign(new RSASSASigner(key));
			return jwt.serialize();
		} catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	/** The UC-1 offering term, its {@code @schemaLocation} pointing at the IT schema provider. */
	static ObjectNode uc1Term() {
		ObjectNode term = (ObjectNode) fixture(UC1_TERM_FIXTURE);
		term.put(SCHEMA_LOCATION, TERM_SCHEMA_LOCATION);
		return term;
	}

	/** A JSON fixture from the test classpath. */
	static JsonNode fixture(String path) {
		try (InputStream fixture = AccessPolicyTestSupport.class.getResourceAsStream(path)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + path);
			}
			return new ObjectMapper().readTree(fixture);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** An organization party in {@code role}, as listed on an owned specification. */
	static RelatedParty party(String id, String role) {
		RelatedParty party = new RelatedParty(id);
		party.setRole(role);
		party.setAtReferredType(ORGANIZATION);
		return party;
	}

	/**
	 * Stores a specification carrying the owner policy and {@code parties}, and returns its id. Goes through the
	 * repository, so no organization entity has to exist for the related parties on any backend.
	 */
	static String createOwnedSpecification(EntityRepository entityRepository, ObjectMapper jsonMapper, String name,
			List<RelatedParty> parties) {
		return createSpecification(entityRepository, name, ownerPolicy(jsonMapper), parties, List.of());
	}

	/**
	 * Stores a specification through the repository and returns its id. A null {@code policy} adds no policy
	 * characteristic; empty {@code parties} or {@code services} leave that field unset.
	 */
	static String createSpecification(EntityRepository entityRepository, String name, Map<String, Object> policy,
			List<RelatedParty> parties, List<ServiceSpecificationRef> services) {
		ProductSpecification specification = new ProductSpecification(UUID.randomUUID().toString());
		specification.setName(name);
		if (!parties.isEmpty()) {
			specification.setRelatedParty(parties);
		}
		if (!services.isEmpty()) {
			specification.setServiceSpecification(services);
		}
		if (policy != null) {
			ProductSpecificationCharacteristic characteristic = new ProductSpecificationCharacteristic();
			characteristic.setName(POLICY_CHARACTERISTIC_NAME);
			characteristic.setAtValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
			characteristic.setProductSpecCharacteristicValue(List.of(policyValue(policy)));
			specification.setProductSpecCharacteristic(List.of(characteristic));
		}
		entityRepository.createDomainEntity(specification).block();
		return specification.getId().toString();
	}

	/** The default characteristic value carrying {@code policy}. */
	static CharacteristicValueSpecification policyValue(Map<String, Object> policy) {
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setIsDefault(true);
		value.setTmfValue(policy);
		return value;
	}

	/** The owner-exemption policy fixture as a map. */
	static Map<String, Object> ownerPolicy(ObjectMapper jsonMapper) {
		return jsonMapper.convertValue(fixture(OWNER_POLICY_FIXTURE), Map.class);
	}

	/** POSTs an unauthenticated offering carrying {@link #uc1Term()} and returns its id. */
	static String createOffering(HttpClient httpClient, ObjectMapper jsonMapper, String name) {
		return createOffering(httpClient, jsonMapper, name, UnaryOperator.identity());
	}

	/** POSTs an offering carrying {@link #uc1Term()}, after {@code authorization} has shaped the request. */
	static String createOffering(HttpClient httpClient, ObjectMapper jsonMapper, String name,
			UnaryOperator<MutableHttpRequest<?>> authorization) {
		return createOffering(httpClient, jsonMapper, name, authorization, AccessPolicyTestSupport::withUc1Term);
	}

	/** POSTs an offering named {@code name} after {@code body} shaped it and {@code authorization} the request. */
	static String createOffering(HttpClient httpClient, ObjectMapper jsonMapper, String name,
			UnaryOperator<MutableHttpRequest<?>> authorization, UnaryOperator<ObjectNode> body) {
		ObjectNode offering = body.apply(JsonNodeFactory.instance.objectNode().put(NAME, name));
		HttpResponse<String> created;
		try {
			created = httpClient.toBlocking().exchange(
					authorization.apply(HttpRequest.POST(PRODUCT_OFFERING_PATH, offering.toString())), String.class);
		} catch (HttpClientResponseException e) {
			throw new AssertionError("The offering must be created: " + e.getResponse().getBody(String.class)
					.orElse(""), e);
		}
		assertEquals(HttpStatus.CREATED, created.getStatus(), "The offering must be created: " + created.body());
		return jsonMapper.readTree(created.body()).get(ID).asString();
	}

	/** Adds {@link #uc1Term()} to an offering body. */
	static ObjectNode withUc1Term(ObjectNode offering) {
		offering.putArray(PRODUCT_OFFERING_TERM).add(uc1Term());
		return offering;
	}

	private static RSAKey rsaKey() {
		try {
			return new RSAKeyGenerator(RSA_KEY_SIZE).keyID(KID).keyUse(KeyUse.SIGNATURE).generate();
		} catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}
}
