package org.fiware.tmforum.migration.postgresql;

import io.micronaut.context.ApplicationContext;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.postgresql.PostgresEntityRepository;

import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL of the target context, through its {@link PostgresEntityRepository}: the unfiltered list is in creation
 * order, which an update keeps, and {@code updateDomainEntity} writes no outbox row.
 */
class PostgresAccessPolicyStore implements AccessPolicyStore {

	private final PostgresEntityRepository repository;

	PostgresAccessPolicyStore(ApplicationContext targetContext) {
		this.repository = targetContext.getBean(PostgresEntityRepository.class);
	}

	@Override
	public Page page(String type, Class<?> domainClass, int offset, int limit) {
		PagedResult<?> result = repository.findEntities(offset, limit, domainClass, null, null, type).block();
		if (result == null) {
			return new Page(List.of(), List.of(), 0, 0);
		}
		List<Object> entities = List.copyOf(result.items());
		return new Page(entities, List.of(), entities.size(), result.totalCount() == null ? 0 : result.totalCount());
	}

	@Override
	public void update(String id, Object partial, Optional<ListReplacement> replacement) {
		// CARRIED_ATTRIBUTES replaces a carried list whole
		repository.updateDomainEntity(id, partial).block();
	}
}
