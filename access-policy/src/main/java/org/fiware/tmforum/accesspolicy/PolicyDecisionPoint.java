package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.http.uri.UriBuilder;
import io.micronaut.json.JsonMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Asks the external PDP for its verdict on one policy. An absolute {@code pdp.url} is used as is, otherwise the
 * relative {@code pdp.path} resolves against the {@code micronaut.http.services.pdp} service.
 * <p>
 * The answer is the ODRL-PAP's: {@code 200 {"allow": true|false, "explanation": ["…"]}}, with the explanation sent
 * only on a denial.
 */
@Slf4j
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyDecisionPoint {

	static final String SERVICE_ID = "pdp";
	static final String SERVICE_PREFIX = "micronaut.http.services." + SERVICE_ID;

	static final String TIMED_OUT = "PDP timed out after %s";
	static final String ANSWERED = "PDP answered %d";
	static final String UNPARSABLE = "PDP answer unparsable";
	static final String NO_ANSWER = "PDP answered nothing";
	static final String UNREACHABLE = "PDP unreachable: %s";

	private static final String ALLOW_FIELD = "allow";
	private static final String EXPLANATION_FIELD = "explanation";
	private static final String EXPLANATION_SEPARATOR = "; ";

	private final AccessPolicyProperties properties;
	private final HttpClient httpClient;
	private final JsonMapper jsonMapper;
	private final URI endpoint;

	@Inject
	public PolicyDecisionPoint(AccessPolicyProperties properties, @Client(id = SERVICE_ID) HttpClient httpClient,
			JsonMapper jsonMapper) {
		this.properties = properties;
		this.httpClient = httpClient;
		this.jsonMapper = jsonMapper;
		this.endpoint = endpoint(properties.getPdp());
	}

	/**
	 * Never errors or completes empty: a timeout, a non-200 answer or an unparsable body is a
	 * {@link AccessDecision.Source#PDP_FAILURE} decision that permits only under {@code fail-open}.
	 */
	public Mono<AccessDecision> decide(String policyUid, ValidationRequest request) {
		Duration timeout = properties.getPdp().getTimeout();
		// deferred, so a synchronous throw from the request factory or the client is tagged like any other failure
		return Mono.defer(() -> Mono.from(httpClient.exchange(
						HttpRequest.POST(endpoint.toString(), request).contentType(MediaType.APPLICATION_JSON_TYPE),
						String.class)))
				// bounds the call whatever the HTTP client's own timeouts are
				.timeout(timeout)
				.map(response -> verdict(policyUid, response))
				.switchIfEmpty(Mono.error(() -> new UnusableAnswer(NO_ANSWER)))
				.onErrorResume(error -> Mono.just(failure(policyUid, reasonOf(error, timeout))));
	}

	private AccessDecision verdict(String policyUid, HttpResponse<String> response) {
		if (response.code() != HttpStatus.OK.getCode()) {
			throw new UnusableAnswer(String.format(ANSWERED, response.code()));
		}
		PdpResponse answer = parse(response.getBody().orElse(""));
		return AccessDecision.policy(answer.allow(), answer.reason(), policyUid);
	}

	// a map, since binding would coerce a "true" string and default a missing allow to a policy denial;
	// not Micronaut's JsonNode, which the application's mapper cannot bind
	private PdpResponse parse(String body) {
		Map<?, ?> answer;
		try {
			answer = jsonMapper.readValue(body, Map.class);
		} catch (IOException | RuntimeException e) {
			throw new UnusableAnswer(UNPARSABLE);
		}
		if (answer == null || !(answer.get(ALLOW_FIELD) instanceof Boolean allow)) {
			throw new UnusableAnswer(UNPARSABLE);
		}
		return new PdpResponse(allow, explanation(answer.get(EXPLANATION_FIELD)));
	}

	// the PAP sends the explanation as an array of strings, and only when it denies; a PDP answering a plain string
	// is taken as it is, anything else leaves the decision without a reason
	private static String explanation(Object explanation) {
		if (explanation instanceof String single) {
			return single.isBlank() ? null : single;
		}
		if (!(explanation instanceof Collection<?> lines)) {
			return null;
		}
		String joined = lines.stream()
				.filter(String.class::isInstance)
				.map(String.class::cast)
				.collect(Collectors.joining(EXPLANATION_SEPARATOR));
		return joined.isBlank() ? null : joined;
	}

	private AccessDecision failure(String policyUid, String reason) {
		log.warn("The PDP call for policy {} failed: {}", policyUid, reason);
		return AccessDecision.failure(policyUid, reason, properties.isFailOpen());
	}

	// never the body, the subject or its claims: the reason ends up in logs and audit records
	private static String reasonOf(Throwable error, Duration timeout) {
		if (error instanceof UnusableAnswer unusable) {
			return unusable.getMessage();
		}
		if (error instanceof TimeoutException) {
			return String.format(TIMED_OUT, timeout);
		}
		if (error instanceof HttpClientResponseException response) {
			return String.format(ANSWERED, response.code());
		}
		return String.format(UNREACHABLE, error.getClass().getName());
	}

	// parsed once, so a malformed path fails the bean's creation instead of every call
	private static URI endpoint(AccessPolicyProperties.Pdp pdp) {
		String url = pdp.getUrl();
		if (url == null || url.isBlank()) {
			return URI.create(pdp.getPath());
		}
		return UriBuilder.of(url).path(pdp.getPath()).build();
	}

	private record PdpResponse(boolean allow, String reason) {
	}

	private static final class UnusableAnswer extends RuntimeException {
		UnusableAnswer(String reason) {
			super(reason, null, false, false);
		}
	}
}
