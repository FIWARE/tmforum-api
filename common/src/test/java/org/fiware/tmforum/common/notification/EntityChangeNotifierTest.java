package org.fiware.tmforum.common.notification;

import org.fiware.tmforum.storage.EntityChangeListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EntityChangeNotifierTest {

	private static final URI ID = URI.create("urn:ngsi-ld:characterization-entity:1");

	/** How the first of two listeners behaves. */
	enum FirstListener {
		COMPLETES, ERRORS, THROWS
	}

	static Stream<Arguments> firstListeners() {
		return Stream.of(FirstListener.values()).map(Arguments::of);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("firstListeners")
	void everyListenerIsToldInOrderAndNoFailureEscapes(FirstListener first) {
		List<String> calls = new ArrayList<>();
		EntityChangeListener firstListener = id -> {
			calls.add("first " + id);
			return switch (first) {
				case COMPLETES -> Mono.empty();
				case ERRORS -> Mono.error(new IllegalStateException("cache down"));
				case THROWS -> throw new IllegalStateException("cache down");
			};
		};
		EntityChangeListener secondListener = id -> Mono.fromRunnable(() -> calls.add("second " + id));

		new EntityChangeNotifier(List.of(firstListener, secondListener)).changed(ID).block();

		assertEquals(List.of("first " + ID, "second " + ID), calls);
	}

	@Test
	void withoutListenersItCompletes() {
		assertNull(new EntityChangeNotifier(List.of()).changed(ID).block());
	}
}
