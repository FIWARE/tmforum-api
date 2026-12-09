package org.fiware.tmforum.accesspolicy;

import org.fiware.tmforum.storage.query.AttributePath;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.fiware.tmforum.storage.query.QueryFilter;
import org.fiware.tmforum.storage.query.SortKey;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Injective JSON-shaped encoding of an {@link EntityQuery} for {@link CanonicalJson#digest}, which takes no records:
 * every filter node names its kind, and comparison values stay a list, so two different queries never share a key.
 */
final class QueryKeyEncoding {

	static final String QUERY_CLASS = "queryClass";
	static final String FILTER = "filter";
	static final String SORT = "sort";
	static final String KIND = "kind";
	static final String KIND_COMPARISON = "comparison";
	static final String KIND_ALL_OF = "allOf";
	static final String KIND_ANY_OF = "anyOf";
	static final String FILTERS = "filters";
	static final String ATTRIBUTE = "attribute";
	static final String OPERATOR = "operator";
	static final String VALUE_TYPE = "valueType";
	static final String VALUES = "values";
	static final String SEGMENTS = "segments";
	static final String DECLARED = "declared";
	static final String DESCENDING = "descending";

	private QueryKeyEncoding() {
	}

	/** The query as maps, lists and scalars; null for a null query. */
	static Map<String, Object> encode(EntityQuery query) {
		if (query == null) {
			return null;
		}
		Map<String, Object> encoded = new LinkedHashMap<>();
		encoded.put(QUERY_CLASS, query.queryClass().getName());
		encoded.put(FILTER, filter(query.filter()));
		encoded.put(SORT, query.sort().stream().map(QueryKeyEncoding::sortKey).toList());
		return encoded;
	}

	// exhaustive over the sealed interface, so a new variant fails to compile here instead of sharing a key
	private static Map<String, Object> filter(QueryFilter filter) {
		return switch (filter) {
			case null -> null;
			case QueryFilter.Comparison comparison -> comparison(comparison);
			case QueryFilter.AllOf allOf -> junction(KIND_ALL_OF, allOf.filters());
			case QueryFilter.AnyOf anyOf -> junction(KIND_ANY_OF, anyOf.filters());
		};
	}

	private static Map<String, Object> comparison(QueryFilter.Comparison comparison) {
		Map<String, Object> encoded = new LinkedHashMap<>();
		encoded.put(KIND, KIND_COMPARISON);
		encoded.put(ATTRIBUTE, attribute(comparison.attribute()));
		encoded.put(OPERATOR, comparison.operator().name());
		encoded.put(VALUE_TYPE, comparison.valueType().name());
		encoded.put(VALUES, List.copyOf(comparison.values()));
		return encoded;
	}

	private static Map<String, Object> junction(String kind, List<QueryFilter> filters) {
		Map<String, Object> encoded = new LinkedHashMap<>();
		encoded.put(KIND, kind);
		encoded.put(FILTERS, filters.stream().map(QueryKeyEncoding::filter).toList());
		return encoded;
	}

	private static Map<String, Object> attribute(AttributePath attribute) {
		Map<String, Object> encoded = new LinkedHashMap<>();
		encoded.put(SEGMENTS, List.copyOf(attribute.segments()));
		encoded.put(DECLARED, attribute.declared());
		return encoded;
	}

	private static Map<String, Object> sortKey(SortKey sortKey) {
		Map<String, Object> encoded = new LinkedHashMap<>();
		encoded.put(ATTRIBUTE, attribute(sortKey.attribute()));
		encoded.put(VALUE_TYPE, sortKey.valueType() == null ? null : sortKey.valueType().name());
		encoded.put(DESCENDING, sortKey.descending());
		return encoded;
	}
}
