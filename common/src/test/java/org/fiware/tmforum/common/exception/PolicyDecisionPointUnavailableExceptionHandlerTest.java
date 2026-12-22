package org.fiware.tmforum.common.exception;

import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import org.fiware.tmforum.accesspolicy.PolicyDecisionPointUnavailableException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PolicyDecisionPointUnavailableExceptionHandlerTest {

	private static final String POLICY_UID = "urn:policy:secret";
	private static final String REASON = "PDP timed out";
	private static final String SERVICE_UNAVAILABLE = HttpStatus.SERVICE_UNAVAILABLE.toString();

	private final PolicyDecisionPointUnavailableExceptionHandler handler =
			new PolicyDecisionPointUnavailableExceptionHandler();

	private static Stream<Arguments> requests() {
		return Stream.of(
				Arguments.of("A request is logged with its path.", HttpRequest.GET("/productOffering")),
				Arguments.of("A missing request does not fail the handler.", null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("requests")
	void answersServiceUnavailableWithoutThePolicy(String message, HttpRequest<?> request) {
		HttpResponse<ErrorDetails> response = handler.handle(request,
				new PolicyDecisionPointUnavailableException(POLICY_UID, REASON));

		assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatus(), message);
		assertEquals(new ErrorDetails(SERVICE_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE.getReason(),
						PolicyDecisionPointUnavailableExceptionHandler.MESSAGE, SERVICE_UNAVAILABLE, null),
				response.body(), message);
		assertFalse(response.body().toString().contains(POLICY_UID), "The policy uid is logged, never answered.");
		assertEquals(String.valueOf(PolicyDecisionPointUnavailableExceptionHandler.RETRY_AFTER_SECONDS),
				response.getHeaders().get(HttpHeaders.RETRY_AFTER), message);
	}
}
