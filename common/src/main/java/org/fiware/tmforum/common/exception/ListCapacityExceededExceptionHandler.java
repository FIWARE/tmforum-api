package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.ListCapacityExceededException;

/**
 * Answers a list the access policy had no capacity to decide with {@code 503}, so the client retries later.
 */
@Produces
@Singleton
@Requires(classes = {ListCapacityExceededException.class, ExceptionHandler.class})
@Slf4j
public class ListCapacityExceededExceptionHandler
		implements ExceptionHandler<ListCapacityExceededException, HttpResponse<ErrorDetails>> {

	/** The {@code ErrorDetails.message}. */
	public static final String MESSAGE = "Too many lists are being filtered by access policies. Retry later.";
	private static final String LOG_MESSAGE = "Rejected a list of {}: {} decided lists already in flight; raise "
			+ "access-policy.max-concurrent-lists if the PDP and storage can take more.";
	private static final String UNKNOWN_PATH = "a list outside a request";

	@Override
	public HttpResponse<ErrorDetails> handle(HttpRequest request, ListCapacityExceededException exception) {
		log.warn(LOG_MESSAGE, request == null ? UNKNOWN_PATH : request.getPath(), exception.capacity());
		return HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE).body(new ErrorDetails(
				HttpStatus.SERVICE_UNAVAILABLE.toString(), HttpStatus.SERVICE_UNAVAILABLE.getReason(), MESSAGE,
				HttpStatus.SERVICE_UNAVAILABLE.toString(), null));
	}
}
