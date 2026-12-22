package org.fiware.tmforum.documentmanagement.rest;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import org.fiware.document.model.DocumentSpecificationCreateVO;
import org.fiware.document.model.DocumentSpecificationUpdateVO;
import org.fiware.document.model.DocumentSpecificationVO;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.configuration.ReferenceProperties;
import org.fiware.tmforum.common.domain.AttachmentRefOrValue;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.validation.ReferenceClassifier;
import org.fiware.tmforum.common.validation.ReferenceValidationService;
import org.fiware.tmforum.documentmanagement.AttachmentService;
import org.fiware.tmforum.documentmanagement.TMForumMapper;
import org.fiware.tmforum.documentmanagement.domain.DocumentSpecification;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests that every write handler reaches the reference port, and every delete handler the gated read, with the
 * request in scope, although their storage and attachment steps emit off the request thread (AP-9: the reference
 * decorator passes request-less lookups through, and so does the entity decorator).
 */
class DocumentSpecificationApiControllerTest {

	private static final String SPEC_ID = "urn:ngsi-ld:document-specification:1";
	private static final String PARTY_TYPE = "organization";
	private static final String PARTY_ID = "urn:ngsi-ld:" + PARTY_TYPE + ":1";

	/** The write handler paths that build a reference check after an async step. */
	enum Write {
		CREATE, PATCH_WITHOUT_ATTACHMENT_SERVICE, PATCH_WITH_ATTACHMENT_SERVICE, PATCH_OF_AN_UNSTORED_ID
	}

	/** The delete handler paths that reach the gated read after an async step. */
	enum Delete {
		WITH_ATTACHMENT_SERVICE, WITHOUT_ATTACHMENT_SERVICE, OF_AN_UNSTORED_ID
	}

	private final ReferenceReadRepository references = mock(ReferenceReadRepository.class);
	private final EntityRepository repository = mock(EntityRepository.class);
	private final TMForumMapper mapper = mock(TMForumMapper.class);
	private final AttachmentService attachmentService = mock(AttachmentService.class);
	private final EntityEventPublisher publisher = mock(EntityEventPublisher.class);
	private final AtomicReference<Boolean> requestAtLookup = new AtomicReference<>();
	private final List<Boolean> requestAtRead = new CopyOnWriteArrayList<>();

	@BeforeEach
	void stubLookups() {
		when(references.findReferences(any())).thenAnswer(invocation -> {
			requestAtLookup.set(ServerRequestContext.currentRequest().isPresent());
			Collection<String> ids = invocation.getArgument(0);
			return Flux.fromIterable(ids).map(id -> new StoredReference(id, PARTY_TYPE, null));
		});
		when(attachmentService.offloadAttachments(anyList(), anyString()))
				.thenAnswer(invocation -> offThread(Mono.just(invocation.getArgument(0))));
		when(attachmentService.deleteOrphanedAttachments(any(), any())).thenReturn(offThread(Mono.empty()));
		when(publisher.createWithEvent(any())).thenReturn(Mono.empty());
		when(publisher.updateWithEvent(eq(SPEC_ID), any(), eq(DocumentSpecification.class)))
				.thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
		when(mapper.map(any(DocumentSpecification.class))).thenReturn(new DocumentSpecificationVO());
	}

	@ParameterizedTest
	@EnumSource(Write.class)
	void theReferenceLookupSeesTheRequest(Write write) {
		DocumentSpecificationApiController controller = controller(
				write == Write.PATCH_WITHOUT_ATTACHMENT_SERVICE ? null : attachmentService);
		Supplier<Mono<?>> handler = switch (write) {
			case CREATE -> {
				DocumentSpecificationCreateVO createVO = new DocumentSpecificationCreateVO().name("spec");
				DocumentSpecificationVO mapped = new DocumentSpecificationVO();
				when(mapper.map(eq(createVO), any(URI.class))).thenReturn(mapped);
				when(mapper.map(mapped)).thenReturn(specWithReferences());
				yield () -> controller.createDocumentSpecification(createVO);
			}
			case PATCH_WITHOUT_ATTACHMENT_SERVICE, PATCH_WITH_ATTACHMENT_SERVICE, PATCH_OF_AN_UNSTORED_ID -> {
				DocumentSpecificationUpdateVO updateVO = new DocumentSpecificationUpdateVO();
				when(mapper.map(updateVO, SPEC_ID)).thenReturn(specWithReferences());
				Mono<DocumentSpecification> stored = offThread(Mono.just(new DocumentSpecification(SPEC_ID)));
				Mono<DocumentSpecification> firstRead = write == Write.PATCH_OF_AN_UNSTORED_ID
						? offThread(Mono.empty()) : stored;
				// an unstored id: the handler's own read misses, the patch's read then finds the entity
				when(repository.get(URI.create(SPEC_ID), DocumentSpecification.class)).thenReturn(firstRead, stored);
				yield () -> controller.patchDocumentSpecification(SPEC_ID, updateVO);
			}
		};

		Mono<?> response = ServerRequestContext.with(HttpRequest.POST("/documentSpecification", "{}"), handler);
		// subscribed outside the request scope, like a server that does not propagate it into storage pipelines
		response.block();

		assertEquals(Boolean.TRUE, requestAtLookup.get(), "findReferences must be entered with the request present.");
	}

	/**
	 * The gated read inside {@code delete} decides whether the caller may see the entity at all. Entered without the
	 * request, the decorator passes it through, and a caller denied the read would delete the entity.
	 */
	@ParameterizedTest
	@EnumSource(Delete.class)
	void theGatedDeleteSeesTheRequest(Delete delete) {
		DocumentSpecificationApiController controller = controller(
				delete == Delete.WITHOUT_ATTACHMENT_SERVICE ? null : attachmentService);
		when(attachmentService.deleteAttachments(any())).thenReturn(offThread(Mono.empty()));
		when(publisher.deleteWithEvent(any(URI.class), anyList())).thenReturn(offThread(Mono.empty()));
		// the handler's own retrieve, then the read inside delete; an unstored id misses the first one
		Mono<DocumentSpecification> stored = recordingRead(offThread(Mono.just(specWithReferences())));
		when(repository.get(URI.create(SPEC_ID), DocumentSpecification.class)).thenReturn(
				delete == Delete.OF_AN_UNSTORED_ID ? recordingRead(offThread(Mono.empty())) : stored, stored);

		Mono<?> response = ServerRequestContext.with(HttpRequest.DELETE("/documentSpecification/" + SPEC_ID),
				(Supplier<Mono<?>>) () -> controller.deleteDocumentSpecification(SPEC_ID));
		// subscribed outside the request scope, like a server that does not propagate it into storage pipelines
		response.block();

		assertEquals(2, requestAtRead.size(), "The handler must retrieve the entity and then read it for the delete.");
		assertEquals(Boolean.TRUE, requestAtRead.get(1), "The gated read must be entered with the request present.");
	}

	/** Records whether the request is in scope when the read is subscribed. */
	private Mono<DocumentSpecification> recordingRead(Mono<DocumentSpecification> read) {
		return Mono.defer(() -> {
			requestAtRead.add(ServerRequestContext.currentRequest().isPresent());
			return read;
		});
	}

	private DocumentSpecificationApiController controller(AttachmentService attachments) {
		ReferenceValidationService validation = new ReferenceValidationService(references,
				new ReferenceClassifier(new ReferenceProperties(), new GeneralProperties()), null);
		DocumentSpecificationApiController controller = new DocumentSpecificationApiController(null, validation,
				repository, mapper, Clock.systemUTC(), null, attachments);
		controller.setEventPublisher(publisher);
		return controller;
	}

	private static DocumentSpecification specWithReferences() {
		DocumentSpecification spec = new DocumentSpecification(SPEC_ID);
		spec.setRelatedParty(List.of(new RelatedParty(PARTY_ID)));
		spec.setAttachment(List.of(new AttachmentRefOrValue()));
		return spec;
	}

	@SuppressWarnings("unchecked")
	private static <T> Mono<T> offThread(Mono<?> mono) {
		return (Mono<T>) mono.publishOn(Schedulers.boundedElastic());
	}
}
