package org.fiware.tmforum.migration.postgresql;

import java.util.List;
import java.util.Optional;

/**
 * The storage {@code migrate-access-policies} reads and writes: the broker or PostgreSQL, a fake in unit tests.
 */
interface AccessPolicyStore {

	/**
	 * One page of the type's entities, unfiltered, mapped to {@code domainClass}. Offsets advance by {@code listed},
	 * which counts entities that failed to map or vanished too; {@code totalCount} is the store's count of the type.
	 */
	Page page(String type, Class<?> domainClass, int offset, int limit);

	/**
	 * Writes only the attributes {@code partial} carries, through the adapter's {@code updateDomainEntity}: no TMForum
	 * event and no outbox row. {@code replacement} names a list {@code partial} writes whole. Throws on failure.
	 */
	void update(String id, Object partial, Optional<ListReplacement> replacement);

	/**
	 * {@code failures} holds the ids of listed entities that could not be mapped, with the reason.
	 */
	record Page(List<Object> entities, List<String> failures, int listed, long totalCount) {
	}

	/**
	 * A multi-instance attribute the write replaces whole; {@code restore} is a partial carrying its value as read.
	 */
	record ListReplacement(String attribute, Object restore) {
	}
}
