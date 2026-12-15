package org.fiware.tmforum.migration.postgresql;

import io.micronaut.context.ApplicationContext;
import lombok.extern.slf4j.Slf4j;
import org.fiware.ngsi.model.EntityVO;
import org.fiware.tmforum.common.configuration.NgsiLdBrokerProperties;
import org.fiware.tmforum.common.repository.NgsiLdEntityRepository;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The broker of the source context: pages through {@link BrokerSource}, writes through the NGSI-LD adapter, which
 * fires no TMForum event. The broker still notifies its own NGSI-LD subscriptions of every write.
 * Orion-LD merges an appended list by datasetId and keeps the other instances, so there a replaced list is deleted
 * first and, if the write fails, restored from its read value (like {@link BrokerReferenceBackfill}).
 */
@Slf4j
class BrokerAccessPolicyStore implements AccessPolicyStore {

	private final BrokerSource source;
	private final NgsiLdEntityRepository repository;
	private final boolean deleteBeforeWrite;

	BrokerAccessPolicyStore(ApplicationContext sourceContext, EntityTypeRegistry registry) {
		// with replaceOnUpdate the PATCH removes the other instances itself; Scorpio < 6.0.0 replaces on append
		this(new BrokerSource(sourceContext, registry), sourceContext.getBean(NgsiLdEntityRepository.class),
				!sourceContext.getBean(NgsiLdBrokerProperties.class).isReplaceOnUpdate()
						&& !sourceContext.getEnvironment().getActiveNames().contains(BrokerType.SCORPIO.getEnvironment()));
	}

	// the broker calls are passed in, so tests can fail them
	BrokerAccessPolicyStore(BrokerSource source, NgsiLdEntityRepository repository, boolean deleteBeforeWrite) {
		this.source = source;
		this.repository = repository;
		this.deleteBeforeWrite = deleteBeforeWrite;
	}

	@Override
	public Page page(String type, Class<?> domainClass, int offset, int limit) {
		EntitySource.Page page = source.page(type, offset, limit);
		List<Object> entities = new ArrayList<>();
		List<String> failures = new ArrayList<>();
		for (EntityVO entity : page.entities()) {
			try {
				entities.add(source.toDomain(entity, domainClass));
			} catch (RuntimeException e) {
				failures.add(entity.getId() + ": " + message(e));
			}
		}
		return new Page(entities, failures, page.listed(), page.totalCount());
	}

	@Override
	public void update(String id, Object partial, Optional<ListReplacement> replacement) {
		if (replacement.isEmpty() || !deleteBeforeWrite) {
			repository.updateDomainEntity(id, partial).block();
			return;
		}
		String attribute = replacement.get().attribute();
		URI entityId = URI.create(id);
		log.info("Replacing {} of {}, read value: {}", attribute, id, source.entity(entityId)
				.map(EntityVO::getAdditionalProperties)
				.map(attributes -> attributes.get(attribute))
				.orElse(null));
		source.deleteAttribute(entityId, attribute);
		try {
			repository.updateDomainEntity(id, partial).block();
		} catch (RuntimeException e) {
			try {
				repository.updateDomainEntity(id, replacement.get().restore()).block();
			} catch (RuntimeException restoreFailure) {
				e.addSuppressed(restoreFailure);
				throw new IllegalStateException(String.format("Writing %s failed and restoring its deleted %s failed "
						+ "too, restore it by hand from the logged read value: %s", id, attribute, message(e)), e);
			}
			throw new IllegalStateException(String.format("Writing %s failed, its deleted %s was restored: %s", id,
					attribute, message(e)), e);
		}
	}

	private static String message(RuntimeException e) {
		return Objects.requireNonNullElse(e.getMessage(), e.getClass().getName());
	}
}
