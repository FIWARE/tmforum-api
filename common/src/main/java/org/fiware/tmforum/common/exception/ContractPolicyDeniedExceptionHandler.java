package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.ContractPolicyDeniedException;

/**
 * Answers a write refused by a contract policy with {@code 403}, as {@link TmForumExceptionHandler} answers a
 * {@code FORBIDDEN} {@link TmForumException}; the message names the offering and, when one denied, the policy uid.
 */
@Produces
@Singleton
@Requires(classes = {ContractPolicyDeniedException.class, ExceptionHandler.class})
@Slf4j
public class ContractPolicyDeniedExceptionHandler
		implements ExceptionHandler<ContractPolicyDeniedException, HttpResponse<ErrorDetails>> {

	private final TmForumExceptionHandler tmForumExceptionHandler;

	public ContractPolicyDeniedExceptionHandler(TmForumExceptionHandler tmForumExceptionHandler) {
		this.tmForumExceptionHandler = tmForumExceptionHandler;
	}

	@Override
	public HttpResponse<ErrorDetails> handle(HttpRequest request, ContractPolicyDeniedException exception) {
		log.debug("Contract policy denied the write: {}", exception.getMessage());
		return tmForumExceptionHandler.handle(request,
				new TmForumException(exception.getMessage(), TmForumExceptionReason.FORBIDDEN));
	}
}
