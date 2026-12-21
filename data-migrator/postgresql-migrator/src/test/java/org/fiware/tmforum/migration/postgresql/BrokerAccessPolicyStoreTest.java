package org.fiware.tmforum.migration.postgresql;

import org.fiware.tmforum.common.repository.NgsiLdEntityRepository;
import org.fiware.tmforum.migration.postgresql.AccessPolicyStore.ListReplacement;
import org.fiware.tmforum.product.ProductSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The delete-then-write path on Orion-LD: a failed write restores the deleted list from its read value, and a failed
 * restore says the list must be restored by hand.
 */
class BrokerAccessPolicyStoreTest {

	private static final String SPEC_ID = "urn:ngsi-ld:product-specification:spec";
	private static final String ATTRIBUTE = "productSpecCharacteristic";
	private static final String WRITE_FAILURE = "write rejected";
	private static final String RESTORE_FAILURE = "restore rejected";

	private final BrokerSource source = mock(BrokerSource.class);
	private final NgsiLdEntityRepository repository = mock(NgsiLdEntityRepository.class);
	private final List<Object> updates = new ArrayList<>();
	private final ProductSpecification partial = new ProductSpecification(SPEC_ID);
	private final ProductSpecification restore = new ProductSpecification(SPEC_ID);

	@ParameterizedTest(name = "restore fails={0}")
	@ValueSource(booleans = {false, true})
	void restoresTheDeletedListWhenTheWriteFails(boolean restoreFails) {
		when(repository.updateDomainEntity(anyString(), any())).thenAnswer(invocation -> {
			Object written = invocation.getArgument(1);
			updates.add(written);
			if (written == partial) {
				return Mono.error(new IllegalStateException(WRITE_FAILURE));
			}
			return restoreFails ? Mono.error(new IllegalStateException(RESTORE_FAILURE)) : Mono.empty();
		});
		BrokerAccessPolicyStore store = new BrokerAccessPolicyStore(source, repository, true);

		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> store.update(SPEC_ID, partial, Optional.of(new ListReplacement(ATTRIBUTE, restore))));

		verify(source).deleteAttribute(URI.create(SPEC_ID), ATTRIBUTE);
		assertEquals(2, updates.size(), "The write, then the restore of the read value.");
		assertSame(partial, updates.get(0));
		assertSame(restore, updates.get(1));
		if (restoreFails) {
			assertTrue(failure.getMessage().contains("restore it by hand"), failure.getMessage());
			assertEquals(RESTORE_FAILURE, failure.getCause().getSuppressed()[0].getMessage());
		} else {
			assertTrue(failure.getMessage().contains("was restored"), failure.getMessage());
			assertEquals(0, failure.getCause().getSuppressed().length);
		}
		assertTrue(failure.getMessage().contains(WRITE_FAILURE), failure.getMessage());
	}

	@Test
	void writesWithoutDeletingWhenTheBrokerReplacesItself() {
		when(repository.updateDomainEntity(eq(SPEC_ID), any())).thenAnswer(invocation -> {
			updates.add(invocation.getArgument(1));
			return Mono.empty();
		});
		BrokerAccessPolicyStore store = new BrokerAccessPolicyStore(source, repository, false);

		store.update(SPEC_ID, partial, Optional.of(new ListReplacement(ATTRIBUTE, restore)));

		verify(source, never()).deleteAttribute(any(), anyString());
		assertEquals(1, updates.size(), "One write and no restore.");
		assertSame(partial, updates.getFirst());
	}
}
