package org.fiware.tmforum.storage;

import org.fiware.tmforum.storage.query.EntityQuery;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.function.Function;

/**
 * Read side of the entity port. Failures are {@link StorageException}s with {@link StorageOperation#READ} for
 * {@code get} and {@link StorageOperation#LIST} for the {@code findEntities*} methods, also when a nested read
 * fails.
 */
public interface EntityReadRepository {

    /**
     * Empty, not an error, when the id is unknown, has no type segment ({@code urn:ngsi-ld:<type>:...}) or its
     * type segment is not a type the class is persisted as (today the class's MappingEnabled entity types).
     * Every adapter checks the id's type segment, not the stored type.
     * <p>
     * References are returned exactly as written and never resolved: a field the writer omitted stays absent, and
     * the target's existence or current state does not change the result. A reference list may come back in another
     * order, but with every written entry exactly once. Exception: customer-bill {@code FinancialAccountRef}'s
     * {@code accountBalance} is not stored yet (its encoding is an open decision), so it reads back absent.
     *
     * @throws IllegalArgumentException synchronously, if the backend cannot persist {@code entityClass}; checked
     *                                  only after the id has a type segment, so a malformed id is always empty
     */
    <T> Mono<T> get(URI id, Class<T> entityClass);

    /**
     * Values within {@code ids} and within {@code types} are comma-separated and OR-ed; the two filters and
     * {@code query}'s filter are AND-ed, and {@code query}'s sort orders the result. {@code types} is required
     * (NGSI-LD brokers reject a query without a type or other filter); a null {@code ids} or {@code query} means
     * unrestricted and unordered.
     * Always emits a page, an empty one when nothing matches or the offset is past the last match, because the
     * controllers set the pagination headers from it.
     */
    <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, Class<T> entityClass,
                                          EntityQuery query, String ids, String types);

    /**
     * True when every entity {@code findEntities*} returns is as complete as {@code get} reads it. False by default,
     * because Orion-LD leaves a list of two or more elements out of a query's entities.
     */
    default boolean listsCompleteEntities() {
        return false;
    }

    /**
     * Entities of {@code entityType} matching {@code query}; the full overload without ids.
     */
    default <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, String entityType,
                                                  Class<T> entityClass, EntityQuery query) {
        return findEntities(offset, limit, entityClass, query, null, entityType);
    }

    /**
     * Lists several types in one paged result, mapping each entity to the class {@code typeToClass} returns for
     * its stored type. {@code ids}, {@code types} and {@code query} filter, sort and page as in
     * {@code findEntities}.
     * <p>
     * Known NGSI-LD adapter defect, not a contract rule (ticket 0): Orion-LD rejects several ids together with
     * several types, so such a call fails with (LIST, UNKNOWN).
     */
    <T> Mono<PagedResult<T>> findEntitiesPolymorphic(Integer offset, Integer limit, String types,
                                                     EntityQuery query, String ids,
                                                     Function<String, Class<? extends T>> typeToClass);
    /** Forward-only pagination. An empty cursor starts a traversal; subsequent cursors belong to the same query and order. */
    default <T> Mono<PagedResult<T>> findEntitiesAfter(Integer limit, Class<T> entityClass,
            EntityQuery query, String ids, String types, String cursor) {
        return Mono.error(new UnsupportedOperationException("Cursor pagination is not supported by this storage adapter."));
    }

    default <T> Mono<PagedResult<T>> findEntitiesPolymorphicAfter(Integer limit, String types,
            EntityQuery query, String ids, String cursor, Function<String, Class<? extends T>> typeToClass) {
        return Mono.error(new UnsupportedOperationException("Cursor pagination is not supported by this storage adapter."));
    }
}
