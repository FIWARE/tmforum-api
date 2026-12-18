package org.fiware.tmforum.common.notification;

import org.fiware.tmforum.common.rest.CharacterizationEntity;
import org.fiware.tmforum.storage.EntityChangeListener;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageErrorReason;
import org.fiware.tmforum.storage.StorageException;
import org.fiware.tmforum.storage.StorageOperation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DirectEntityEventPublisherTest {

	private static final String ENTITY_TYPE = "characterization-entity";
	private static final String ENTITY_ID = "urn:ngsi-ld:" + ENTITY_TYPE + ":1";
	private static final URI ENTITY_URI = URI.create(ENTITY_ID);

	private EntityRepository repository;
	private TMForumEventHandler eventHandler;
	private EntityChangeListener changeListener;
	private DirectEntityEventPublisher publisher;

	@BeforeEach
	void setUp() {
		repository = mock(EntityRepository.class);
		eventHandler = mock(TMForumEventHandler.class);
		changeListener = mock(EntityChangeListener.class);
		when(changeListener.entityChanged(any())).thenReturn(Mono.empty());
		publisher = new DirectEntityEventPublisher(repository, eventHandler,
				new EntityChangeNotifier(List.of(changeListener)));
	}

	@Test
	void createWritesNotifiesThenFiresTheCreateEvent() {
		CharacterizationEntity entity = new CharacterizationEntity(ENTITY_ID);
		when(repository.createDomainEntity(entity)).thenReturn(Mono.empty());
		when(eventHandler.handleCreateEvent(entity)).thenReturn(Mono.empty());

		publisher.createWithEvent(entity).block();

		InOrder order = inOrder(repository, changeListener, eventHandler);
		order.verify(repository).createDomainEntity(entity);
		order.verify(changeListener).entityChanged(ENTITY_URI);
		order.verify(eventHandler).handleCreateEvent(entity);
		verifyNoMoreInteractions(changeListener);
	}

	@Test
	void createFiresNoEventWhenTheWriteFails() {
		CharacterizationEntity entity = new CharacterizationEntity(ENTITY_ID);
		when(repository.createDomainEntity(entity)).thenReturn(Mono.error(new IllegalStateException()));

		publisher.createWithEvent(entity).onErrorResume(e -> Mono.empty()).block();

		verifyNoInteractions(eventHandler);
	}

	@Test
	void updateReadsOldStateWritesRereadsAndFiresTheUpdateEvent() {
		CharacterizationEntity patch = new CharacterizationEntity(ENTITY_ID);
		CharacterizationEntity oldState = new CharacterizationEntity(ENTITY_ID);
		CharacterizationEntity newState = new CharacterizationEntity(ENTITY_ID);
		when(repository.get(ENTITY_URI, CharacterizationEntity.class))
				.thenReturn(Mono.just(oldState), Mono.just(newState));
		when(repository.updateDomainEntity(ENTITY_ID, patch)).thenReturn(Mono.empty());
		when(eventHandler.handleUpdateEvent(newState, oldState)).thenReturn(Mono.empty());

		CharacterizationEntity result =
				publisher.updateWithEvent(ENTITY_ID, patch, CharacterizationEntity.class).block();

		assertSame(newState, result);
		InOrder order = inOrder(repository, changeListener, eventHandler);
		order.verify(repository).get(ENTITY_URI, CharacterizationEntity.class);
		order.verify(repository).updateDomainEntity(ENTITY_ID, patch);
		order.verify(changeListener).entityChanged(ENTITY_URI);
		order.verify(repository).get(ENTITY_URI, CharacterizationEntity.class);
		order.verify(eventHandler).handleUpdateEvent(newState, oldState);
	}

	@Test
	void updateFailsNotFoundWithoutWritingWhenTheOldStateIsEmpty() {
		CharacterizationEntity patch = new CharacterizationEntity(ENTITY_ID);
		when(repository.get(ENTITY_URI, CharacterizationEntity.class)).thenReturn(Mono.empty());

		StorageException error = assertThrows(StorageException.class,
				() -> publisher.updateWithEvent(ENTITY_ID, patch, CharacterizationEntity.class).block());

		assertEquals(StorageOperation.UPDATE, error.operation());
		assertEquals(StorageErrorReason.NOT_FOUND, error.reason());
		verify(repository, never()).updateDomainEntity(any(), any());
		verifyNoInteractions(eventHandler, changeListener);
	}

	@Test
	void deleteFiresNoEventBecauseTheBrokerSubscriptionsDeliverIt() {
		when(repository.deleteDomainEntity(ENTITY_URI)).thenReturn(Mono.empty());

		publisher.deleteWithEvent(ENTITY_URI, List.of(ENTITY_TYPE)).block();

		InOrder order = inOrder(repository, changeListener);
		order.verify(repository).deleteDomainEntity(ENTITY_URI);
		order.verify(changeListener).entityChanged(ENTITY_URI);
		verifyNoMoreInteractions(repository);
		verifyNoInteractions(eventHandler);
	}

	private static Stream<Arguments> failedWrites() {
		CharacterizationEntity patch = new CharacterizationEntity(ENTITY_ID);
		return Stream.of(
				Arguments.of("create", (Function<DirectEntityEventPublisher, Mono<?>>) publisher ->
						publisher.createWithEvent(new CharacterizationEntity(ENTITY_ID))),
				Arguments.of("update", (Function<DirectEntityEventPublisher, Mono<?>>) publisher ->
						publisher.updateWithEvent(ENTITY_ID, patch, CharacterizationEntity.class)),
				Arguments.of("delete", (Function<DirectEntityEventPublisher, Mono<?>>) publisher ->
						publisher.deleteWithEvent(ENTITY_URI, List.of(ENTITY_TYPE))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("failedWrites")
	void aFailedWriteKeepsItsErrorAndNotifiesNoListener(String name,
			Function<DirectEntityEventPublisher, Mono<?>> write) {
		IllegalStateException failure = new IllegalStateException("write failed");
		when(repository.get(ENTITY_URI, CharacterizationEntity.class))
				.thenReturn(Mono.just(new CharacterizationEntity(ENTITY_ID)));
		when(repository.createDomainEntity(any())).thenReturn(Mono.error(failure));
		when(repository.updateDomainEntity(any(), any())).thenReturn(Mono.error(failure));
		when(repository.deleteDomainEntity(any())).thenReturn(Mono.error(failure));

		assertSame(failure, assertThrows(IllegalStateException.class, () -> write.apply(publisher).block()));

		verifyNoInteractions(changeListener);
	}

	@Test
	void anEventFailureDoesNotFailTheWrite() {
		CharacterizationEntity entity = new CharacterizationEntity(ENTITY_ID);
		when(repository.createDomainEntity(any())).thenReturn(Mono.empty());
		when(eventHandler.handleCreateEvent(any())).thenReturn(Mono.error(new IllegalStateException()));

		publisher.createWithEvent(entity).block();

		verify(eventHandler).handleCreateEvent(entity);
	}
}
