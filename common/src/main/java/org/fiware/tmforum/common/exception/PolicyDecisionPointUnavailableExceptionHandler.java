package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.PolicyDecisionPointUnavailableException;

/**
 * Answers a list or write the PDP could not decide with {@code 503} and a {@code Retry-After}: an outage, not a client
 * error, and not a page the client could tell apart from a filtered one.
 */
@Produces
@Singleton
@Requires(classes = {PolicyDecisionPointUnavailableException.class, ExceptionHandler.class})
@Slf4j
public class PolicyDecisionPointUnavailableExceptionHandler
		implements ExceptionHandler<PolicyDecisionPointUnavailableException, HttpResponse<ErrorDetails>> {

	/** The {@code ErrorDetails.message}. */
	public static final String MESSAGE = "The access policy decision point is unavailable. Retry later.";
	/** Seconds a client waits before retrying: longer than for a full list cap, since an outage outlasts a list. */
	public static final int RETRY_AFTER_SECONDS = 5;
	private static final String LOG_MESSAGE = "Answered 503 to {}: the PDP gave no verdict ({}). Check the PDP's "
			+ "availability, or access-policy.pdp.timeout";
	private static final String UNKNOWN_PATH = "a request outside the HTTP context";

	@Override
	public HttpResponse<ErrorDetails> handle(HttpRequest request, PolicyDecisionPointUnavailableException exception) {
		log.warn(LOG_MESSAGE, request == null ? UNKNOWN_PATH : request.getPath(), exception.getMessage());
		return HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE)
				.header(HttpHeaders.RETRY_AFTER, String.valueOf(RETRY_AFTER_SECONDS))
				.body(new ErrorDetails(HttpStatus.SERVICE_UNAVAILABLE.toString(),
						HttpStatus.SERVICE_UNAVAILABLE.getReason(), MESSAGE, HttpStatus.SERVICE_UNAVAILABLE.toString(),
						null));
	}
}
