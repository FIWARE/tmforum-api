package org.fiware.tmforum.common.exception;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import org.fiware.tmforum.accesspolicy.ListCapacityExceededException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ListCapacityExceededExceptionHandlerTest {

	private static final int CAPACITY = 32;
	private static final String PROPERTY = "access-policy.max-concurrent-lists";
	private static final String SERVICE_UNAVAILABLE = HttpStatus.SERVICE_UNAVAILABLE.toString();

	private final ListCapacityExceededExceptionHandler handler = new ListCapacityExceededExceptionHandler();

	private static Stream<Arguments> requests() {
		return Stream.of(
				Arguments.of("A request is logged with its path.", HttpRequest.GET("/productOffering")),
				Arguments.of("A missing request does not fail the handler.", null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("requests")
	void answersServiceUnavailable(String message, HttpRequest<?> request) {
		HttpResponse<ErrorDetails> response = handler.handle(request, new ListCapacityExceededException(PROPERTY, CAPACITY));

		assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatus(), message);
		assertEquals(new ErrorDetails(SERVICE_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE.getReason(),
						ListCapacityExceededExceptionHandler.MESSAGE, SERVICE_UNAVAILABLE, null),
				response.body(), message);
		assertEquals(String.valueOf(ListCapacityExceededExceptionHandler.RETRY_AFTER_SECONDS),
				response.getHeaders().get(HttpHeaders.RETRY_AFTER), message);
	}
}
