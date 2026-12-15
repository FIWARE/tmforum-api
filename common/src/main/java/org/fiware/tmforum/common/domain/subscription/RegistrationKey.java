package org.fiware.tmforum.common.domain.subscription;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The key a TMForum hub is recognised by: a hash of the callback and the raw query, the two values that make one
 * registration the duplicate of another.
 * <p>
 * It exists so that the duplicate check can filter on a value the storage backends cannot mis-read. A callback is a
 * client-supplied URL and may hold any of {@code & ( ) ; , ' + % =}, which an NGSI-LD broker's {@code q} reads as
 * syntax: Scorpio answers an empty result, a 400 or a 500 for such a literal (5.0.3 and 6.0.2 alike, with a
 * different set of characters each), so a filter on the callback itself silently misses the stored hub. A key is
 * lower-case hex and survives every query language unchanged.
 * </p>
 */
public final class RegistrationKey {

	private static final String HASH_ALGORITHM = "SHA-256";
	/** Separates the length of a part from the part, and one part from the next. */
	private static final String PART_SEPARATOR = ":";
	/** A null raw query identifies the same registration as one that carries no query at all. */
	private static final String NO_RAW_QUERY = "";

	private RegistrationKey() {
	}

	/**
	 * The key of the registration made up of {@code callback} and {@code rawQuery}, as lower-case hex.
	 * Two registrations share a key exactly when both values are equal, {@code null} counted as the empty value.
	 *
	 * @throws IllegalArgumentException if no callback is given, which no registration can be identified without
	 */
	public static String of(URI callback, String rawQuery) {
		if (callback == null) {
			throw new IllegalArgumentException("A hub without a callback has no registration key.");
		}
		byte[] hash = digest().digest(canonicalForm(callback.toString(), rawQuery).getBytes(StandardCharsets.UTF_8));
		return HexFormat.of().formatHex(hash);
	}

	/**
	 * Each part prefixed by its length, so that no pair of values can produce the input of another pair - without
	 * the lengths, {@code ("a:b", "c")} and {@code ("a", "b:c")} would be the same registration.
	 */
	private static String canonicalForm(String callback, String rawQuery) {
		String query = rawQuery == null ? NO_RAW_QUERY : rawQuery;
		return callback.length() + PART_SEPARATOR + callback + PART_SEPARATOR + query.length() + PART_SEPARATOR + query;
	}

	private static MessageDigest digest() {
		try {
			return MessageDigest.getInstance(HASH_ALGORITHM);
		} catch (NoSuchAlgorithmException e) {
			// every JVM has to provide SHA-256, so this cannot happen on a running service
			throw new IllegalStateException(String.format("%s is not available.", HASH_ALGORITHM), e);
		}
	}
}
