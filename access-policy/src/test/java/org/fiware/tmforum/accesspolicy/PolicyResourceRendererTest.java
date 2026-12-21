package org.fiware.tmforum.accesspolicy;

import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The render never sees the current request, so its {@code fields} cannot cut the entity the PDP gets. */
class PolicyResourceRendererTest {

	private static final String FIELDS_PATH = "/productOffering/urn:ngsi-ld:product-offering:1?fields=name";
	private static final byte[] RENDERED_BYTES = {1};
	private static final Map<String, Object> RENDERED = Map.of("id", "urn:ngsi-ld:product-offering:1");

	record Offering(String id) {
	}

	private static Stream<Arguments> requests() {
		Function<Supplier<Map<String, Object>>, Map<String, Object>> outside = Supplier::get;
		Function<Supplier<Map<String, Object>>, Map<String, Object>> inside = call -> ServerRequestContext.with(
				HttpRequest.GET(FIELDS_PATH), (Supplier<Map<String, Object>>) () -> {
					Map<String, Object> rendered = call.get();
					assertEquals(FIELDS_PATH, ServerRequestContext.currentRequest().orElseThrow().getUri().toString(),
							"request current again after render");
					return rendered;
				});
		return Stream.of(
				Arguments.of(Named.of("no current request", outside)),
				Arguments.of(Named.of("current request with fields", inside)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("requests")
	void rendersWithoutTheCurrentRequest(Function<Supplier<Map<String, Object>>, Map<String, Object>> request)
			throws IOException {
		List<Optional<?>> seen = new ArrayList<>();
		PolicyResourceView<Offering> view = new PolicyResourceView<>() {
			@Override
			public Class<Offering> viewedType() {
				return Offering.class;
			}

			@Override
			public Object view(Offering entity) {
				seen.add(ServerRequestContext.currentRequest());
				return entity;
			}
		};
		JsonMapper jsonMapper = mock(JsonMapper.class);
		when(jsonMapper.writeValueAsBytes(any())).thenAnswer(invocation -> {
			seen.add(ServerRequestContext.currentRequest());
			return RENDERED_BYTES;
		});
		when(jsonMapper.readValue(any(byte[].class), any(Argument.class))).thenAnswer(invocation -> {
			seen.add(ServerRequestContext.currentRequest());
			return RENDERED;
		});
		PolicyResourceViews views = mock(PolicyResourceViews.class);
		when(views.find(Offering.class)).thenReturn(Optional.of(view));
		PolicyResourceRenderer renderer = new PolicyResourceRenderer(jsonMapper, views);

		assertEquals(RENDERED, request.apply(() -> renderer.render(new Offering("1"))));
		assertEquals(List.of(Optional.empty(), Optional.empty(), Optional.empty()), seen);
	}
}
