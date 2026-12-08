package org.fiware.tmforum.customerbillmanagement.rest;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import org.fiware.customerbillmanagement.model.AppliedCustomerBillingRateUpdateVO;
import org.fiware.customerbillmanagement.model.AppliedCustomerBillingRateVO;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.configuration.ReferenceProperties;
import org.fiware.tmforum.common.domain.BillingAccountRef;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.validation.ReferenceClassifier;
import org.fiware.tmforum.common.validation.ReferenceValidationService;
import org.fiware.tmforum.customerbillmanagement.TMForumMapper;
import org.fiware.tmforum.customerbillmanagement.domain.AppliedCustomerBillingRate;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Clock;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests that the patch reaches the reference port with the request in scope, although its read emits off the
 * request thread (AP-9: the reference decorator passes request-less lookups through).
 */
class ExtendedAppliedCustomerBillingRateApiControllerTest {

	private static final String RATE_ID = "urn:ngsi-ld:applied-customer-billing-rate:1";
	private static final String ACCOUNT_TYPE = "billing-account";
	private static final String ACCOUNT_ID = "urn:ngsi-ld:" + ACCOUNT_TYPE + ":1";

	@Test
	void thePatchReferenceLookupSeesTheRequest() {
		ReferenceReadRepository references = mock(ReferenceReadRepository.class);
		EntityRepository repository = mock(EntityRepository.class);
		TMForumMapper mapper = mock(TMForumMapper.class);
		EntityEventPublisher publisher = mock(EntityEventPublisher.class);
		AtomicReference<Boolean> requestAtLookup = new AtomicReference<>();

		when(references.findReferences(any())).thenAnswer(invocation -> {
			requestAtLookup.set(ServerRequestContext.currentRequest().isPresent());
			Collection<String> ids = invocation.getArgument(0);
			return Flux.fromIterable(ids).map(id -> new StoredReference(id, ACCOUNT_TYPE, null));
		});
		AppliedCustomerBillingRateUpdateVO updateVO = new AppliedCustomerBillingRateUpdateVO();
		AppliedCustomerBillingRateVO mapped = new AppliedCustomerBillingRateVO();
		AppliedCustomerBillingRate updated = new AppliedCustomerBillingRate(RATE_ID);
		updated.setBillingAccount(new BillingAccountRef(ACCOUNT_ID));
		when(mapper.map(updateVO, RATE_ID)).thenReturn(mapped);
		when(mapper.map(mapped)).thenReturn(updated);
		when(mapper.map(any(AppliedCustomerBillingRate.class))).thenReturn(new AppliedCustomerBillingRateVO());
		AppliedCustomerBillingRate stored = new AppliedCustomerBillingRate(RATE_ID);
		stored.setBillingAccount(new BillingAccountRef(ACCOUNT_ID));
		when(repository.get(URI.create(RATE_ID), AppliedCustomerBillingRate.class))
				.thenReturn(Mono.just(stored).publishOn(Schedulers.boundedElastic()));
		when(publisher.updateWithEvent(eq(RATE_ID), any(), eq(AppliedCustomerBillingRate.class)))
				.thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));

		ReferenceValidationService validation = new ReferenceValidationService(references,
				new ReferenceClassifier(new ReferenceProperties(), new GeneralProperties()), null);
		ExtendedAppliedCustomerBillingRateApiController controller = new ExtendedAppliedCustomerBillingRateApiController(
				null, validation, repository, mapper, null, Clock.systemUTC());
		controller.setEventPublisher(publisher);

		Mono<?> response = ServerRequestContext.with(HttpRequest.PATCH("/appliedCustomerBillingRate", "{}"),
				(Supplier<Mono<?>>) () -> controller.updateAppliedCustomerBillingRate(RATE_ID, updateVO));
		// subscribed outside the request scope, like a server that does not propagate it into storage pipelines
		response.block();

		assertEquals(Boolean.TRUE, requestAtLookup.get(), "findReferences must be entered with the request present.");
	}
}
