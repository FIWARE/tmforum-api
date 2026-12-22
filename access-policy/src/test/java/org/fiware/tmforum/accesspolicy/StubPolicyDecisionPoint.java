package org.fiware.tmforum.accesspolicy;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A loopback HTTP PDP answering by {@code (policy uid, subject identity)} rules, and by related-party and entity-id
 * rules over the forwarded entity, for tests that exercise the real {@link PolicyDecisionPoint}. Exported in the module's test-jar;
 * thread-safe.
 */
public final class StubPolicyDecisionPoint implements AutoCloseable {

	public static final String DEFAULT_DENY_REASON = "stub: no rule matched";
	public static final String NO_POLICY_UID_REASON = "stub: policy has no uid";

	/** Keys the policy uid is read from, first present wins: expanded JSON-LD, compacted, plain, node id. */
	static final List<String> POLICY_UID_KEYS = List.of("http://www.w3.org/ns/odrl/2/uid", "odrl:uid", "uid", "@id");

	private static final String POLICY_FIELD = "policy";
	private static final String JSON_INPUT_FIELD = "jsonInput";
	private static final String SUBJECT_FIELD = "subject";
	private static final String IDENTITY_FIELD = "identity";
	private static final String TOKEN_FIELD = "token";
	private static final String PAYLOAD_FIELD = "payload";
	private static final String ACTION_FIELD = "action";
	private static final String RESOURCE_FIELD = "resource";
	private static final String ENTITY_FIELD = "entity";
	private static final String RELATED_PARTY_FIELD = "relatedParty";
	private static final String PARTY_ID_FIELD = "id";
	private static final String ROLE_FIELD = "role";
	private static final String ENTITY_ID_FIELD = "id";
	private static final String ID_FIELD = "@id";
	private static final String ALLOW_FIELD = "allow";
	private static final String EXPLANATION_FIELD = "explanation";
	private static final String POST = "POST";
	private static final String CONTENT_TYPE = "Content-Type";
	private static final String APPLICATION_JSON = "application/json";
	private static final int OK = 200;
	private static final int BAD_REQUEST = 400;
	private static final int METHOD_NOT_ALLOWED = 405;
	private static final int NO_BODY = -1;
	private static final int EPHEMERAL_PORT = 0;
	private static final int DEFAULT_BACKLOG = 0;
	private static final int IMMEDIATELY = 0;

	private final HttpServer server;
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
	private final Map<RuleKey, Answer> rules = new ConcurrentHashMap<>();
	private final Map<ActionRuleKey, Answer> actionRules = new ConcurrentHashMap<>();
	private final List<RelatedPartyRule> relatedPartyRules = new CopyOnWriteArrayList<>();
	private final Set<EntityRule> entityRules = ConcurrentHashMap.newKeySet();
	private final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
	private final AtomicInteger requestCount = new AtomicInteger();
	private final AtomicReference<Answer> defaultAnswer = new AtomicReference<>(denyByDefault());
	private final AtomicReference<Integer> failureStatus = new AtomicReference<>();
	private final Map<String, Integer> policyFailureStatus = new ConcurrentHashMap<>();
	private final Map<PolicyAtAction, Integer> actionFailureStatus = new ConcurrentHashMap<>();
	private final AtomicReference<Duration> delay = new AtomicReference<>(Duration.ZERO);

	private StubPolicyDecisionPoint(HttpServer server) {
		this.server = server;
	}

	/** Starts the stub on the loopback address and an ephemeral port, serving the default PDP path. */
	public static StubPolicyDecisionPoint start() {
		return start(AccessPolicyProperties.DEFAULT_PDP_PATH);
	}

	/** Serves {@code path} instead, e.g. below the base path of a {@code micronaut.http.services.pdp.url}. */
	public static StubPolicyDecisionPoint start(String path) {
		HttpServer server;
		try {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), EPHEMERAL_PORT),
					DEFAULT_BACKLOG);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		StubPolicyDecisionPoint stub = new StubPolicyDecisionPoint(server);
		server.createContext(path, stub::handle);
		// the default executor is the single dispatcher thread, which would queue every call behind a delayed one
		server.setExecutor(stub.executor);
		server.start();
		return stub;
	}

	/** The base URL, without the path, for {@code access-policy.pdp.url}. */
	public String url() {
		InetSocketAddress address = server.getAddress();
		return "http://" + address.getHostString() + ":" + address.getPort();
	}

	/** A {@code null} identity matches the anonymous subject. */
	public StubPolicyDecisionPoint permit(String policyUid, String identity) {
		rules.put(new RuleKey(policyUid, identity), new Answer(true, null));
		return this;
	}

	/** A {@code null} identity matches the anonymous subject. */
	public StubPolicyDecisionPoint deny(String policyUid, String identity, String reason) {
		rules.put(new RuleKey(policyUid, identity), new Answer(false, reason));
		return this;
	}

	/** Like {@link #permit(String, String)}, for requests at {@code action} only; checked before the uid rules. */
	public StubPolicyDecisionPoint permit(String policyUid, String identity, String action) {
		actionRules.put(new ActionRuleKey(policyUid, identity, action), new Answer(true, null));
		return this;
	}

	/** Like {@link #deny(String, String, String)}, for requests at {@code action} only; checked before the uid rules. */
	public StubPolicyDecisionPoint deny(String policyUid, String identity, String action, String reason) {
		actionRules.put(new ActionRuleKey(policyUid, identity, action), new Answer(false, reason));
		return this;
	}

	/**
	 * Permits {@code identity} when the forwarded entity's {@code relatedParty} holds {@code partyId} in {@code role};
	 * checked before the {@code (uid, identity)} rules. Models a PAP that resolves the party id to the caller's DID,
	 * which is the PAP's job, so the stub takes the pairing as given.
	 */
	public StubPolicyDecisionPoint permitRelatedParty(String policyUid, String role, String partyId, String identity) {
		relatedPartyRules.add(new RelatedPartyRule(policyUid, role, partyId, identity));
		return this;
	}

	/**
	 * Permits {@code identity} when the forwarded entity's {@code id} is {@code entityId}; checked before the
	 * {@code (uid, identity)} rules. Tells apart the entities one inherited policy is evaluated against.
	 */
	public StubPolicyDecisionPoint permitEntity(String policyUid, String entityId, String identity) {
		entityRules.add(new EntityRule(policyUid, entityId, identity));
		return this;
	}

	/** The answer to a request no rule matches; denies with {@link #DEFAULT_DENY_REASON} until set. */
	public StubPolicyDecisionPoint defaultAnswer(boolean permitted) {
		defaultAnswer.set(permitted ? new Answer(true, null) : denyByDefault());
		return this;
	}

	/** Answers every request with {@code status} and no body, until {@link #reset()}. */
	public StubPolicyDecisionPoint failWith(int status) {
		failureStatus.set(status);
		return this;
	}

	/** Answers every request for {@code policyUid} with {@code status} and no body, until {@link #reset()}. */
	public StubPolicyDecisionPoint failWith(String policyUid, int status) {
		policyFailureStatus.put(policyUid, status);
		return this;
	}

	/** Like {@link #failWith(String, int)}, for requests at {@code action} only. */
	public StubPolicyDecisionPoint failWith(String policyUid, String action, int status) {
		actionFailureStatus.put(new PolicyAtAction(policyUid, action), status);
		return this;
	}

	/** Holds every answer back by {@code delay}, until {@link #reset()}. */
	public StubPolicyDecisionPoint delay(Duration delay) {
		this.delay.set(delay);
		return this;
	}

	/** Counts every request that reached the PDP path, answered or not. */
	public int requestCount() {
		return requestCount.get();
	}

	/** The recorded requests per policy uid and identity; a {@code null} identity is the anonymous subject. */
	public long requestCount(String policyUid, String identity) {
		return requests.stream()
				.filter(request -> Objects.equals(policyUid, policyUid(request))
						&& Objects.equals(identity, identity(request)))
				.count();
	}

	/** Like {@link #requestCount(String, String)}, for requests at {@code action} only. */
	public long requestCount(String policyUid, String identity, String action) {
		return requests.stream()
				.filter(request -> Objects.equals(policyUid, policyUid(request))
						&& Objects.equals(identity, identity(request)) && Objects.equals(action, action(request)))
				.count();
	}

	/** The {@code id}s of the entities forwarded with {@code policyUid} for {@code identity}, in arrival order. */
	public List<String> forwardedEntityIds(String policyUid, String identity) {
		return requests.stream()
				.filter(request -> Objects.equals(policyUid, policyUid(request))
						&& Objects.equals(identity, identity(request)))
				.map(StubPolicyDecisionPoint::entityId)
				.toList();
	}

	/** The parsed bodies, in arrival order; an unparsable body is not recorded. */
	public List<Map<String, Object>> requests() {
		return List.copyOf(requests);
	}

	/** The {@code subject.token} of the last recorded request; {@code null} when it carried none or none was recorded. */
	public String lastToken() {
		return requests.isEmpty() ? null : stringAt(requests.getLast(), JSON_INPUT_FIELD, SUBJECT_FIELD, TOKEN_FIELD);
	}

	/** Drops rules, failures, delay, recorded requests and the count. */
	public void reset() {
		rules.clear();
		actionRules.clear();
		relatedPartyRules.clear();
		entityRules.clear();
		requests.clear();
		requestCount.set(0);
		defaultAnswer.set(denyByDefault());
		failureStatus.set(null);
		policyFailureStatus.clear();
		actionFailureStatus.clear();
		delay.set(Duration.ZERO);
	}

	@Override
	public void close() {
		server.stop(IMMEDIATELY);
		// interrupts answers still held back by a delay
		executor.shutdownNow();
	}

	/** The uid of the request's policy, unwrapped to a string; {@code null} when there is none. */
	static String policyUid(Map<String, Object> request) {
		if (!(request.get(POLICY_FIELD) instanceof Map<?, ?> policy)) {
			return null;
		}
		return POLICY_UID_KEYS.stream()
				.filter(policy::containsKey)
				.findFirst()
				.map(key -> unwrap(policy.get(key)))
				.orElse(null);
	}

	private static String unwrap(Object value) {
		if (value instanceof String uid) {
			return uid;
		}
		if (value instanceof Map<?, ?> node) {
			return unwrap(node.get(ID_FIELD));
		}
		if (value instanceof List<?> values && !values.isEmpty()) {
			return unwrap(values.getFirst());
		}
		return null;
	}

	private static String identity(Map<String, Object> request) {
		return stringAt(request, JSON_INPUT_FIELD, SUBJECT_FIELD, IDENTITY_FIELD);
	}

	/** The payload action of a recorded request, {@code null} when absent; lets ITs filter {@link #requests()}. */
	public static String action(Map<String, Object> request) {
		return stringAt(request, JSON_INPUT_FIELD, PAYLOAD_FIELD, ACTION_FIELD);
	}

	private static String entityId(Map<String, Object> request) {
		return stringAt(request, JSON_INPUT_FIELD, PAYLOAD_FIELD, RESOURCE_FIELD, ENTITY_FIELD, ENTITY_ID_FIELD);
	}

	private static List<?> relatedParties(Map<String, Object> request) {
		return valueAt(request, JSON_INPUT_FIELD, PAYLOAD_FIELD, RESOURCE_FIELD, ENTITY_FIELD, RELATED_PARTY_FIELD)
				instanceof List<?> parties ? parties : List.of();
	}

	private static String stringAt(Object node, String... path) {
		return valueAt(node, path) instanceof String value ? value : null;
	}

	private static Object valueAt(Object node, String... path) {
		Object current = node;
		for (String key : path) {
			if (!(current instanceof Map<?, ?> map)) {
				return null;
			}
			current = map.get(key);
		}
		return current;
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			requestCount.incrementAndGet();
			if (!POST.equals(exchange.getRequestMethod())) {
				exchange.sendResponseHeaders(METHOD_NOT_ALLOWED, NO_BODY);
				return;
			}
			Map<String, Object> request;
			try {
				request = JSONObjectUtils.parse(
						new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			} catch (ParseException e) {
				exchange.sendResponseHeaders(BAD_REQUEST, NO_BODY);
				return;
			}
			requests.add(request);
			pause();
			Integer status = failureStatus.get();
			String uid = policyUid(request);
			if (status == null && uid != null) {
				status = actionFailureStatus.getOrDefault(new PolicyAtAction(uid, action(request)),
						policyFailureStatus.get(uid));
			}
			if (status != null) {
				exchange.sendResponseHeaders(status, NO_BODY);
				return;
			}
			respond(exchange, answer(request));
		}
	}

	private Answer answer(Map<String, Object> request) {
		String policyUid = policyUid(request);
		if (policyUid == null) {
			return new Answer(false, NO_POLICY_UID_REASON);
		}
		String identity = identity(request);
		List<?> parties = relatedParties(request);
		if (relatedPartyRules.stream().anyMatch(rule -> rule.matches(policyUid, identity, parties))) {
			return new Answer(true, null);
		}
		if (entityRules.contains(new EntityRule(policyUid, entityId(request), identity))) {
			return new Answer(true, null);
		}
		Answer byAction = actionRules.get(new ActionRuleKey(policyUid, identity, action(request)));
		return byAction != null ? byAction : rules.getOrDefault(new RuleKey(policyUid, identity), defaultAnswer.get());
	}

	private void pause() {
		try {
			Thread.sleep(delay.get());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void respond(HttpExchange exchange, Answer answer) throws IOException {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put(ALLOW_FIELD, answer.permitted());
		if (answer.reason() != null) {
			// the PAP sends the explanation as an array of strings
			body.put(EXPLANATION_FIELD, List.of(answer.reason()));
		}
		byte[] bytes = JSONObjectUtils.toJSONString(body).getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add(CONTENT_TYPE, APPLICATION_JSON);
		exchange.sendResponseHeaders(OK, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private static Answer denyByDefault() {
		return new Answer(false, DEFAULT_DENY_REASON);
	}

	private record PolicyAtAction(String policyUid, String action) {
	}

	private record ActionRuleKey(String policyUid, String identity, String action) {
	}

	private record RuleKey(String policyUid, String identity) {
	}

	private record Answer(boolean permitted, String reason) {
	}

	private record EntityRule(String policyUid, String entityId, String identity) {
	}

	private record RelatedPartyRule(String policyUid, String role, String partyId, String identity) {

		RelatedPartyRule {
			Objects.requireNonNull(policyUid, "policyUid");
			Objects.requireNonNull(role, "role");
			Objects.requireNonNull(partyId, "partyId");
			Objects.requireNonNull(identity, "identity");
		}

		boolean matches(String requestedUid, String requestedIdentity, List<?> parties) {
			return policyUid.equals(requestedUid) && identity.equals(requestedIdentity)
					&& parties.stream().anyMatch(party -> role.equals(stringAt(party, ROLE_FIELD))
					&& partyId.equals(stringAt(party, PARTY_ID_FIELD)));
		}
	}
}
