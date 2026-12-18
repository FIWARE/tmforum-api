package org.fiware.tmforum.productcatalog.storage;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import org.fiware.tmforum.accesspolicy.Subject;
import org.fiware.tmforum.accesspolicy.SubjectResolutionFilter;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class InRequestEntityRepositoryTest {

	private static final Subject SUBJECT = Subject.of("did:web:contract-test.example.org", Map.of(),
			Instant.parse("2100-01-01T00:00:00Z"), "contract-test-token");
	private static final String TYPE = ProductOffering.TYPE_PRODUCT_OFFERING;
	private static final URI ID = URI.create("urn:ngsi-ld:" + TYPE + ":in-request");
	private static final String IDS = ID.toString();
	private static final int OFFSET = 0;
	private static final int LIMIT = 10;

	static Stream<Arguments> portCalls() {
		return Stream.of(
				portCall("get", repository -> repository.get(ID, ProductOffering.class)),
				portCall("findEntities", repository -> repository.findEntities(OFFSET, LIMIT,
						ProductOffering.class, null, IDS, TYPE)),
				portCall("findEntities by type", repository -> repository.findEntities(OFFSET, LIMIT, TYPE,
						ProductOffering.class, null)),
				portCall("findEntitiesPolymorphic", repository -> repository.<ProductOffering>findEntitiesPolymorphic(
						OFFSET, LIMIT, TYPE, null, IDS, type -> ProductOffering.class)),
				portCall("createDomainEntity", repository -> repository.createDomainEntity(
						new ProductOffering(IDS))),
				portCall("updateDomainEntity", repository -> repository.updateDomainEntity(IDS,
						new ProductOffering(IDS))),
				portCall("deleteDomainEntity", repository -> repository.deleteDomainEntity(ID)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("portCalls")
	void delegatesInsideARequestCarryingTheSubject(String method, Function<EntityRepository, Mono<?>> call) {
		Mono<Object> delegated = Mono.just(new Object());
		AtomicReference<Optional<HttpRequest<Object>>> requestAtCall = new AtomicReference<>(Optional.empty());
		EntityRepository delegate = mock(EntityRepository.class, invocation -> {
			requestAtCall.set(ServerRequestContext.currentRequest());
			return delegated;
		});

		Mono<?> returned = call.apply(new InRequestEntityRepository(delegate, SUBJECT));

		call.apply(verify(delegate));
		assertSame(delegated, returned, "The delegate's publisher has to be returned unchanged.");
		assertTrue(requestAtCall.get().isPresent(), "The delegate has to be called inside a request.");
		assertEquals(Optional.of(SUBJECT),
				requestAtCall.get().get().getAttribute(SubjectResolutionFilter.SUBJECT_ATTR, Subject.class),
				"The request has to carry the subject.");
	}

	private static Arguments portCall(String method, Function<EntityRepository, Mono<?>> call) {
		return Arguments.of(method, call);
	}
}
