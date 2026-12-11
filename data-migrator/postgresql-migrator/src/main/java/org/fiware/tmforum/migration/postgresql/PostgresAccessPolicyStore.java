package org.fiware.tmforum.migration.postgresql;

import io.micronaut.context.ApplicationContext;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.postgresql.PostgresEntityRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * PostgreSQL of the target context, through its {@link PostgresEntityRepository}: the unfiltered list is in creation
 * order, which an update keeps, and {@code updateDomainEntity} writes no outbox row. The repository maps a page in
 * one go, so a page that fails is read again row by row and only the unmappable rows become failures.
 */
@Slf4j
class PostgresAccessPolicyStore implements AccessPolicyStore {

	// LIMIT 0 maps no row and still answers the type's count
	private static final int COUNT_ONLY = 0;
	private static final int SINGLE_ROW = 1;
	static final String ROW_FAILURE = "row at offset %d: %s";

	private final PostgresEntityRepository repository;

	PostgresAccessPolicyStore(ApplicationContext targetContext) {
		this(targetContext.getBean(PostgresEntityRepository.class));
	}

	PostgresAccessPolicyStore(PostgresEntityRepository repository) {
		this.repository = repository;
	}

	@Override
	public Page page(String type, Class<?> domainClass, int offset, int limit) {
		PagedResult<?> result;
		try {
			result = find(type, domainClass, offset, limit);
		} catch (RuntimeException e) {
			log.warn("Was not able to read {} at offset {}, reading it row by row.", type, offset, e);
			return rowByRow(type, domainClass, offset, limit);
		}
		if (result == null) {
			return new Page(List.of(), List.of(), 0, 0);
		}
		List<Object> entities = List.copyOf(result.items());
		return new Page(entities, List.of(), entities.size(), totalCount(result));
	}

	// the unmappable row's id is unknown, as mapping is what failed, so its offset names it
	private Page rowByRow(String type, Class<?> domainClass, int offset, int limit) {
		long total = totalCount(find(type, domainClass, offset, COUNT_ONLY));
		int end = (int) Math.min(total, (long) offset + limit);
		List<Object> entities = new ArrayList<>();
		List<String> failures = new ArrayList<>();
		for (int row = offset; row < end; row++) {
			try {
				PagedResult<?> single = find(type, domainClass, row, SINGLE_ROW);
				if (single != null) {
					entities.addAll(single.items());
				}
			} catch (RuntimeException e) {
				failures.add(ROW_FAILURE.formatted(row, Objects.requireNonNullElse(e.getMessage(),
						e.getClass().getName())));
			}
		}
		return new Page(entities, failures, Math.max(end - offset, 0), total);
	}

	private PagedResult<?> find(String type, Class<?> domainClass, int offset, int limit) {
		return repository.findEntities(offset, limit, domainClass, null, null, type).block();
	}

	private static long totalCount(PagedResult<?> result) {
		return result == null || result.totalCount() == null ? 0 : result.totalCount();
	}

	@Override
	public void update(String id, Object partial, Optional<ListReplacement> replacement) {
		// CARRIED_ATTRIBUTES replaces a carried list whole
		repository.updateDomainEntity(id, partial).block();
	}
}
