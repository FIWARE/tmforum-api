package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.exceptions.ConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tests the view lookup by class and the boot failure for two views of related types. */
class PolicyResourceViewsTest {

	static class Viewed {
	}

	static class ViewedChild extends Viewed {
	}

	static class Unviewed {
	}

	private static <T> PolicyResourceView<T> viewOf(Class<T> type) {
		return new PolicyResourceView<>() {
			@Override
			public Class<T> viewedType() {
				return type;
			}

			@Override
			public Object view(T entity) {
				return entity;
			}
		};
	}

	@Test
	void findsTheViewOfATypeAndItsSubclasses() {
		PolicyResourceView<Viewed> view = viewOf(Viewed.class);
		PolicyResourceViews views = new PolicyResourceViews(List.of(view), List.of());

		assertEquals(Optional.of(view), views.find(Viewed.class));
		assertEquals(Optional.of(view), views.find(ViewedChild.class));
		assertEquals(Optional.empty(), views.find(Unviewed.class));
	}

	private static Stream<Arguments> relatedViews() {
		return Stream.of(
				Arguments.of("same type", viewOf(Viewed.class), viewOf(Viewed.class)),
				Arguments.of("parent then child", viewOf(Viewed.class), viewOf(ViewedChild.class)),
				Arguments.of("child then parent", viewOf(ViewedChild.class), viewOf(Viewed.class)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("relatedViews")
	void relatedViewsFailTheBoot(String name, PolicyResourceView<?> first, PolicyResourceView<?> second) {
		assertThrows(ConfigurationException.class, () -> new PolicyResourceViews(List.of(first, second), List.of()));
	}
}
