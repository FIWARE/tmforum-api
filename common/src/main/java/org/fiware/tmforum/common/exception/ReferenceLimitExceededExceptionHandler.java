package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.ReferenceLimitExceededException;

/**
 * Answers a reference list naming more ids than reference validation reads with {@code 400}.
 */
@Produces
@Singleton
@Requires(classes = {ReferenceLimitExceededException.class, ExceptionHandler.class})
@Slf4j
public class ReferenceLimitExceededExceptionHandler
		implements ExceptionHandler<ReferenceLimitExceededException, HttpResponse<ErrorDetails>> {

	private static final String LOG_MESSAGE = "Refused a reference list naming {} ids, more than "
			+ "access-policy.max-references ({}).";

	private final TmForumExceptionHandler tmForumExceptionHandler;

	public ReferenceLimitExceededExceptionHandler(TmForumExceptionHandler tmForumExceptionHandler) {
		this.tmForumExceptionHandler = tmForumExceptionHandler;
	}

	@Override
	public HttpResponse<ErrorDetails> handle(HttpRequest request, ReferenceLimitExceededException exception) {
		log.info(LOG_MESSAGE, exception.referenced(), exception.limit());
		return tmForumExceptionHandler.handle(request,
				new TmForumException(exception.getMessage(), TmForumExceptionReason.INVALID_DATA));
	}
}
