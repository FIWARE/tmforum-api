package org.fiware.tmforum.accesspolicy;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpHeaders;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class AccessAuditRequestIdTest {

	private static final String PATH = "/productOffering";
	private static final String REQUEST_ID = "req-42.a:b_C";
	private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
	private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";
	private static final String GENERATED = "generated";

	private static Stream<Arguments> headers() {
		return Stream.of(
				Arguments.of("valid request id", Map.of(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID),
						REQUEST_ID),
				Arguments.of("request id wins over traceparent", Map.of(AccessAuditRequestId.REQUEST_ID_HEADER,
						REQUEST_ID, AccessAuditRequestId.TRACEPARENT_HEADER, TRACEPARENT), REQUEST_ID),
				Arguments.of("request id at the length limit", Map.of(AccessAuditRequestId.REQUEST_ID_HEADER,
						"a".repeat(AccessAuditRequestId.MAX_REQUEST_ID_LENGTH)),
						"a".repeat(AccessAuditRequestId.MAX_REQUEST_ID_LENGTH)),
				Arguments.of("request id with CR/LF falls through to traceparent", Map.of(
						AccessAuditRequestId.REQUEST_ID_HEADER, "abc\r\nforged=1",
						AccessAuditRequestId.TRACEPARENT_HEADER, TRACEPARENT), TRACE_ID),
				Arguments.of("request id with a space falls through", Map.of(AccessAuditRequestId.REQUEST_ID_HEADER,
						"abc def"), GENERATED),
				Arguments.of("too long request id falls through", Map.of(AccessAuditRequestId.REQUEST_ID_HEADER,
						"a".repeat(AccessAuditRequestId.MAX_REQUEST_ID_LENGTH + 1)), GENERATED),
				Arguments.of("valid traceparent", Map.of(AccessAuditRequestId.TRACEPARENT_HEADER, TRACEPARENT),
						TRACE_ID),
				Arguments.of("malformed traceparent", Map.of(AccessAuditRequestId.TRACEPARENT_HEADER,
						"00-" + TRACE_ID + "-01"), GENERATED),
				Arguments.of("uppercase traceparent", Map.of(AccessAuditRequestId.TRACEPARENT_HEADER,
						TRACEPARENT.toUpperCase()), GENERATED),
				Arguments.of("all-zero trace id", Map.of(AccessAuditRequestId.TRACEPARENT_HEADER,
						"00-" + "0".repeat(TRACE_ID.length()) + "-00f067aa0ba902b7-01"), GENERATED),
				Arguments.of("no header", Map.of(), GENERATED));
	}

	@DisplayName("The request id comes from a safe X-Request-ID, else a valid traceparent, else a generated UUID.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("headers")
	void resolvesRequestId(String name, Map<String, String> headers, String expected) {
		// Netty refuses CR/LF when a header is set, so the values bypass it the way a non-Netty request would
		MutableHttpHeaders unvalidated = mock(MutableHttpHeaders.class);
		when(unvalidated.getFirst(anyString()))
				.thenAnswer(invocation -> Optional.ofNullable(headers.get(invocation.<String>getArgument(0))));
		HttpRequest<?> request = spy(HttpRequest.GET(PATH));
		doReturn(unvalidated).when(request).getHeaders();
		String id = AccessAuditRequestId.of(request);
		if (GENERATED.equals(expected)) {
			assertDoesNotThrow(() -> UUID.fromString(id), String.format("%s should be a generated UUID.", id));
		} else {
			assertEquals(expected, id, "The id should be taken from the headers.");
		}
	}

	@DisplayName("A request keeps the id it resolved first.")
	@Test
	void idIsStablePerRequest() {
		MutableHttpRequest<?> request = HttpRequest.GET(PATH);
		assertEquals(AccessAuditRequestId.of(request), AccessAuditRequestId.of(request),
				"Every record of a request must share its id.");
	}
}
