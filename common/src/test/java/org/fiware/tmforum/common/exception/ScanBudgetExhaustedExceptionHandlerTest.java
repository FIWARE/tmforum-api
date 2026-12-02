package org.fiware.tmforum.common.exception;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import org.fiware.tmforum.accesspolicy.ScanBudgetExhaustedException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ScanBudgetExhaustedExceptionHandlerTest {

	private static final int OFFSET = 20000;
	private static final int LIMIT = 10;
	private static final int BUDGET = 10000;
	private static final String BAD_REQUEST = HttpStatus.BAD_REQUEST.toString();

	private final ScanBudgetExhaustedExceptionHandler handler = new ScanBudgetExhaustedExceptionHandler();

	private static Stream<Arguments> requests() {
		return Stream.of(
				Arguments.of("A request is logged with its path.", HttpRequest.GET("/productOffering")),
				Arguments.of("A missing request does not fail the handler.", null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("requests")
	void answersBadRequestWithTheBudget(String message, HttpRequest<?> request) {
		HttpResponse<ErrorDetails> response = handler.handle(request,
				new ScanBudgetExhaustedException(OFFSET, LIMIT, BUDGET));

		assertEquals(HttpStatus.BAD_REQUEST, response.getStatus(), message);
		assertEquals(new ErrorDetails(BAD_REQUEST, HttpStatus.BAD_REQUEST.getReason(),
						String.format(ScanBudgetExhaustedExceptionHandler.MESSAGE, OFFSET, LIMIT, BUDGET), BAD_REQUEST,
						null),
				response.body(), message);
	}
}
