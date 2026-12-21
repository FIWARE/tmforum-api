package org.fiware.tmforum.common.exception;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import lombok.extern.slf4j.Slf4j;

import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.ReferenceLimitExceededException;

import java.util.Optional;

@Produces
@Singleton
@Requires(classes = { TmForumException.class, ExceptionHandler.class})
@Slf4j
public class TmForumExceptionHandler implements ExceptionHandler<TmForumException, HttpResponse<ErrorDetails>> {

    private static final String REFERENCE_CAUSE_FORMAT = "%s - %s";

    @Override
    public HttpResponse<ErrorDetails> handle(HttpRequest request, TmForumException exception) {
        log.debug("Got TMForum  Exception:", exception);
        // a controller's onErrorMap wraps the request's reference limit like a missing reference; answer it as itself
        Optional<ReferenceLimitExceededException> referenceLimit = referenceLimitCause(exception);
        if (referenceLimit.isPresent()) {
            log.info(ReferenceLimitExceededExceptionHandler.LOG_MESSAGE, referenceLimit.get().referenced(),
                    referenceLimit.get().limit());
            return handle(request,
                    new TmForumException(referenceLimit.get().getMessage(), TmForumExceptionReason.INVALID_DATA));
        }
        return switch (exception.getExceptionReason()) {
            case CONFLICT -> HttpResponse.status(HttpStatus.CONFLICT).body(new ErrorDetails(HttpStatus.CONFLICT.toString(),
                    HttpStatus.CONFLICT.getReason(),
                    String.format("At least one of the entities already exists - %s", exception.getMessage()),
                    HttpStatus.CONFLICT.toString(),
                    null));
            case INVALID_RELATIONSHIP -> HttpResponse.status(HttpStatus.BAD_REQUEST).body(new ErrorDetails(HttpStatus.BAD_REQUEST.toString(),
                    HttpStatus.BAD_REQUEST.getReason(),
                    String.format("At least one of the references does not exist - %s", withReferenceCause(exception)),
                    HttpStatus.BAD_REQUEST.toString(),
                    null));
            case INVALID_DATA -> HttpResponse.status(HttpStatus.BAD_REQUEST).body(new ErrorDetails(HttpStatus.BAD_REQUEST.toString(),
                    HttpStatus.BAD_REQUEST.getReason(),
                    String.format("The request contained invalid data - %s", exception.getMessage()),
                    HttpStatus.BAD_REQUEST.toString(),
                    null));
            case NOT_FOUND -> HttpResponse.status(HttpStatus.NOT_FOUND).body(new ErrorDetails(HttpStatus.NOT_FOUND.toString(),
                    HttpStatus.NOT_FOUND.getReason(),
                    String.format("The requested object could not be found - %s", exception.getMessage()),
                    HttpStatus.NOT_FOUND.toString(),
                    null));
            case FORBIDDEN -> HttpResponse.status(HttpStatus.FORBIDDEN).body(new ErrorDetails(HttpStatus.FORBIDDEN.toString(),
                    HttpStatus.FORBIDDEN.getReason(),
                    String.format("The requested operation is not permitted - %s", exception.getMessage()),
                    HttpStatus.FORBIDDEN.toString(),
                    null));
            default -> HttpResponse.status(HttpStatus.INTERNAL_SERVER_ERROR).body(new ErrorDetails(HttpStatus.INTERNAL_SERVER_ERROR.toString(),
                    HttpStatus.INTERNAL_SERVER_ERROR.getReason(),
                    String.format("An unexpected error happened - %s", exception.getMessage()),
                    HttpStatus.INTERNAL_SERVER_ERROR.toString(),
                    null));
        };
    }

    private static Optional<ReferenceLimitExceededException> referenceLimitCause(TmForumException exception) {
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof ReferenceLimitExceededException referenceLimit) {
                return Optional.of(referenceLimit);
            }
        }
        return Optional.empty();
    }

    // controllers wrap the validation failure in their own message; keep the unresolved references visible
    private static String withReferenceCause(TmForumException exception) {
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof NonExistentReferenceException) {
                return String.format(REFERENCE_CAUSE_FORMAT, exception.getMessage(), cause.getMessage());
            }
        }
        return exception.getMessage();
    }
}
