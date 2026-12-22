package org.fiware.tmforum.common.rest;

import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.context.ServerRequestContext;
import org.fiware.tmforum.common.CommonConstants;
import org.fiware.tmforum.common.filter.PaginationFilter;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.exception.TmForumException;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.exception.TmForumExceptionReason;
import org.fiware.tmforum.common.querying.MyPojo;
import org.fiware.tmforum.common.querying.ParsedQuery;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.querying.QueryParser;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageErrorReason;
import org.fiware.tmforum.storage.StorageException;
import org.fiware.tmforum.storage.StorageOperation;
import org.fiware.tmforum.storage.query.AttributePath;
import org.fiware.tmforum.storage.query.ComparisonOperator;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.fiware.tmforum.storage.query.QueryFilter;
import org.fiware.tmforum.storage.query.QueryFilter.Comparison;
import org.fiware.tmforum.storage.query.SortKey;
import org.fiware.tmforum.storage.query.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AbstractApiControllerTest {

	@Test
	void cursorListingForwardsFiltersAndPreservesParametersForLinks() {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		HttpRequest<?> request = HttpRequest.GET("/resource?cursor=&status=new&sort=-createdAt&limit=2");
		when(repository.findEntitiesAfter(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 2, null, "next-token")));

		ServerRequestContext.with(request, () -> {
			controller.list(null, 2, "my-pojo", MyPojo.class).block();
		});

		QueryParser parser = new QueryParser(new GeneralProperties());
		EntityQuery expected = new EntityQuery(MyPojo.class, parser.parse(MyPojo.class, "status=new").filter(),
				parser.parseSort(MyPojo.class, java.util.Map.of("sort", List.of("-createdAt"))));
		verify(repository).findEntitiesAfter(eq(2), eq(MyPojo.class), eq(expected),
				isNull(), eq("my-pojo"), eq(""));
		assertEquals("-createdAt", request.getParameters().get("sort"));
		assertEquals(true, request.getAttribute(PaginationFilter.CURSOR_ATTR, Boolean.class).orElse(false));
		assertEquals("next-token", request.getAttribute(PaginationFilter.NEXT_CURSOR_ATTR, String.class).orElse(null));
	}

	@Test
	void polymorphicCursorListingForwardsIdsAndAllTypesTogether() {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		HttpRequest<?> request = HttpRequest.GET("/resource?cursor=token&id=urn:ngsi-ld:my-pojo:one");
		when(repository.findEntitiesPolymorphicAfter(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 2, null)));

		ServerRequestContext.with(request, () -> {
			controller.listPolymorphic(null, 2, "my-pojo,subtype", MyPojo.class, type -> MyPojo.class).block();
		});

		verify(repository).findEntitiesPolymorphicAfter(eq(2), eq("my-pojo,subtype"), any(),
				eq("urn:ngsi-ld:my-pojo:one"), eq("token"), any());
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"cursor=&offset=0", "cursor=token&offset=2", "cursor=one&cursor=two"})
	void bothListPathsRejectOffsetOrRepeatedCursor(String parameters) {
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), mock(EntityRepository.class));
		HttpRequest<?> request = HttpRequest.GET("/resource?" + parameters);
		ServerRequestContext.with(request, () -> {
			assertThrows(TmForumException.class, () -> controller.list(null, 2, "my-pojo", MyPojo.class));
			assertThrows(TmForumException.class, () -> controller.listPolymorphic(null, 2, "my-pojo", MyPojo.class,
					type -> MyPojo.class));
		});
	}

	private static final String LIST_TYPE = "my-pojo";
	private static final String POLYMORPHIC_TYPES = LIST_TYPE + ",my-sub-pojo";
	private static final String FOREIGN_TYPE = "product-offering";
	private static final String COLOR_VALUE = "Red";
	private static final String COLOR_FILTER = "color=" + COLOR_VALUE;
	private static final AttributePath COLOR_PATH = new AttributePath(List.of("color"), true);
	private static final String COLOR_SORT = "sort=-color";
	private static final String PATCH_ID = "urn:ngsi-ld:my-pojo:1";
	private static final URI PATCH_URI = URI.create(PATCH_ID);

	private static class TestController extends AbstractApiController<MyPojo> {
		TestController(QueryParser queryParser, EntityRepository repository) {
			super(queryParser, null, repository, null);
		}
	}

	@Test
	public void listPolymorphicForwardsTheIdFilterToTheRepository() {
		// Regression test: listPolymorphic used to only forward "type" and "query" from the
		// parsed request to the repository, silently dropping any ?id= filter - even though it
		// was correctly parsed into ParsedQuery.ids(). The non-polymorphic list() already forwarded
		// it; listPolymorphic must do the same.
		GeneralProperties properties = new GeneralProperties();
		QueryParser queryParser = new QueryParser(new GeneralProperties());
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(queryParser, repository);

		String requestedId = "urn:ngsi-ld:software-specification:0e2d5c4a-cf51-43cf-a510-dff06f62f4a3";
		HttpRequest<?> request = HttpRequest.GET("/resourceSpecification?id=" + requestedId + "&fields=lifecycleStatus");

		when(repository.findEntitiesPolymorphic(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 10, null)));

		ServerRequestContext.with(request, () -> {
			controller.listPolymorphic(0, 10, "software-specification,resource-specification", MyPojo.class,
					type -> MyPojo.class).block();
		});

		verify(repository).findEntitiesPolymorphic(any(), any(), any(), any(), eq(requestedId), any());
	}

	/**
	 * A non-integer offset/limit is bound as null by Micronaut, because the generated api interfaces
	 * declare them as nullable Integers. Without an explicit check, the invalid value is therefore
	 * indistinguishable from an absent one and the request is answered with the default page instead
	 * of being rejected.
	 *
	 * @param message     description of the concrete case
	 * @param queryString query string of the listing request
	 */
	@ParameterizedTest
	@MethodSource("provideNonIntegerPaginationParameters")
	public void listRejectsNonIntegerPaginationParameters(String message, String queryString) {
		TestController controller = new TestController(new QueryParser(new GeneralProperties()),
				mock(EntityRepository.class));
		HttpRequest<?> request = HttpRequest.GET("/resource" + queryString);

		Supplier<TmForumException> assertion = () -> assertThrows(TmForumException.class,
				() -> controller.list(null, null, null, MyPojo.class), message);
		TmForumException exception = ServerRequestContext.with(request, assertion);

		assertEquals(TmForumExceptionReason.INVALID_DATA, exception.getExceptionReason(), message);
	}

	@ParameterizedTest
	@MethodSource("provideNonIntegerPaginationParameters")
	public void listPolymorphicRejectsNonIntegerPaginationParameters(String message, String queryString) {
		TestController controller = new TestController(new QueryParser(new GeneralProperties()),
				mock(EntityRepository.class));
		HttpRequest<?> request = HttpRequest.GET("/resource" + queryString);

		Supplier<TmForumException> assertion = () -> assertThrows(TmForumException.class,
				() -> controller.listPolymorphic(null, null, null, MyPojo.class, type -> MyPojo.class), message);
		TmForumException exception = ServerRequestContext.with(request, assertion);

		assertEquals(TmForumExceptionReason.INVALID_DATA, exception.getExceptionReason(), message);
	}

	private static Stream<Arguments> provideNonIntegerPaginationParameters() {
		return Stream.of(
				Arguments.of("A non-numeric limit should be rejected.", "?limit=my-non-int"),
				Arguments.of("A non-numeric offset should be rejected.", "?offset=my-non-int"),
				Arguments.of("A decimal limit should be rejected.", "?limit=1.5"),
				Arguments.of("A decimal offset should be rejected.", "?offset=1.5"),
				Arguments.of("An empty limit should be rejected.", "?limit="),
				Arguments.of("A limit exceeding the integer range should be rejected.", "?limit=99999999999"),
				Arguments.of("Invalid values should be rejected next to a valid filter.",
						"?name=my-name&limit=my-non-int"));
	}

	/**
	 * The rejection has to stay limited to the invalid values - properly provided integers still have
	 * to be passed on to the repository.
	 */
	@Test
	public void listAcceptsIntegerPaginationParameters() {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		HttpRequest<?> request = HttpRequest.GET("/resource?offset=10&limit=5");
		when(repository.findEntities(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 10, 5, null)));

		ServerRequestContext.with(request, () -> {
			controller.list(10, 5, null, MyPojo.class).block();
		});

		verify(repository).findEntities(eq(10), eq(5), any(), any(), any(), any());
	}

	/**
	 * DELETE used to check only that the id is an NGSI-LD id, so an id of another type deleted that other entity
	 * through this endpoint and answered 204, while GET and PATCH on the same URL answered 404.
	 */
	@ParameterizedTest
	@MethodSource("provideForeignIds")
	public void deleteRejectsAnIdOfAnotherType(String message, String id) {
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()),
				mock(EntityRepository.class));
		controller.setEventPublisher(publisher);

		TmForumException exception = assertThrows(TmForumException.class,
				() -> controller.delete(id, MyPojo.class, LIST_TYPE), message);

		assertEquals(TmForumExceptionReason.NOT_FOUND, exception.getExceptionReason(), message);
		verifyNoInteractions(publisher);
	}

	private static Stream<Arguments> provideForeignIds() {
		return Stream.of(
				Arguments.of("An id of another type should not be deleted.", "urn:ngsi-ld:category:1"),
				Arguments.of("A non-ngsi-ld id should not be deleted.", "not-an-id"),
				Arguments.of("An id without a type segment should not be deleted.", "urn:ngsi-ld"));
	}

	@ParameterizedTest
	@MethodSource("provideOwnedIds")
	public void deletePassesAnIdOfAnAcceptedTypeToThePublisher(String acceptedTypes, String id,
			List<String> expectedTypes) {
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		when(publisher.deleteWithEvent(any(), any())).thenReturn(Mono.empty());
		EntityRepository repository = mock(EntityRepository.class);
		// the gated read precedes the delete, so the entity has to be readable
		when(repository.get(any(), any())).thenReturn(Mono.just(new MyPojo(id)));
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		controller.setEventPublisher(publisher);

		controller.delete(id, MyPojo.class, acceptedTypes).block();

		verify(publisher).deleteWithEvent(URI.create(id), expectedTypes);
	}

	private static Stream<Arguments> provideOwnedIds() {
		return Stream.of(
				Arguments.of(LIST_TYPE, "urn:ngsi-ld:" + LIST_TYPE + ":1", List.of(LIST_TYPE)),
				// a polymorphic endpoint owns every registered sub-type, so each of them stays deletable
				Arguments.of(LIST_TYPE + ",sub-pojo", "urn:ngsi-ld:sub-pojo:1", List.of(LIST_TYPE, "sub-pojo")),
				Arguments.of(LIST_TYPE + ", sub-pojo", "urn:ngsi-ld:" + LIST_TYPE + ":1",
						List.of(LIST_TYPE, "sub-pojo")));
	}

	/**
	 * An unbounded limit would make the storage read, count and map every stored entity of the requested types in
	 * one request, so anything above the maximum is clamped to it instead of being served.
	 */
	@ParameterizedTest
	@MethodSource("provideLimits")
	public void listClampsTheLimitToTheMaximum(Integer requestedLimit, int expectedLimit) {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		when(repository.findEntities(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, expectedLimit, null)));
		when(repository.findEntitiesPolymorphic(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, expectedLimit, null)));

		ServerRequestContext.with(HttpRequest.GET("/resource"), () -> {
			controller.list(0, requestedLimit, LIST_TYPE, MyPojo.class).block();
			controller.listPolymorphic(0, requestedLimit, LIST_TYPE, MyPojo.class, type -> MyPojo.class).block();
		});

		verify(repository).findEntities(any(), eq(expectedLimit), any(), any(), any(), any());
		verify(repository).findEntitiesPolymorphic(any(), eq(expectedLimit), any(), any(), any(), any());
	}

	private static Stream<Arguments> provideLimits() {
		return Stream.of(
				Arguments.of(null, CommonConstants.DEFAULT_LIMIT),
				Arguments.of(1, 1),
				Arguments.of(CommonConstants.MAX_LIMIT - 1, CommonConstants.MAX_LIMIT - 1),
				Arguments.of(CommonConstants.MAX_LIMIT, CommonConstants.MAX_LIMIT),
				Arguments.of(CommonConstants.MAX_LIMIT + 1, CommonConstants.MAX_LIMIT),
				Arguments.of(Integer.MAX_VALUE, CommonConstants.MAX_LIMIT));
	}

	@ParameterizedTest
	@MethodSource("provideInvalidPagination")
	public void listRejectsAnOutOfRangePaginationParameter(String message, Integer offset, Integer limit) {
		TestController controller = new TestController(new QueryParser(new GeneralProperties()),
				mock(EntityRepository.class));

		Supplier<TmForumException> assertion = () -> assertThrows(TmForumException.class,
				() -> controller.list(offset, limit, LIST_TYPE, MyPojo.class), message);
		TmForumException exception = ServerRequestContext.with(HttpRequest.GET("/resource"), assertion);

		assertEquals(TmForumExceptionReason.INVALID_DATA, exception.getExceptionReason(), message);
	}

	private static Stream<Arguments> provideInvalidPagination() {
		return Stream.of(
				Arguments.of("A limit below one should be rejected.", 0, 0),
				Arguments.of("A negative limit should be rejected.", 0, -1),
				Arguments.of("A negative offset should be rejected.", -1, 10));
	}

	@ParameterizedTest
	@MethodSource("provideListQueries")
	public void listPassesTheParsedFilterAndSortToTheRepository(String queryString, EntityQuery expected) {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		when(repository.findEntities(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 10, null)));

		ServerRequestContext.with(HttpRequest.GET("/resource?" + queryString), () -> {
			controller.list(0, 10, LIST_TYPE, MyPojo.class).block();
		});

		verify(repository).findEntities(any(), any(), eq(MyPojo.class), eq(expected), any(), eq(LIST_TYPE));
	}

	@ParameterizedTest
	@MethodSource("provideListQueries")
	public void listPolymorphicPassesTheParsedFilterAndSortToTheRepository(String queryString, EntityQuery expected) {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		when(repository.findEntitiesPolymorphic(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 10, null)));

		ServerRequestContext.with(HttpRequest.GET("/resource?" + queryString), () -> {
			controller.listPolymorphic(0, 10, LIST_TYPE, MyPojo.class, type -> MyPojo.class).block();
		});

		verify(repository).findEntitiesPolymorphic(any(), any(), eq(LIST_TYPE), eq(expected), any(), any());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("provideNarrowingTypes")
	public void listsPassATypeFilterThatNarrowsTheEndpointTypes(String message, String typeFilter) {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(parsingTypes(typeFilter), repository);
		when(repository.findEntities(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 10, null)));
		when(repository.findEntitiesPolymorphic(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(new PagedResult<>(List.of(), 0, 10, null)));

		ServerRequestContext.with(HttpRequest.GET("/resource?type=" + typeFilter), () -> {
			controller.list(0, 10, POLYMORPHIC_TYPES, MyPojo.class).block();
			controller.listPolymorphic(0, 10, POLYMORPHIC_TYPES, MyPojo.class, type -> MyPojo.class).block();
		});

		verify(repository).findEntities(any(), any(), any(), any(), any(), eq(typeFilter));
		verify(repository).findEntitiesPolymorphic(any(), any(), eq(typeFilter), any(), any(), any());
	}

	/**
	 * A parser that routes the filter into {@code ParsedQuery.types()}, as it does for a class whose {@code type}
	 * resolves to a single-segment path; the test classes resolve it to an extension attribute instead.
	 */
	private static QueryParser parsingTypes(String types) {
		QueryParser parser = spy(new QueryParser(new GeneralProperties()));
		doReturn(new ParsedQuery(null, types, null)).when(parser).parse(any(), any());
		return parser;
	}

	private static Stream<Arguments> provideNarrowingTypes() {
		return Stream.of(
				Arguments.of("One of the endpoint's types may be selected.", LIST_TYPE),
				Arguments.of("All of the endpoint's types may be selected.", POLYMORPHIC_TYPES));
	}

	/** A type outside the endpoint's would be mapped to its class and pass the access policy ungoverned (AP-12). */
	@ParameterizedTest(name = "{0}")
	@MethodSource("provideWideningTypes")
	public void listsRejectATypeFilterThatWidensTheEndpointTypes(String message, String typeFilter) {
		EntityRepository repository = mock(EntityRepository.class);
		TestController controller = new TestController(parsingTypes(typeFilter), repository);
		HttpRequest<?> request = HttpRequest.GET("/resource?type=" + typeFilter);

		Supplier<TmForumException> list = () -> assertThrows(TmForumException.class,
				() -> controller.list(0, 10, POLYMORPHIC_TYPES, MyPojo.class), message);
		Supplier<TmForumException> listPolymorphic = () -> assertThrows(TmForumException.class,
				() -> controller.listPolymorphic(0, 10, POLYMORPHIC_TYPES, MyPojo.class, type -> MyPojo.class), message);

		assertEquals(TmForumExceptionReason.INVALID_DATA, ServerRequestContext.with(request, list).getExceptionReason(),
				message);
		assertEquals(TmForumExceptionReason.INVALID_DATA,
				ServerRequestContext.with(request, listPolymorphic).getExceptionReason(), message);
		verify(repository, never()).findEntities(any(), any(), any(), any(), any(), any());
		verify(repository, never()).findEntitiesPolymorphic(any(), any(), any(), any(), any(), any());
	}

	private static Stream<Arguments> provideWideningTypes() {
		return Stream.of(
				Arguments.of("A type of another endpoint is rejected.", FOREIGN_TYPE),
				Arguments.of("A foreign type next to an own one is rejected.", LIST_TYPE + "," + FOREIGN_TYPE));
	}

	private static Stream<Arguments> provideListQueries() {
		QueryFilter colorFilter = new Comparison(COLOR_PATH, ComparisonOperator.EQUALS, ValueType.STRING,
				List.of(COLOR_VALUE));
		SortKey colorSort = new SortKey(COLOR_PATH, ValueType.STRING, true);
		return Stream.of(
				Arguments.of("fields=color", null),
				Arguments.of(COLOR_FILTER, new EntityQuery(MyPojo.class, colorFilter, List.of())),
				Arguments.of(COLOR_SORT, new EntityQuery(MyPojo.class, null, List.of(colorSort))),
				Arguments.of(COLOR_FILTER + "&" + COLOR_SORT,
						new EntityQuery(MyPojo.class, colorFilter, List.of(colorSort))));
	}

	@Test
	public void patchAnswersNotFoundWithoutCheckingOrWritingWhenTheGatedReadIsEmpty() {
		EntityRepository repository = mock(EntityRepository.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = controllerWithPublisher(repository, publisher);
		when(repository.get(PATCH_URI, MyPojo.class)).thenReturn(Mono.empty());
		AtomicBoolean checked = new AtomicBoolean();
		Mono<Object> checkingMono = Mono.fromCallable(() -> checked.getAndSet(true));

		TmForumException error = assertThrows(TmForumException.class,
				() -> controller.patch(PATCH_ID, new MyPojo(PATCH_ID), checkingMono, MyPojo.class).block());

		assertEquals(TmForumExceptionReason.NOT_FOUND, error.getExceptionReason());
		assertFalse(checked.get(), "The checking mono must not run for an unreadable entity.");
		verify(publisher, never()).updateWithEvent(any(), any(), any());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("providePatchOverloads")
	public void patchChecksInTheRequestContextAfterAnOffThreadRead(String overload, boolean withStored) {
		EntityRepository repository = mock(EntityRepository.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = controllerWithPublisher(repository, publisher);
		MyPojo patch = new MyPojo(PATCH_ID);
		when(repository.get(PATCH_URI, MyPojo.class))
				.thenReturn(Mono.just(new MyPojo(PATCH_ID)).publishOn(Schedulers.boundedElastic()));
		when(publisher.updateWithEvent(PATCH_ID, patch, MyPojo.class)).thenReturn(Mono.just(patch));
		AtomicBoolean requestWhenBuilt = new AtomicBoolean(!withStored);
		AtomicBoolean requestWhenSubscribed = new AtomicBoolean();
		Mono<Object> checkingMono = Mono.fromCallable(() -> {
			requestWhenSubscribed.set(ServerRequestContext.currentRequest().isPresent());
			return patch;
		});

		// built in the request, blocked outside it: only the propagation can carry the request into the check
		Mono<MyPojo> patched = ServerRequestContext.with(HttpRequest.PATCH("/resource", patch),
				(Supplier<Mono<MyPojo>>) () -> withStored
						? controller.patch(PATCH_ID, patch, stored -> {
					requestWhenBuilt.set(ServerRequestContext.currentRequest().isPresent());
					return checkingMono;
				}, MyPojo.class)
						: controller.patch(PATCH_ID, patch, checkingMono, MyPojo.class));
		patched.block();

		assertTrue(requestWhenBuilt.get(), "The checking function must see the request.");
		assertTrue(requestWhenSubscribed.get(), "The check must be subscribed with the request.");
	}

	private static Stream<Arguments> providePatchOverloads() {
		return Stream.of(
				Arguments.of("Mono check", false),
				Arguments.of("Function check", true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("provideWritesEnteredOffThread")
	public void inRequestContextRestoresTheRequestForAWriteEnteredOffThread(String write,
			BiFunction<TestController, Mono<MyPojo>, Mono<MyPojo>> enter) {
		EntityRepository repository = mock(EntityRepository.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = controllerWithPublisher(repository, publisher);
		MyPojo entity = new MyPojo(PATCH_ID);
		when(repository.get(PATCH_URI, MyPojo.class)).thenReturn(Mono.just(entity));
		when(publisher.createWithEvent(entity)).thenReturn(Mono.empty());
		when(publisher.updateWithEvent(eq(PATCH_ID), any(MyPojo.class), eq(MyPojo.class))).thenReturn(Mono.just(entity));
		AtomicBoolean requestWhenChecked = new AtomicBoolean();
		Mono<MyPojo> checkingMono = Mono.fromCallable(() -> {
			requestWhenChecked.set(ServerRequestContext.currentRequest().isPresent());
			return entity;
		});
		PropagatedContext captured = ServerRequestContext.with(HttpRequest.POST("/resource", entity),
				(Supplier<PropagatedContext>) PropagatedContext::getOrEmpty);

		Mono.just(entity)
				.publishOn(Schedulers.boundedElastic())
				.flatMap(e -> controller.inRequestContext(captured, () -> enter.apply(controller, checkingMono)))
				.block();

		assertTrue(requestWhenChecked.get(), "The check must see the request restored by inRequestContext.");
	}

	private static Stream<Arguments> provideWritesEnteredOffThread() {
		return Stream.of(
				Arguments.of("create", (BiFunction<TestController, Mono<MyPojo>, Mono<MyPojo>>)
						(controller, check) -> controller.create(check, MyPojo.class)),
				Arguments.of("patch", (BiFunction<TestController, Mono<MyPojo>, Mono<MyPojo>>)
						(controller, check) -> controller.patch(PATCH_ID, new MyPojo(PATCH_ID), check,
								MyPojo.class)));
	}

	@ParameterizedTest
	@MethodSource("provideRejectedUpdates")
	public void patchMapsARejectedUpdateToItsTmForumReason(StorageErrorReason storageReason,
			TmForumExceptionReason expectedReason) {
		EntityRepository repository = mock(EntityRepository.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = controllerWithPublisher(repository, publisher);
		MyPojo patch = new MyPojo(PATCH_ID);
		when(repository.get(PATCH_URI, MyPojo.class)).thenReturn(Mono.just(new MyPojo(PATCH_ID)));
		when(publisher.updateWithEvent(PATCH_ID, patch, MyPojo.class)).thenReturn(
				Mono.error(new StorageException(StorageOperation.UPDATE, storageReason, "rejected")));

		TmForumException error = assertThrows(TmForumException.class,
				() -> controller.patch(PATCH_ID, patch, Mono.just(patch), MyPojo.class).block());

		assertEquals(expectedReason, error.getExceptionReason());
	}

	private static Stream<Arguments> provideRejectedUpdates() {
		return Stream.of(
				Arguments.of(StorageErrorReason.CONFLICT, TmForumExceptionReason.CONFLICT),
				Arguments.of(StorageErrorReason.INVALID_DATA, TmForumExceptionReason.INVALID_DATA),
				// the entity was deleted between the gated read and the update
				Arguments.of(StorageErrorReason.NOT_FOUND, TmForumExceptionReason.NOT_FOUND),
				Arguments.of(StorageErrorReason.UNKNOWN, TmForumExceptionReason.UNKNOWN));
	}

	@Test
	public void deleteReadsTheEntityBeforeDeletingIt() {
		EntityRepository repository = mock(EntityRepository.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = controllerWithPublisher(repository, publisher);
		when(repository.get(PATCH_URI, MyPojo.class)).thenReturn(Mono.just(new MyPojo(PATCH_ID)));
		when(publisher.deleteWithEvent(PATCH_URI, List.of(LIST_TYPE))).thenReturn(Mono.empty());

		HttpResponse<Object> response = controller.delete(PATCH_ID, MyPojo.class, LIST_TYPE).block();

		assertEquals(HttpStatus.NO_CONTENT, response.getStatus());
		InOrder order = inOrder(repository, publisher);
		order.verify(repository).get(PATCH_URI, MyPojo.class);
		order.verify(publisher).deleteWithEvent(PATCH_URI, List.of(LIST_TYPE));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("provideUndeletableIds")
	public void deleteAnswersNotFoundWithoutDeletingWhenTheGatedReadFails(String description, String id,
			boolean read) {
		EntityRepository repository = mock(EntityRepository.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		TestController controller = controllerWithPublisher(repository, publisher);
		when(repository.get(any(), any())).thenReturn(Mono.empty());

		TmForumException error = assertThrows(TmForumException.class,
				() -> controller.delete(id, MyPojo.class, LIST_TYPE).block());

		assertEquals(TmForumExceptionReason.NOT_FOUND, error.getExceptionReason());
		verify(repository, times(read ? 1 : 0)).get(any(), any());
		// never called, not only never subscribed: an eager .then(deleteWithEvent(...)) fails this
		verify(publisher, never()).deleteWithEvent(any(), any());
	}

	private static Stream<Arguments> provideUndeletableIds() {
		return Stream.of(
				Arguments.of("unreadable or missing entity", PATCH_ID, true),
				Arguments.of("non-NGSI-LD id", "not-an-ngsi-ld-id", false));
	}

	private static TestController controllerWithPublisher(EntityRepository repository,
			EntityEventPublisher publisher) {
		TestController controller = new TestController(new QueryParser(new GeneralProperties()), repository);
		controller.setEventPublisher(publisher);
		return controller;
	}
}
