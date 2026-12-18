package org.fiware.tmforum.accesspolicy;

import com.nimbusds.jose.util.JSONObjectUtils;

import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;

/**
 * SHA-256 digests of JSON-shaped maps that ignore key order at every depth while keeping list order; arrays count as
 * lists. Values must be what JSON parsing yields (maps, lists, strings, numbers, booleans, null), never records or beans.
 */
public final class CanonicalJson {

	private static final String DIGEST_ALGORITHM = "SHA-256";

	private CanonicalJson() {
	}

	/** Lower-case hex SHA-256 of {@code value}'s canonical JSON; a null entry differs from an absent one. */
	static String digest(Map<String, ?> value) {
		return sha256(JSONObjectUtils.toJSONString(canonicalMap(value, false)));
	}

	/** Lower-case hex SHA-256 of {@link #canonicalPolicy}; the key equal policy bodies collapse on. */
	public static String policyDigest(Map<String, ?> policy) {
		return sha256(canonicalPolicy(policy));
	}

	/**
	 * A policy body's canonical JSON text. Numbers render as JSON, so an integral value reads the same whatever its
	 * Java type, and null map entries are dropped at every depth: JSON-LD reads them as absent, and a {@code non_null}
	 * Jackson round-trip may drop them. Claims and entities keep theirs, since a PDP may tell null from absent.
	 */
	static String canonicalPolicy(Map<?, ?> policy) {
		return JSONObjectUtils.toJSONString(canonicalMap(policy, true));
	}

	private static String sha256(String canonicalJson) {
		try {
			byte[] digest = MessageDigest.getInstance(DIGEST_ALGORITHM)
					.digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Every Java platform must provide " + DIGEST_ALGORITHM, e);
		}
	}

	private static Map<String, Object> canonicalMap(Map<?, ?> map, boolean dropNulls) {
		Map<String, Object> sorted = new TreeMap<>();
		map.forEach((key, value) -> {
			if (value != null || !dropNulls) {
				sorted.put(String.valueOf(key), canonicalValue(value, dropNulls));
			}
		});
		return sorted;
	}

	private static Object canonicalValue(Object value, boolean dropNulls) {
		if (value instanceof Map<?, ?> map) {
			return canonicalMap(map, dropNulls);
		}
		if (value instanceof List<?> list) {
			return list.stream().map(element -> canonicalValue(element, dropNulls)).toList();
		}
		if (value != null && value.getClass().isArray()) {
			return IntStream.range(0, Array.getLength(value))
					.mapToObj(i -> canonicalValue(Array.get(value, i), dropNulls))
					.toList();
		}
		return value;
	}
}
