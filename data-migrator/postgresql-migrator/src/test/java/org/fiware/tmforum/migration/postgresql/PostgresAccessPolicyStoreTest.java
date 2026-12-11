package org.fiware.tmforum.migration.postgresql;

import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.postgresql.PostgresEntityRepository;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A page the repository cannot map is read again row by row, so one unmappable row does not hide the rest of the type.
 */
class PostgresAccessPolicyStoreTest {

	private static final String TYPE = ProductOffering.TYPE_PRODUCT_OFFERING;
	private static final int PAGE_SIZE = 4;
	private static final int TOTAL = 3;
	private static final int BROKEN_ROW = 1;
	private static final int COUNT_ONLY = 0;
	private static final int SINGLE_ROW = 1;

	private final PostgresEntityRepository repository = mock(PostgresEntityRepository.class);
	private final PostgresAccessPolicyStore store = new PostgresAccessPolicyStore(repository);

	@Test
	void readsAMappablePageAtOnce() {
		List<ProductOffering> offerings = List.of(offering(0), offering(1), offering(2));
		answer(0, PAGE_SIZE, Mono.just(new PagedResult<>(offerings, 0, PAGE_SIZE, TOTAL)));

		AccessPolicyStore.Page page = store.page(TYPE, ProductOffering.class, 0, PAGE_SIZE);

		assertEquals(offerings, page.entities());
		assertTrue(page.failures().isEmpty());
		assertEquals(TOTAL, page.listed());
		assertEquals(TOTAL, page.totalCount());
	}

	@Test
	void readsAFailedPageRowByRow() {
		answer(0, PAGE_SIZE, Mono.error(new IllegalStateException("cannot map")));
		answer(0, COUNT_ONLY, Mono.just(new PagedResult<>(List.of(), 0, COUNT_ONLY, TOTAL)));
		for (int row = 0; row < TOTAL; row++) {
			answer(row, SINGLE_ROW, row == BROKEN_ROW
					? Mono.error(new IllegalStateException("cannot map"))
					: Mono.just(new PagedResult<>(List.of(offering(row)), row, SINGLE_ROW, TOTAL)));
		}

		AccessPolicyStore.Page page = store.page(TYPE, ProductOffering.class, 0, PAGE_SIZE);

		assertEquals(Set.of(id(0), id(2)),
				Set.copyOf(page.entities().stream().map(entity -> ((ProductOffering) entity).getId()).toList()));
		assertEquals(List.of(PostgresAccessPolicyStore.ROW_FAILURE.formatted(BROKEN_ROW, "cannot map")),
				page.failures());
		assertEquals(TOTAL, page.listed(), "Every row of the page was visited, the broken one included.");
		assertEquals(TOTAL, page.totalCount());
	}

	private void answer(int offset, int limit, Mono<? extends PagedResult<?>> result) {
		when(repository.findEntities(eq(offset), eq(limit), any(), any(), any(), eq(TYPE)))
				.thenAnswer(invocation -> result);
	}

	private static ProductOffering offering(int row) {
		return new ProductOffering(id(row).toString());
	}

	private static URI id(int row) {
		return URI.create("urn:ngsi-ld:product-offering:" + row);
	}
}
