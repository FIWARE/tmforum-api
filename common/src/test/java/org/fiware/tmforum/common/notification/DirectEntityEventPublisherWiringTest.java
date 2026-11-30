package org.fiware.tmforum.common.notification;

import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.fiware.tmforum.common.rest.CharacterizationEntity;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Guards that the broker publisher reads through the storage adapter, not the {@code @Primary} decorator, so a policy
 * decorator cannot empty the post-write read of a write that succeeded.
 */
class DirectEntityEventPublisherWiringTest {

	private static final int READS_PER_UPDATE = 2;

	@Test
	void updateReadsThroughAdapter() {
		try (ApplicationContext context = ApplicationContext.run(
				Map.of(PublisherWiringProbes.PROBE_PROPERTY, "true"))) {
			PublisherWiringProbes.ProbeDecorator decorator = assertInstanceOf(PublisherWiringProbes.ProbeDecorator.class,
					context.getBean(EntityRepository.class));
			PublisherWiringProbes.ProbeAdapter adapter = assertInstanceOf(PublisherWiringProbes.ProbeAdapter.class,
					context.getBean(EntityRepository.class, Qualifiers.byStereotype(StorageAdapter.class)));

			CharacterizationEntity updated = context.getBean(DirectEntityEventPublisher.class)
					.updateWithEvent(PublisherWiringProbes.ENTITY_ID,
							new CharacterizationEntity(PublisherWiringProbes.ENTITY_ID), CharacterizationEntity.class)
					.block();

			assertNotNull(updated);
			assertEquals(READS_PER_UPDATE, adapter.gets.get());
			assertEquals(0, decorator.gets.get());
		}
	}
}
