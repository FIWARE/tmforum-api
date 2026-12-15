package org.fiware.tmforum.common.domain.subscription;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The key has to identify a registration exactly - a hub is rejected as a duplicate by it - and has to come out as a
 * value no storage backend's query language reads as syntax.
 */
class RegistrationKeyTest {

	private static final String CALLBACK = "https://listener.example.org/hub";
	private static final String RAW_QUERY = "eventType=CatalogCreateEvent";
	// 32 bytes of SHA-256 as hex
	private static final int KEY_LENGTH = 64;

	/**
	 * The characters an NGSI-LD broker's query language reads as syntax and a {@link URI} still accepts, so a
	 * callback may well contain them. Scorpio 5.0.3 misses or rejects a stored hub whose callback holds one.
	 */
	@ParameterizedTest
	@ValueSource(strings = {"&", "(", ")", ";", ",", "'", "+", "%20", "=", "!", "*", "#", "@", "~", "$"})
	public void aCallbackHoldingQuerySyntaxStillYieldsPlainHex(String character) {
		String key = RegistrationKey.of(URI.create("https://listener.example.org/p" + character + "x"), RAW_QUERY);

		assertTrue(key.matches("[0-9a-f]{" + KEY_LENGTH + "}"),
				"The key has to be lower-case hex, whatever the callback holds: " + key);
	}

	@Test
	public void theSameCallbackAndRawQueryYieldTheSameKey() {
		assertEquals(RegistrationKey.of(URI.create(CALLBACK), RAW_QUERY),
				RegistrationKey.of(URI.create(CALLBACK), RAW_QUERY));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("differingRegistrations")
	public void differingRegistrationsYieldDifferentKeys(String description, String callback, String rawQuery) {
		assertNotEquals(RegistrationKey.of(URI.create(CALLBACK), RAW_QUERY),
				RegistrationKey.of(URI.create(callback), rawQuery), description);
	}

	private static Stream<Arguments> differingRegistrations() {
		return Stream.of(
				Arguments.of("Another callback.", "https://other.example.org/hub", RAW_QUERY),
				Arguments.of("Another raw query.", CALLBACK, "eventType=CatalogDeleteEvent"),
				Arguments.of("No raw query.", CALLBACK, null),
				Arguments.of("A callback differing in its last character only.", CALLBACK + "/", RAW_QUERY));
	}

	/**
	 * Without the length of each part in the hashed form, a value ending where the next one begins would make two
	 * different registrations share a key.
	 */
	@Test
	public void aValueMovedFromTheCallbackIntoTheRawQueryIsAnotherRegistration() {
		assertNotEquals(RegistrationKey.of(URI.create("https://listener.example.org/a"), "b"),
				RegistrationKey.of(URI.create("https://listener.example.org/"), "ab"));
	}

	@Test
	public void noRawQueryAndAnEmptyRawQueryAreTheSameRegistration() {
		assertEquals(RegistrationKey.of(URI.create(CALLBACK), null), RegistrationKey.of(URI.create(CALLBACK), ""));
	}

	@Test
	public void aRegistrationWithoutACallbackHasNoKey() {
		assertThrows(IllegalArgumentException.class, () -> RegistrationKey.of(null, RAW_QUERY));
	}
}
