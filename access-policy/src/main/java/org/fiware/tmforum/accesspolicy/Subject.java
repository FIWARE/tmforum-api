package org.fiware.tmforum.accesspolicy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The caller a request is evaluated for. {@code claims} are the token's non-registered claims, i.e. the presented
 * credentials a policy constrains on, deeply immutable. {@code token} is the validated compact JWT, forwarded to the
 * PDP and never logged. A {@code null} identity, expiry and token occur only on {@link #ANONYMOUS}; an unresolved
 * subject is never a {@code Subject} but an absent request attribute.
 */
public record Subject(String identity, Map<String, Object> claims, Instant expiresAt, String credentialFingerprint,
		String token) {

	public static final Subject ANONYMOUS = new Subject(null, Map.of(), null, null, null);

	/**
	 * Admits only the {@link #ANONYMOUS} shape and identified subjects with an expiry, a token and the fingerprint
	 * of {@code claims}; anything else is an {@link IllegalArgumentException}.
	 */
	public Subject {
		claims = immutableMap(Objects.requireNonNull(claims, "claims"));
		if (identity == null) {
			if (!claims.isEmpty() || expiresAt != null || credentialFingerprint != null || token != null) {
				throw new IllegalArgumentException("A subject without identity must carry nothing else.");
			}
		} else {
			if (expiresAt == null) {
				throw new IllegalArgumentException("An identified subject requires an expiry.");
			}
			if (token == null) {
				throw new IllegalArgumentException("An identified subject requires its token.");
			}
			if (!fingerprint(claims).equals(credentialFingerprint)) {
				throw new IllegalArgumentException("The credential fingerprint does not match the claims.");
			}
		}
	}

	/**
	 * Creates an authenticated subject whose fingerprint covers exactly {@code claims}, not {@code token}, so a
	 * refreshed token with the same credentials keeps it.
	 */
	public static Subject of(String identity, Map<String, Object> claims, Instant expiresAt, String token) {
		Objects.requireNonNull(identity, "identity");
		Objects.requireNonNull(expiresAt, "expiresAt");
		Objects.requireNonNull(token, "token");
		return new Subject(identity, claims, expiresAt, fingerprint(claims), token);
	}

	/** True only for {@link #ANONYMOUS}. */
	public boolean isAnonymous() {
		return identity == null;
	}

	/**
	 * Leaves out {@code claims} and {@code token}, which may hold PII and credential JWTs, so a subject is safe to log.
	 */
	@Override
	public String toString() {
		return "Subject[identity=" + identity + ", expiresAt=" + expiresAt
				+ ", credentialFingerprint=" + credentialFingerprint + "]";
	}

	private static String fingerprint(Map<String, Object> claims) {
		return CanonicalJson.digest(claims);
	}

	private static Map<String, Object> immutableMap(Map<?, ?> map) {
		Map<String, Object> copy = new LinkedHashMap<>();
		map.forEach((key, value) -> copy.put(String.valueOf(key), immutableValue(value)));
		return Collections.unmodifiableMap(copy);
	}

	private static Object immutableValue(Object value) {
		if (value instanceof Map<?, ?> map) {
			return immutableMap(map);
		}
		if (value instanceof List<?> list) {
			List<Object> copy = new ArrayList<>(list.size());
			list.forEach(element -> copy.add(immutableValue(element)));
			return Collections.unmodifiableList(copy);
		}
		return value;
	}
}
