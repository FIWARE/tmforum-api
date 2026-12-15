package org.fiware.tmforum.common.domain.subscription;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.common.test.NgsiLdRoundTrip;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hub's {@code registrationKey} is what {@code POST /hub} filters on, so it has to reach the NGSI-LD entity and
 * come back as the key of the callback and raw query it was stored with - and as a mapped attribute, not as an
 * unmapped property that would be written back a second time.
 */
class TMForumSubscriptionRoundTripTest {

	private static final String ID = "urn:ngsi-ld:tm-forum-subscription:1";
	private static final String REGISTRATION_KEY_ATTRIBUTE = "registrationKey";

	static Stream<Arguments> hubs() {
		return Stream.of(
				Arguments.of("A plain callback.", "https://listener.example.org/hub", "eventType=CatalogCreateEvent"),
				Arguments.of("A callback holding the broker's query syntax.",
						"https://listener.example.org/hub?a=1&b=2,3;c=4", "eventType=CatalogCreateEvent"),
				Arguments.of("No query at all.", "https://listener.example.org/hub", ""));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("hubs")
	public void theRegistrationKeyIsStoredAndReadBackAsADerivedAttribute(String description, String callback,
			String rawQuery) {
		TMForumSubscription hub = hub(callback, rawQuery);

		assertTrue(NgsiLdRoundTrip.toTree(hub).has(REGISTRATION_KEY_ATTRIBUTE),
				"The key has to be written to the entity: " + description);

		TMForumSubscription read = NgsiLdRoundTrip.roundTrip(hub, TMForumSubscription.class);

		assertEquals(hub.getRegistrationKey(), read.getRegistrationKey(), description);
		assertEquals(hub.getCallback(), read.getCallback(), description);
		assertEquals(hub.getRawQuery(), read.getRawQuery(), description);
		assertTrue(unmappedNames(read).stream().noneMatch(REGISTRATION_KEY_ATTRIBUTE::equals),
				"The key has to be consumed by its setter, not kept as an unmapped property that a later write "
						+ "would add next to the derived one: " + description);
	}

	private static List<String> unmappedNames(TMForumSubscription hub) {
		return hub.getAdditionalProperties() == null ? List.of()
				: hub.getAdditionalProperties().stream().map(UnmappedProperty::getName).toList();
	}

	private static TMForumSubscription hub(String callback, String rawQuery) {
		TMForumSubscription hub = new TMForumSubscription(ID);
		hub.setCallback(URI.create(callback));
		hub.setRawQuery(rawQuery);
		hub.setQuery(rawQuery);
		hub.setEventTypes(List.of("CatalogCreateEvent"));
		hub.setEntities(List.of("catalog"));
		hub.setFields(List.of());
		return hub;
	}
}
