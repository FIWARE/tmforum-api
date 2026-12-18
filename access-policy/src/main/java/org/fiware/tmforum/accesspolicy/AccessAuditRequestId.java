package org.fiware.tmforum.accesspolicy;

import io.micronaut.http.HttpRequest;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The id every audit record of one request shares: a safe {@code X-Request-ID}, else the trace id of a valid W3C
 * {@code traceparent}, else a random UUID. Resolved once and cached on the request; an unsafe header is ignored, so it
 * cannot inject into the log.
 */
public final class AccessAuditRequestId {

	public static final String REQUEST_ID_HEADER = "X-Request-ID";
	public static final String TRACEPARENT_HEADER = "traceparent";
	static final int MAX_REQUEST_ID_LENGTH = 128;
	static final String ATTRIBUTE = AccessAuditRequestId.class.getName();
	private static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1," + MAX_REQUEST_ID_LENGTH + "}");
	private static final int TRACE_ID_LENGTH = 32;
	private static final int PARENT_ID_LENGTH = 16;
	private static final String TRACE_ID_GROUP = "traceId";
	// version-traceid-parentid-flags, see https://www.w3.org/TR/trace-context/#traceparent-header-field-values
	private static final Pattern TRACEPARENT = Pattern.compile("[0-9a-f]{2}-(?<" + TRACE_ID_GROUP + ">[0-9a-f]{"
			+ TRACE_ID_LENGTH + "})-[0-9a-f]{" + PARENT_ID_LENGTH + "}-[0-9a-f]{2}");
	private static final String INVALID_TRACE_ID = "0".repeat(TRACE_ID_LENGTH);

	private AccessAuditRequestId() {
	}

	/** The request's id, resolved on the first call and stored as a request attribute for every later one. */
	public static String of(HttpRequest<?> request) {
		synchronized (request) {
			return request.getAttribute(ATTRIBUTE, String.class).orElseGet(() -> {
				String resolved = resolve(request);
				request.setAttribute(ATTRIBUTE, resolved);
				return resolved;
			});
		}
	}

	private static String resolve(HttpRequest<?> request) {
		return request.getHeaders().getFirst(REQUEST_ID_HEADER)
				.filter(id -> SAFE_REQUEST_ID.matcher(id).matches())
				.or(() -> request.getHeaders().getFirst(TRACEPARENT_HEADER).flatMap(AccessAuditRequestId::traceId))
				.orElseGet(() -> UUID.randomUUID().toString());
	}

	private static Optional<String> traceId(String traceparent) {
		Matcher matcher = TRACEPARENT.matcher(traceparent);
		if (!matcher.matches()) {
			return Optional.empty();
		}
		return Optional.of(matcher.group(TRACE_ID_GROUP)).filter(id -> !INVALID_TRACE_ID.equals(id));
	}
}
