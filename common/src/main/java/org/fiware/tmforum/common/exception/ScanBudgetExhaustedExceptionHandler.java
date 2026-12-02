package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.ScanBudgetExhaustedException;

/**
 * Answers a refilled list page the scan budget could not fill with {@code 400} instead of a short page, which a client
 * would read as the last one.
 */
@Produces
@Singleton
@Requires(classes = {ScanBudgetExhaustedException.class, ExceptionHandler.class})
@Slf4j
public class ScanBudgetExhaustedExceptionHandler
		implements ExceptionHandler<ScanBudgetExhaustedException, HttpResponse<ErrorDetails>> {

	/** The {@code ErrorDetails.message} format, filled with offset, limit and budget. */
	public static final String MESSAGE = "The page at offset %d, limit %d could not be filled within the access-policy "
			+ "scan budget of %d entities. Narrow the filter, or use a smaller offset or limit.";
	private static final String LOG_MESSAGE = "Scan budget of {} entities exhausted for {} at offset {}, limit {}; "
			+ "raise access-policy.max-scan if such pages must be served.";
	private static final String UNKNOWN_PATH = "a list outside a request";

	@Override
	public HttpResponse<ErrorDetails> handle(HttpRequest request, ScanBudgetExhaustedException exception) {
		log.warn(LOG_MESSAGE, exception.budget(), request == null ? UNKNOWN_PATH : request.getPath(),
				exception.offset(), exception.limit());
		return HttpResponse.status(HttpStatus.BAD_REQUEST).body(new ErrorDetails(HttpStatus.BAD_REQUEST.toString(),
				HttpStatus.BAD_REQUEST.getReason(),
				String.format(MESSAGE, exception.offset(), exception.limit(), exception.budget()),
				HttpStatus.BAD_REQUEST.toString(),
				null));
	}
}
