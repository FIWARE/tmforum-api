package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.ContractOfferingLimitExceededException;

/**
 * Answers an order or quote write referencing more offerings than the contract check reads with {@code 400}.
 */
@Produces
@Singleton
@Requires(classes = {ContractOfferingLimitExceededException.class, ExceptionHandler.class})
@Slf4j
public class ContractOfferingLimitExceededExceptionHandler
		implements ExceptionHandler<ContractOfferingLimitExceededException, HttpResponse<ErrorDetails>> {

	private static final String LOG_MESSAGE = "Refused a write referencing {} offerings, more than "
			+ "access-policy.max-contract-offerings ({}).";

	private final TmForumExceptionHandler tmForumExceptionHandler;

	public ContractOfferingLimitExceededExceptionHandler(TmForumExceptionHandler tmForumExceptionHandler) {
		this.tmForumExceptionHandler = tmForumExceptionHandler;
	}

	@Override
	public HttpResponse<ErrorDetails> handle(HttpRequest request, ContractOfferingLimitExceededException exception) {
		log.info(LOG_MESSAGE, exception.referenced(), exception.limit());
		return tmForumExceptionHandler.handle(request,
				new TmForumException(exception.getMessage(), TmForumExceptionReason.INVALID_DATA));
	}
}
