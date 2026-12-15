package org.fiware.tmforum.storage.postgresql;

import org.fiware.tmforum.common.notification.EntityChangeNotifier;
import org.fiware.tmforum.common.notification.EventTypes;
import org.fiware.tmforum.storage.EntityChangeListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** The change notification of {@link OutboxEntityEventPublisher}: told after a committed create, update or delete. */
class OutboxEntityEventPublisherTest {

    private static final String ID = "urn:ngsi-ld:" + DocumentTestEntities.TestCatalog.TYPE + ":1";
    private static final URI ID_URI = URI.create(ID);
    private static final List<String> TYPES = List.of(DocumentTestEntities.TestCatalog.TYPE);
    private static final Object PATCH = new Object();
    private static final Object UPDATED = new Object();
    private static final DocumentTestEntities.TestCatalog CREATED = new DocumentTestEntities.TestCatalog(ID);

    private PostgresEntityRepository repository;
    private EntityChangeListener changeListener;
    private OutboxEntityEventPublisher publisher;

    @BeforeEach
    void setUp() {
        repository = mock(PostgresEntityRepository.class);
        changeListener = mock(EntityChangeListener.class);
        when(changeListener.entityChanged(any())).thenReturn(Mono.empty());
        publisher = new OutboxEntityEventPublisher(repository, new EventTypes(Set.of()),
                new EntityChangeNotifier(List.of(changeListener)));
    }

    /** One write, scripted to succeed or fail. */
    record Write(String name, Function<PostgresEntityRepository, Mono<?>> repositoryCall,
                 Function<OutboxEntityEventPublisher, Mono<?>> publisherCall, Object result) {
        @Override
        public String toString() {
            return name;
        }
    }

    @SuppressWarnings("unchecked")
    static Stream<Arguments> writes() {
        return Stream.of(
                Arguments.of(new Write("create",
                        repository -> repository.createWithEvent(eq(CREATED), any()),
                        publisher -> publisher.createWithEvent(CREATED), null)),
                Arguments.of(new Write("update",
                        repository -> repository.updateWithEvent(eq(ID), eq(PATCH), eq(Object.class), any()),
                        publisher -> publisher.updateWithEvent(ID, PATCH, Object.class), UPDATED)),
                Arguments.of(new Write("delete",
                        repository -> repository.deleteWithEvent(eq(ID_URI), eq(TYPES), any()),
                        publisher -> publisher.deleteWithEvent(ID_URI, TYPES), null)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @ParameterizedTest(name = "{0}")
    @MethodSource("writes")
    void aCommittedWriteNotifiesTheListenersAfterwards(Write write) {
        when((Mono) write.repositoryCall().apply(repository)).thenReturn(Mono.justOrEmpty(write.result()));

        assertSame(write.result(), write.publisherCall().apply(publisher).block());

        var order = inOrder(repository, changeListener);
        write.repositoryCall().apply(order.verify(repository));
        order.verify(changeListener).entityChanged(ID_URI);
        verifyNoMoreInteractions(changeListener);
    }

    @Test
    void aCreateOfAnEntityWithoutIdNotifiesNoListener() {
        Object idLess = new Object();
        when(repository.createWithEvent(eq(idLess), any())).thenReturn(Mono.empty());

        publisher.createWithEvent(idLess).block();

        verifyNoInteractions(changeListener);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @ParameterizedTest(name = "{0}")
    @MethodSource("writes")
    void aFailedWriteKeepsItsErrorAndNotifiesNoListener(Write write) {
        IllegalStateException failure = new IllegalStateException("write failed");
        when((Mono) write.repositoryCall().apply(repository)).thenReturn(Mono.error(failure));

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> write.publisherCall().apply(publisher).block()));

        verifyNoInteractions(changeListener);
    }
}
