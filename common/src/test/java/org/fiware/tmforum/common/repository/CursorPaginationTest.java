package org.fiware.tmforum.common.repository;

import org.fiware.ngsi.model.EntityVO;
import org.fiware.ngsi.model.PropertyVO;
import org.fiware.tmforum.common.exception.QueryException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class CursorPaginationTest {

    private static final String CREATED = "2026-01-01T00:00:00.000000Z";
    private static final String HREF = "urn:ngsi-ld:customer-bill:0002";

    private CursorPagination cursor(String sort, String token) {
        return new CursorPagination(sort, "state==\"new\"", token);
    }

    static EntityVO entity(String href) {
        EntityVO entity = new EntityVO().id(URI.create(href)).type("customer-bill").createdAt(Instant.parse(CREATED));
        entity.setAdditionalProperties("href", new PropertyVO().value(href));
        entity.setAdditionalProperties("billDate", new PropertyVO().value("2025-12-01T00:00:00Z"));
        return entity;
    }

    @Test
    void defaultCursorUsesBothValuesWithoutLookingUpThePreviousEntity() {
        CursorPagination first = cursor(null, "");
        String token = first.next(List.of(entity("urn:ngsi-ld:customer-bill:0001"), entity(HREF)), 2, 6);
        CursorPagination next = cursor(null, token);

        assertEquals("createdAt,href", next.orderBy());
        assertEquals("(state==\"new\");((createdAt>\"" + CREATED + "\")|(createdAt==\"" + CREATED
                + "\";href>\"" + HREF + "\"))", next.query());
    }

    @Test
    void timestampsKeepSixFractionalDigitsWhenInstantWouldDropTheTrailingZeroes() {
        CursorPagination first = cursor(null, "");
        EntityVO entity = entity(HREF).createdAt(Instant.parse("2026-01-01T00:00:00.009Z"));
        String query = cursor(null, first.next(List.of(entity), 1, 2)).query();
        assertTrue(query.contains("createdAt==\"2026-01-01T00:00:00.009000Z\""));
    }

    @Test
    void customDescendingSortIsAppliedBeforeTheDefaultTieBreakers() {
        CursorPagination first = cursor("billDate;desc", "");
        CursorPagination next = cursor("billDate;desc", first.next(List.of(entity(HREF)), 1, 3));

        assertEquals("billDate;desc,createdAt,href", next.orderBy());
        assertEquals("(state==\"new\");((billDate<\"2025-12-01T00:00:00Z\")"
                + "|(billDate==\"2025-12-01T00:00:00Z\";createdAt>\"" + CREATED + "\")"
                + "|(billDate==\"2025-12-01T00:00:00Z\";createdAt==\"" + CREATED + "\";href>\"" + HREF + "\"))",
                next.query());
    }

    @Test
    void preservesAnExplicitUniqueFinalSortIncludingItsDirection() {
        CursorPagination first = cursor("billDate,href;desc", "");
        CursorPagination next = cursor("billDate,href;desc", first.next(List.of(entity(HREF)), 1, 2));
        assertEquals("billDate,href;desc", next.orderBy());
        assertTrue(next.query().contains("href<\"" + HREF + "\""));
    }

    @Test
    void wrapsTheOriginalOrFilterBeforeIntersectingWithTheCursor() {
        String query = "state==\"new\"|state==\"onHold\"";
        CursorPagination first = new CursorPagination(null, query, "");
        CursorPagination next = new CursorPagination(null, query,
                first.next(List.of(entity(HREF)), 1, 2));
        assertTrue(next.query().startsWith("(" + query + ");("));
    }

    @Test
    void changingSortInvalidatesTheCursor() {
        String token = cursor(null, "").next(List.of(entity(HREF)), 1, 2);
        assertThrows(QueryException.class, () -> cursor("billDate", token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-token", "bnVsbA", "e30", "WzFd"})
    void malformedTokensAreRejected(String token) {
        assertThrows(QueryException.class, () -> cursor(null, token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "id,billDate", "type", "href,billDate", "billDate,billDate", "amount.value", "billDate;drop", "billDate,"})
    void unsupportedOrAmbiguousOrdersAreRejected(String sort) {
        assertThrows(QueryException.class, () -> cursor(sort, ""));
    }

    @Test
    void numericAndBooleanSortValuesKeepTheirTypes() {
        EntityVO entity = entity(HREF);
        entity.setAdditionalProperties("amount", new PropertyVO().value(12));
        entity.setAdditionalProperties("active", new PropertyVO().value(false));
        CursorPagination first = cursor("amount,active", "");
        String query = cursor("amount,active", first.next(List.of(entity), 1, 2)).query();
        assertTrue(query.contains("amount>12"));
        assertTrue(query.contains("amount==12;active==true"));
        assertTrue(query.contains("active==false;createdAt>"));
    }

    @Test
    void exactNumbersRoundTripWithoutRoundingAndFloatingPointKeysAreRejected() {
        EntityVO entity = entity(HREF);
        entity.setAdditionalProperties("amount", new PropertyVO().value(new BigDecimal("0.10000000000000000001")));
        CursorPagination first = cursor("amount", "");
        String query = cursor("amount", first.next(List.of(entity), 1, 2)).query();
        assertTrue(query.contains("amount>0.10000000000000000001"));
        entity.setAdditionalProperties("amount", new PropertyVO().value(0.1d));
        assertThrows(QueryException.class, () -> first.next(List.of(entity), 1, 2));
    }

    @Test
    void missingOrNonScalarValuesFailInsteadOfProducingAnIncompleteCursor() {
        EntityVO entity = entity(HREF);
        entity.getAdditionalProperties().remove("billDate");
        assertThrows(QueryException.class, () -> cursor("billDate", "").value(entity, "billDate"));
        entity.setAdditionalProperties("billDate", new PropertyVO().value(List.of("one", "two")));
        assertThrows(QueryException.class, () -> cursor("billDate", "").next(List.of(entity), 1, 2));
    }

    @Test
    void lastAndEmptyPagesHaveNoNextCursor() {
        CursorPagination cursor = cursor(null, "");
        assertNull(cursor.next(List.of(), 2, 0));
        assertNull(cursor.next(List.of(entity(HREF)), 2, 1));
        assertNull(cursor.next(List.of(entity(HREF)), 1, 1));
        assertNotNull(cursor.next(List.of(entity(HREF)), 1, null));
    }

    @Test
    @EnabledIfSystemProperty(named = "test.scorpio.url", matches = ".+")
    void liveScorpioTraversalSurvivesChangesAndDeletionOfTheCursorEntity() throws Exception {
        String broker = System.getProperty("test.scorpio.url");
        String marker = "cursor-test-" + UUID.randomUUID();
        String filter = "cursorProbe==\"" + marker + "\";status==\"created\"";
        List<Map<String, Object>> fixtures = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            String id = "urn:ngsi-ld:product:" + UUID.randomUUID();
            fixtures.add(Map.of("id", id, "type", "product", "@context", CONTEXT,
                    "cursorProbe", property(marker), "status", property("created"), "href", property(id),
                    "billDate", property("2026-01-0" + (1 + i % 2) + "T00:00:00Z"),
                    "tmfEscaped-createdAt", property("2025-01-0" + (1 + i % 3) + "T00:00:00Z")));
        }
        try {
            send("POST", broker + "/ngsi-ld/v1/entityOperations/create", fixtures, 201);
            List<EntityVO> original = rows(broker, filter, "createdAt,href", 200);
            assertEquals(32, original.size());
            Comparator<EntityVO> tieBreakers = Comparator.comparing(EntityVO::getCreatedAt)
                    .thenComparing(entity -> entity.getId().toString());
            for (String sort : List.of("createdAt", "billDate", "billDate;desc", "tmfEscaped-createdAt", "tmfEscaped-createdAt;desc")) {
                Comparator<EntityVO> expectedOrder = tieBreakers;
                if (!sort.equals("createdAt")) {
                    String field = sort.split(";")[0];
                    Comparator<EntityVO> dates = Comparator.comparing(entity ->
                            ((PropertyVO) entity.getAdditionalProperties().get(field)).getValue().toString());
                    expectedOrder = (sort.endsWith("desc") ? dates.reversed() : dates).thenComparing(tieBreakers);
                }
                List<URI> expected = original.stream().sorted(expectedOrder).map(EntityVO::getId).toList();
                List<URI> visited = new ArrayList<>();
                String token = "";
                for (int page = 0; page < 20; page++) {
                    CursorPagination cursor = new CursorPagination(sort, filter, token);
                    List<EntityVO> batch = rows(broker, cursor.query(), cursor.orderBy(), 2);
                    visited.addAll(batch.stream().map(EntityVO::getId).toList());
                    token = cursor.next(batch, 2, null);
                    if (token == null) {
                        break;
                    }
                }
                assertEquals(expected, visited, sort);
            }

            String firstUrl = broker + "/ngsi-ld/v1/entities/" + encode(original.getFirst().getId().toString());
            send("DELETE", firstUrl + "/attrs/billDate", null, 204);
            EntityVO missing = rows(broker, filter, "billDate;desc", 1).getFirst();
            assertEquals(original.getFirst().getId(), missing.getId(), "DESC must place missing sort values first.");
            assertThrows(QueryException.class, () -> new CursorPagination("billDate", filter, "")
                    .value(missing, "billDate"));
            send("PATCH", firstUrl + "/attrs", Map.of("@context", CONTEXT, "billDate",
                    property(((PropertyVO) original.getFirst().getAdditionalProperties().get("billDate")).getValue())), 204);

            List<URI> expected = original.stream().sorted(tieBreakers).map(EntityVO::getId).toList();
            List<URI> visited = new ArrayList<>();
            String token = "";
            for (int page = 0; page < 20; page++) {
                CursorPagination cursor = new CursorPagination(null, filter, token);
                List<EntityVO> batch = rows(broker, cursor.query(), cursor.orderBy(), 2);
                visited.addAll(batch.stream().map(EntityVO::getId).toList());
                token = cursor.next(batch, 2, null);
                if (token == null) {
                    break;
                }
                send("PATCH", broker + "/ngsi-ld/v1/entities/" + encode(batch.getFirst().getId().toString()) + "/attrs",
                        Map.of("@context", CONTEXT, "status", property("archived")), 204);
                send("DELETE", broker + "/ngsi-ld/v1/entities/" + encode(batch.getLast().getId().toString()), null, 204);
            }
            assertEquals(expected, visited);
        } finally {
            for (Map<String, Object> fixture : fixtures) {
                send("DELETE", broker + "/ngsi-ld/v1/entities/" + encode(fixture.get("id").toString()), null, 204, 404);
            }
            assertTrue(rows(broker, "cursorProbe==\"" + marker + "\"", "createdAt,href", 200).isEmpty());
        }
    }

    private static final String CONTEXT = "https://uri.etsi.org/ngsi-ld/v1/ngsi-ld-core-context-v1.9.jsonld";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Map<String, Object> property(Object value) {
        return Map.of("type", "Property", "value", value);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String send(String method, String url, Object body, int... accepted) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(java.time.Duration.ofSeconds(20)).header("Accept", "application/json");
        if (body != null) {
            request.header("Content-Type", "application/ld+json");
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            assertTrue(java.util.Arrays.stream(accepted).anyMatch(code -> code == response.statusCode()),
                    () -> method + " " + response.statusCode() + ": " + response.body());
            return response.body();
        }
    }

    private static List<EntityVO> rows(String broker, String query, String order, int limit) throws Exception {
        String response = send("GET", broker + "/ngsi-ld/v1/entities?type=product&options=sysAttrs&q=" + encode(query)
                + "&orderBy=" + encode(order) + "&limit=" + limit, null, 200);
        List<EntityVO> result = new ArrayList<>();
        for (Object item : JSON.readValue(response, List.class)) {
            Map<?, ?> row = (Map<?, ?>) item;
            EntityVO entity = new EntityVO().id(URI.create(row.get("id").toString())).type("product")
                    .createdAt(Instant.parse(row.get("createdAt").toString()));
            for (String field : List.of("href", "billDate", "tmfEscaped-createdAt")) {
                if (row.get(field) instanceof Map<?, ?> value) {
                    entity.setAdditionalProperties(field, new PropertyVO().value(value.get("value")));
                }
            }
            result.add(entity);
        }
        return result;
    }
}
