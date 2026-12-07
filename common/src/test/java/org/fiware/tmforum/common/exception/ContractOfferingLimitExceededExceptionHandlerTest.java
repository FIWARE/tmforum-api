package org.fiware.tmforum.common.exception;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import org.fiware.tmforum.accesspolicy.ContractOfferingLimitExceededException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContractOfferingLimitExceededExceptionHandlerTest {

	private static final int REFERENCED = 101;
	private static final int LIMIT = 100;

	private final ContractOfferingLimitExceededExceptionHandler handler =
			new ContractOfferingLimitExceededExceptionHandler(new TmForumExceptionHandler());

	@Test
	void answersBadRequestNamingCountAndLimit() {
		HttpResponse<ErrorDetails> response = handler.handle(HttpRequest.POST("/productOrder", ""),
				new ContractOfferingLimitExceededException(REFERENCED, LIMIT));

		assertEquals(HttpStatus.BAD_REQUEST, response.getStatus());
		String message = response.body().message();
		assertTrue(message.contains(String.valueOf(REFERENCED)), message);
		assertTrue(message.contains(String.valueOf(LIMIT)), message);
	}
}
