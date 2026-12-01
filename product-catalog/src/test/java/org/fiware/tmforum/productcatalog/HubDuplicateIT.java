package org.fiware.tmforum.productcatalog;

import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import org.fiware.ngsi.api.EntitiesApiClient;
import org.fiware.productcatalog.api.EventsSubscriptionApiTestClient;
import org.fiware.productcatalog.model.EventSubscriptionInputVO;
import org.fiware.productcatalog.model.EventSubscriptionInputVOTestExample;
import org.fiware.productcatalog.model.EventSubscriptionVO;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.domain.subscription.TMForumSubscription;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code POST /hub} answers 409 for a callback that is already registered with the same query, whatever the callback
 * holds and whichever storage backend is under test.
 * <p>
 * Runs on every backend, unlike {@link EventSubscriptionApiIT}, which excludes Scorpio. The duplicate check used to
 * filter on the callback itself, and Scorpio reads several of the characters below as query syntax: it then
 * answered an empty result (the hub was registered twice) or a 400/500 (it could not be registered at all).
 * 5.0.3 fails 8 of these cases and 6.0.2 still fails 6 of them, while Orion-LD 1.9.0 and PostgreSQL were
 * unaffected. The check filters on the hub's registration key since.
 * </p>
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
// without, the test client will try to create an empty q subscription
@Property(name = "jackson.serialization-inclusion", value = "non_empty")
public class HubDuplicateIT extends AbstractApiIT {

	private static final String CALLBACK_PREFIX = "https://listener.example.org/hub";
	private static final String QUERY = "eventType=CatalogCreateEvent";
	private static final String OTHER_QUERY = "eventType=CatalogDeleteEvent";

	private final EventsSubscriptionApiTestClient eventsSubscriptionApiTestClient;

	public HubDuplicateIT(EventsSubscriptionApiTestClient eventsSubscriptionApiTestClient,
			EntitiesApiClient entitiesApiClient, ObjectMapper objectMapper, GeneralProperties generalProperties) {
		super(entitiesApiClient, objectMapper, generalProperties);
		this.eventsSubscriptionApiTestClient = eventsSubscriptionApiTestClient;
	}

	@Override
	protected String getEntityType() {
		return TMForumSubscription.TYPE_TM_FORUM_SUBSCRIPTION;
	}

	/**
	 * Characters an NGSI-LD broker's {@code q} reads as syntax and a {@code java.net.URI} accepts, so a callback may
	 * hold them. The ones a URI rejects ({@code " \ | < > [ ] { } ^} and a lone {@code %}) are answered with a 400
	 * before the duplicate check and are not registrations at all.
	 */
	@ParameterizedTest(name = "callback holding {0}")
	@ValueSource(strings = {"&", "(", ")", ";", ",", "'", "+", "%20", "=", "!", "*", "#", "@", "~", "$"})
	public void registeringTheSameCallbackTwiceConflictsWhateverItHolds(String character) throws Exception {
		String callback = CALLBACK_PREFIX + "/p" + character + "x";

		assertEquals(HttpStatus.CREATED, register(callback, QUERY).getStatus(),
				"The first registration of the callback should succeed.");
		assertEquals(HttpStatus.CONFLICT, register(callback, QUERY).getStatus(),
				"Registering the same callback with the same query again is a duplicate.");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("otherRegistrations")
	public void anotherRegistrationOfTheSameCallbackIsCreated(String description, String firstQuery,
			String secondQuery) throws Exception {
		String callback = CALLBACK_PREFIX + "/p&x";

		assertEquals(HttpStatus.CREATED, register(callback, firstQuery).getStatus(), description);
		assertEquals(HttpStatus.CREATED, register(callback, secondQuery).getStatus(),
				"Only the same callback with the same query is a duplicate: " + description);
	}

	private static Stream<Arguments> otherRegistrations() {
		return Stream.of(
				Arguments.of("Another query on the same callback.", QUERY, OTHER_QUERY),
				Arguments.of("A query added to a callback registered without one.", null, QUERY),
				Arguments.of("A query dropped from a callback registered with one.", QUERY, null));
	}

	@ParameterizedTest(name = "query {0}")
	@ValueSource(strings = {QUERY, "eventType=CatalogCreateEvent&fields=name,description"})
	public void registeringTheSameQueryTwiceConflicts(String query) throws Exception {
		String callback = CALLBACK_PREFIX + "/queries";

		assertEquals(HttpStatus.CREATED, register(callback, query).getStatus(),
				"The first registration of the query should succeed.");
		assertEquals(HttpStatus.CONFLICT, register(callback, query).getStatus(),
				"Registering the same callback with the same query again is a duplicate.");
	}

	/** A null query is left out of the request body by the {@code non_empty} inclusion, i.e. no query is sent. */
	private HttpResponse<EventSubscriptionVO> register(String callback, String query) throws Exception {
		EventSubscriptionInputVO listener = EventSubscriptionInputVOTestExample.build()
				.callback(callback)
				.query(query);
		return callAndCatch(() -> eventsSubscriptionApiTestClient.registerListener(null, listener));
	}
}
