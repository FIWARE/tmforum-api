package org.fiware.tmforum.storage.postgresql;

import org.fiware.tmforum.common.exception.QueryException;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.fiware.tmforum.storage.query.SortKey;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

/** Continuation over the PostgreSQL list order, including its creation-time and id tiebreaker. */
final class PostgresCursorPagination {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final List<SortKey> sort;
    private final List<Key> keys = new ArrayList<>();
    private final List<Object> bindings = new ArrayList<>();
    private final String condition;

    PostgresCursorPagination(JsonbQueryRenderer renderer, EntityQuery query, String token, int firstParameter) {
        sort = query == null ? List.of() : query.sort();
        for (SortKey key : sort) {
            SqlFragment expression = renderer.sortExpression(query.queryClass(), key, firstParameter + bindings.size());
            bindings.addAll(expression.bindings());
            String type = key.valueType() == null ? "jsonb" : switch (key.valueType()) {
                case STRING, DATE_TIME -> "text";
                case NUMBER -> "numeric";
                case BOOLEAN -> "boolean";
            };
            keys.add(new Key(expression.sql(), type, key.descending()));
        }
        keys.add(new Key("created_at", "timestamptz", false));
        keys.add(new Key("id", "text", false));
        if (token != null && token.isEmpty()) {
            condition = "TRUE";
            return;
        }

        Cursor cursor = decode(token);
        List<String> branches = new ArrayList<>();
        List<String> equalities = new ArrayList<>();
        for (int i = 0; i < sort.size(); i++) {
            Key key = keys.get(i);
            String value = cursor.values().get(i);
            if (value == null) {
                equalities.add("(" + key.sql() + ") IS NULL");
                continue;
            }
            String parameter = "$" + (firstParameter + bindings.size()) + "::" + key.type();
            bindings.add(value);
            List<String> branch = new ArrayList<>(equalities);
            // Both ascending and descending PostgreSQL list keys put SQL NULLs last.
            branch.add("((" + key.sql() + ") " + (key.descending() ? "<" : ">") + " " + parameter
                    + " OR (" + key.sql() + ") IS NULL)");
            branches.add("(" + String.join(" AND ", branch) + ")");
            equalities.add("(" + key.sql() + ") = " + parameter);
        }
        // The native keys are non-null and ascending; a row comparison also uses the existing creation index.
        String created = "$" + (firstParameter + bindings.size()) + "::timestamptz";
        bindings.add(cursor.values().get(sort.size()));
        String id = "$" + (firstParameter + bindings.size()) + "::text";
        bindings.add(cursor.values().get(sort.size() + 1));
        equalities.add("(created_at, id) > (" + created + ", " + id + ")");
        branches.add("(" + String.join(" AND ", equalities) + ")");
        condition = "(" + String.join(" OR ", branches) + ")";
    }

    List<Object> bindings() {
        return List.copyOf(bindings);
    }

    String condition() {
        return condition;
    }

    String orderBy() {
        return "ORDER BY " + keys.stream()
                .map(key -> key.sql() + (key.descending() ? " DESC NULLS LAST" : " ASC NULLS LAST"))
                .collect(Collectors.joining(", "));
    }

    String selection() {
        // Text preserves PostgreSQL numeric precision and distinguishes jsonb 'null' from SQL NULL.
        return "to_jsonb(ARRAY[" + keys.stream()
                .map(key -> key.type().equals("timestamptz")
                        ? "to_jsonb(created_at) #>> '{}'" : "(" + key.sql() + ")::text")
                .collect(Collectors.joining(", ")) + "])::text";
    }

    String next(String values) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(
                new Cursor(sort, Arrays.asList(JSON.readValue(values, String[].class)))));
    }

    private Cursor decode(String token) {
        try {
            Cursor cursor = JSON.readValue(Base64.getUrlDecoder().decode(token), Cursor.class);
            if (cursor == null || !sort.equals(cursor.sort()) || cursor.values() == null
                    || cursor.values().size() != keys.size()) {
                throw new IllegalArgumentException();
            }
            for (int i = 0; i < keys.size(); i++) {
                String value = cursor.values().get(i);
                if (value == null) {
                    if (i >= sort.size()) {
                        throw new IllegalArgumentException();
                    }
                    continue;
                }
                if (value.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException();
                }
                switch (keys.get(i).type()) {
                    case "numeric" -> {
                        BigDecimal number = new BigDecimal(value).stripTrailingZeros();
                        if ((long) number.precision() - number.scale() > 131_072 || number.scale() > 16_383) {
                            throw new IllegalArgumentException();
                        }
                    }
                    case "boolean" -> {
                        if (!value.equals("true") && !value.equals("false")) {
                            throw new IllegalArgumentException();
                        }
                    }
                    case "jsonb" -> {
                        var parsed = JSON.readTree(value);
                        if (parsed == null || parsed.isMissingNode()) {
                            throw new IllegalArgumentException();
                        }
                    }
                    case "timestamptz" -> Instant.parse(value);
                    default -> { }
                }
            }
            return cursor;
        } catch (RuntimeException e) {
            throw new QueryException("Invalid cursor; reuse it with the same sort.");
        }
    }

    private record Key(String sql, String type, boolean descending) {
    }

    private record Cursor(List<SortKey> sort, List<String> values) {
    }
}
