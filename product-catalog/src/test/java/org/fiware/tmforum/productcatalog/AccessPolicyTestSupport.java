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
import io.micronaut.http.HttpStatus;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;

import java.io.IOException;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The outside world of an access-policy IT: a JWKS endpoint for the token validator, a {@link StubPolicyDecisionPoint}
 * and the {@code access-policy.*} properties pointing at both. Tokens are signed with a key shared by every instance.
 */
final class AccessPolicyTestSupport implements AutoCloseable {

	static final Duration TOKEN_LIFETIME = Duration.ofHours(1);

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

	private static RSAKey rsaKey() {
		try {
			return new RSAKeyGenerator(RSA_KEY_SIZE).keyID(KID).keyUse(KeyUse.SIGNATURE).generate();
		} catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}
}
