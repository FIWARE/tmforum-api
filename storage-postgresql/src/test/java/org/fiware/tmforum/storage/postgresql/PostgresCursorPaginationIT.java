package org.fiware.tmforum.storage.postgresql;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.Result;
import jakarta.inject.Inject;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.common.exception.QueryException;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.postgresql.DocumentTestEntities.TestCatalog;
import org.fiware.tmforum.storage.postgresql.DocumentTestEntities.TestLogicalResource;
import org.fiware.tmforum.storage.postgresql.DocumentTestEntities.TestResource;
import org.fiware.tmforum.storage.query.AttributePath;
import org.fiware.tmforum.storage.query.ComparisonOperator;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.fiware.tmforum.storage.query.QueryFilter.Comparison;
import org.fiware.tmforum.storage.query.SortKey;
import org.fiware.tmforum.storage.query.ValueType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.fiware.tmforum.storage.postgresql.PostgresStorage.QUALIFIED_ENTITY_TABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@MicronautTest(environments = PostgresStorage.ENVIRONMENT)
class PostgresCursorPaginationIT {

    private static final Instant CREATED = Instant.parse("2026-01-01T10:00:00.123456Z");
    private static final String[] TYPES = {TestCatalog.TYPE, TestResource.TYPE, TestLogicalResource.TYPE};

    @Inject
    PostgresEntityRepository repository;

    @Inject
    ConnectionFactory connectionFactory;

    @BeforeEach
    @AfterEach
    void cleanUp() {
        execute("DELETE FROM " + QUALIFIED_ENTITY_TABLE + " WHERE type = ANY($1)", (Object) TYPES);
    }

    @Test
    void continuesWhenEarlierRowsLeaveTheFilterAndTheLastVisitedRowIsDeleted() {
        TestCatalog first = create("z", CREATED, "same");
        TestCatalog lastVisited = create("a", CREATED.plusNanos(1_000), "same");
        TestCatalog third = create("b", CREATED.plusNanos(1_000), "same");
        TestCatalog fourth = create("c", CREATED.plusNanos(2_000), "same");
        EntityQuery query = query(List.of());

        PagedResult<TestCatalog> firstPage = page(2, query, "");
        assertEquals(List.of(first.getId(), lastVisited.getId()), ids(firstPage));
        assertNotNull(firstPage.nextCursor());
        TestCatalog patch = new TestCatalog(first.getId().toString());
        patch.setDescription("processed");
        repository.updateDomainEntity(first.getId().toString(), patch).block();
        repository.deleteDomainEntity(lastVisited.getId()).block();

        PagedResult<TestCatalog> next = page(2, query, firstPage.nextCursor());
        assertEquals(List.of(third.getId(), fourth.getId()), ids(next));
        assertNull(next.nextCursor());
        assertNull(next.totalCount());
        assertEquals(0, next.offset());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("orders")
    void visitsEveryRowOnceInTheExistingSortOrder(String description, List<SortKey> sort) {
        seed();
        EntityQuery query = query(sort);
        List<URI> expected = ids(repository.findEntities(0, 100, TestCatalog.class, query, null,
                TestCatalog.TYPE).block());
        assertEquals(8, expected.size());
        for (int limit : List.of(1, 2, 3)) {
            List<URI> visited = new ArrayList<>();
            String token = "";
            int calls = 0;
            do {
                assertTrue(++calls <= expected.size() + 1, "Continuation must always advance");
                PagedResult<TestCatalog> page = page(limit, query, token);
                assertTrue(page.items().size() <= limit);
                assertNull(page.totalCount());
                visited.addAll(ids(page));
                token = page.nextCursor();
            } while (token != null);
            assertEquals(expected, visited);
        }
    }

    static Stream<Arguments> orders() {
        Stream<Arguments> fields = Stream.of(false, true).flatMap(descending -> Stream.of(
                Arguments.of("string " + descending, List.of(key("name", ValueType.STRING, descending))),
                Arguments.of("date " + descending, List.of(key("lastUpdate", ValueType.DATE_TIME, descending))),
                Arguments.of("numeric precision " + descending, List.of(key("rank", ValueType.NUMBER, descending))),
                Arguments.of("boolean " + descending, List.of(key("active", ValueType.BOOLEAN, descending))),
                Arguments.of("href " + descending, List.of(key("href", ValueType.STRING, descending))),
                Arguments.of("extension " + descending, List.of(new SortKey(
                        new AttributePath(List.of("extension"), false), null, descending)))));
        return Stream.concat(fields, Stream.of(
                Arguments.of("default", List.of()),
                Arguments.of("mixed directions and ties", List.of(key("name", ValueType.STRING, true),
                        key("lastUpdate", ValueType.DATE_TIME, false), key("href", ValueType.STRING, true))),
                Arguments.of("nested value", List.of(key("nested.score", ValueType.NUMBER, true))),
                Arguments.of("all missing", List.of(key("missing", ValueType.STRING, false)))));
    }

    @Test
    void customSortContinuesAfterEveryVisitedRowIsDeleted() {
        seed();
        EntityQuery query = query(List.of(key("name", ValueType.STRING, true), key("href", ValueType.STRING, false)));
        List<URI> expected = ids(repository.findEntities(0, 100, TestCatalog.class, query, null,
                TestCatalog.TYPE).block());
        List<URI> visited = new ArrayList<>();
        String token = "";
        do {
            assertTrue(visited.size() < expected.size());
            PagedResult<TestCatalog> page = page(2, query, token);
            assertFalse(page.items().isEmpty());
            visited.addAll(ids(page));
            page.items().forEach(entity -> repository.deleteDomainEntity(entity.getId()).block());
            token = page.nextCursor();
        } while (token != null);
        assertEquals(expected, visited);
    }

    @Test
    void supportsNoQueryAndAnEmptyFinalPage() {
        create("a", CREATED, "a");
        TestCatalog last = create("b", CREATED, "b");
        PagedResult<TestCatalog> first = repository.findEntitiesAfter(1, TestCatalog.class, null, null,
                TestCatalog.TYPE, "").block();
        repository.deleteDomainEntity(last.getId()).block();
        PagedResult<TestCatalog> next = repository.findEntitiesAfter(1, TestCatalog.class, null, null,
                TestCatalog.TYPE, first.nextCursor()).block();
        assertTrue(next.items().isEmpty());
        assertNull(next.nextCursor());
    }

    @Test
    void keepsIdTypeAndCurrentVersionRestrictions() {
        TestCatalog first = create("a", CREATED, "same");
        TestCatalog second = create("b", CREATED, "same");
        create("excluded", CREATED, "same");
        repository.importDomainEntity(new TestResource("pg-cursor-resource"), CREATED, CREATED).block();
        execute("INSERT INTO " + QUALIFIED_ENTITY_TABLE
                + " (id, version, is_current, type, data, created_at)"
                + " SELECT id, 'old', false, type, data, created_at FROM " + QUALIFIED_ENTITY_TABLE + " WHERE id = $1",
                first.getId().toString());
        String allowedIds = first.getId() + "," + second.getId();
        PagedResult<TestCatalog> page = repository.findEntitiesAfter(1, TestCatalog.class, query(List.of()),
                allowedIds, TestCatalog.TYPE, "").block();
        assertEquals(List.of(first.getId()), ids(page));
        PagedResult<TestCatalog> next = repository.findEntitiesAfter(1, TestCatalog.class, query(List.of()),
                allowedIds, TestCatalog.TYPE, page.nextCursor()).block();
        assertEquals(List.of(second.getId()), ids(next));
        assertNull(next.nextCursor());
    }

    @Test
    void continuesAcrossPolymorphicTypes() {
        TestResource resource = new TestResource("pg-cursor-resource");
        resource.setName("a");
        TestLogicalResource logical = new TestLogicalResource("pg-cursor-logical");
        logical.setName("b");
        logical.setValue("subtype field");
        repository.importDomainEntity(resource, CREATED, CREATED).block();
        repository.importDomainEntity(logical, CREATED, CREATED).block();
        EntityQuery query = new EntityQuery(TestResource.class, null, List.of(key("name", ValueType.STRING, false)));
        Map<String, Class<? extends TestResource>> classes = Map.of(TestResource.TYPE, TestResource.class,
                TestLogicalResource.TYPE, TestLogicalResource.class);
        String types = TestResource.TYPE + "," + TestLogicalResource.TYPE;
        PagedResult<TestResource> first = repository.<TestResource>findEntitiesPolymorphicAfter(1, types, query, null, "",
                classes::get).block();
        assertEquals(List.of(resource.getId()), ids(first));
        repository.deleteDomainEntity(resource.getId()).block();
        PagedResult<TestResource> next = repository.<TestResource>findEntitiesPolymorphicAfter(1, types, query, null,
                first.nextCursor(), classes::get).block();
        assertEquals(List.of(logical.getId()), ids(next));
        assertEquals("subtype field", assertInstanceOf(TestLogicalResource.class, next.items().getFirst()).getValue());
        assertNull(next.nextCursor());
    }

    @Test
    void rejectsChangingSortBetweenPages() {
        create("a", CREATED, "a");
        create("b", CREATED, "b");
        String token = page(1, query(List.of(key("name", ValueType.STRING, false))), "").nextCursor();
        assertThrows(QueryException.class,
                () -> page(1, query(List.of(key("name", ValueType.STRING, true))), token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"!not-base64!", "[", "null", "{}",
            "{\"sort\":[],\"values\":[]}", "{\"sort\":[],\"values\":[null,\"id\"]}",
            "{\"sort\":[],\"values\":[\"invalid date\",\"id\"]}"})
    void rejectsMalformedCursorsEvenWithoutMatches(String value) {
        String token = value.equals("!not-base64!") ? value
                : Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        assertThrows(QueryException.class, () -> page(2, query(List.of()), token));
    }

    @Test
    void stillValidatesFilterPatternsBeforeReadingThePage() {
        EntityQuery query = new EntityQuery(TestCatalog.class,
                new Comparison(new AttributePath(List.of("name"), true), ComparisonOperator.REGEX,
                        ValueType.STRING, List.of("(")), List.of());
        assertThrows(QueryException.class, () -> page(2, query, ""));
    }

    private void seed() {
        List<String> names = Arrays.asList("same", "same", null, "Bravo", "alpha", null, "' OR TRUE --", "same");
        for (int i = 0; i < names.size(); i++) {
            TestCatalog catalog = new TestCatalog("pg-cursor-" + (8 - i));
            catalog.setName(names.get(i));
            catalog.setDescription("new");
            catalog.setLastUpdate(CREATED.plusMillis(i % 3));
            catalog.addAdditionalProperties("href", catalog.getId().toString());
            catalog.addAdditionalProperties("rank", new BigDecimal("10000000000000000000.0000000000000000000" + i));
            catalog.addAdditionalProperties("active", i % 2 == 0);
            catalog.addAdditionalProperties("nested", Map.of("score", i % 3));
            if (i > 1) {
                catalog.addAdditionalProperties("extension", i % 2 == 0 ? "value" : i);
            }
            repository.importDomainEntity(catalog, CREATED.plusNanos((i / 4) * 1_000L), CREATED).block();
        }
        execute("UPDATE " + QUALIFIED_ENTITY_TABLE + " SET data = data || '{\"extension\":null}'::jsonb WHERE id = $1",
                new TestCatalog("pg-cursor-8").getId().toString());
        TestCatalog excluded = create("excluded", CREATED, "excluded");
        excluded.setDescription("processed");
        repository.updateDomainEntity(excluded.getId().toString(), excluded).block();
    }

    private TestCatalog create(String suffix, Instant created, String name) {
        TestCatalog catalog = new TestCatalog("pg-cursor-" + suffix);
        catalog.setName(name);
        catalog.setDescription("new");
        repository.importDomainEntity(catalog, created, created).block();
        return catalog;
    }

    private static SortKey key(String name, ValueType type, boolean descending) {
        return new SortKey(new AttributePath(List.of(name.split("\\.")), true), type, descending);
    }

    private static EntityQuery query(List<SortKey> sort) {
        return new EntityQuery(TestCatalog.class,
                new Comparison(new AttributePath(List.of("description"), true), ComparisonOperator.EQUALS,
                        ValueType.STRING, List.of("new")), sort);
    }

    private PagedResult<TestCatalog> page(int limit, EntityQuery query, String token) {
        return repository.findEntitiesAfter(limit, TestCatalog.class, query, null, TestCatalog.TYPE, token).block();
    }

    private static List<URI> ids(PagedResult<? extends EntityWithId> page) {
        assertNotNull(page);
        return page.items().stream().map(EntityWithId::getId).toList();
    }

    private void execute(String sql, Object... bindings) {
        PostgresStatements.execute(connectionFactory, sql, statement -> {
            for (int i = 0; i < bindings.length; i++) {
                statement.bind(i, bindings[i]);
            }
            return statement;
        }, Result::getRowsUpdated).then().block();
    }
}
