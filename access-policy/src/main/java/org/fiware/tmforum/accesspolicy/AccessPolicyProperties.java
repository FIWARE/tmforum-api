package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.ConfigurationProperties;
import lombok.Data;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Configuration of the policy-based access control, see doc/access-policies/ARCHITECTURE.md § Configuration.
 */
@ConfigurationProperties(AccessPolicyProperties.PREFIX)
@Data
public class AccessPolicyProperties {

	public static final String PREFIX = "access-policy";
	/**
	 * Key every bean of the feature (but {@link DirectProxyAddressListener}) is {@code @Requires}-gated on with value
	 * {@code true}. That gate compares the raw string exactly, so the guard accepts only lowercase {@code true} or
	 * {@code false} here.
	 */
	public static final String ENABLED_PROPERTY = PREFIX + ".enabled";

	public static final int DEFAULT_MAX_SCAN = 2000;
	public static final int DEFAULT_OVERFETCH_FACTOR = 4;
	public static final int DEFAULT_MAX_WINDOW = 1000;
	public static final int DEFAULT_MAX_CONCURRENT_LISTS = 32;
	public static final int DEFAULT_MAX_CONCURRENT_LISTS_PER_SUBJECT = 4;
	public static final int DEFAULT_MAX_CONTAINER_SCAN = 5000;
	public static final int DEFAULT_MAX_CONTRACT_OFFERINGS = 100;
	public static final int DEFAULT_MAX_REFERENCES = 1000;
	public static final Duration DEFAULT_INDEX_LOAD_TIMEOUT = Duration.ofSeconds(60);
	public static final Duration DEFAULT_DECISION_TTL = Duration.ofSeconds(60);
	public static final Duration DEFAULT_CURSOR_MEMO_TTL = DEFAULT_DECISION_TTL;
	public static final String DEFAULT_PDP_PATH = "/validate";
	public static final Duration DEFAULT_PDP_TIMEOUT = Duration.ofSeconds(2);
	public static final String DEFAULT_IDENTITY_CLAIM = "verifiableCredential.issuer";
	public static final int DEFAULT_AUDIT_QUEUE_CAPACITY = 10_000;
	public static final boolean DEFAULT_LEGACY_BINDINGS = true;
	public static final Map<String, String> DEFAULT_REQUEST_SCOPES = Map.of();
	// The only place the detector's DSP vocabulary is named (POLICY_EXAMPLES.md § Vocabulary): DspVocabularyGuardTest
	public static final String DEFAULT_VC_NAMESPACE = "https://w3id.org/fiware/dsc/vc#";
	public static final String DEFAULT_DSPACE_NAMESPACE = "https://w3id.org/dspace/2024/1/";
	public static final String DEFAULT_ODRL_CONTEXT = "http://www.w3.org/ns/odrl.jsonld";
	public static final String DEFAULT_DSPACE_CONTEXT = DEFAULT_DSPACE_NAMESPACE + "context.json";
	public static final Set<String> DEFAULT_SUBJECT_SIDE_OPERANDS = Set.of(
			DEFAULT_DSPACE_NAMESPACE + "membershipType",
			DEFAULT_DSPACE_NAMESPACE + "scope",
			ResourceConstraintDetector.ODRL_NAMESPACE + "spatial");
	public static final Set<String> DEFAULT_SUBJECT_SIDE_NAMESPACES = Set.of(DEFAULT_VC_NAMESPACE);
	public static final Map<String, String> DEFAULT_PREFIXES = Map.of(
			"vc", DEFAULT_VC_NAMESPACE,
			"dspace", DEFAULT_DSPACE_NAMESPACE,
			"odrl", ResourceConstraintDetector.ODRL_NAMESPACE);
	// Checked by hand: both bind their prefixes to the namespaces of DEFAULT_PREFIXES, set no @vocab and alias none of
	// the detector's resource keys. The ODRL context also binds bare ODRL terms, which the detector reads by their local
	// name. A new entry must be checked against the detector.
	public static final Set<String> DEFAULT_TRUSTED_REMOTE_CONTEXTS = Set.of(DEFAULT_ODRL_CONTEXT,
			DEFAULT_DSPACE_CONTEXT);

	/**
	 * Switches the whole feature. Off by default; while off, none of its beans exist.
	 */
	private boolean enabled = false;

	/**
	 * {@code observe} decides and audits but filters nothing, to measure a policy's impact before it bites.
	 */
	private Mode mode = Mode.ENFORCE;

	/**
	 * Decision for an entity no policy governs. {@code allow} keeps today's behaviour without any PDP call.
	 */
	private Decision defaultDecision = Decision.ALLOW;

	/**
	 * Decision at action {@code use} (order, quote) for an offering no policy governs; unset falls back to
	 * {@link #defaultDecision}. {@code deny} fails safe while orders gated by bindings no longer read are migrated.
	 */
	private Decision defaultDecisionUse;

	/**
	 * How {@code X-Total-Count} is computed. {@code exact} degrades to {@code omit} past {@link #maxScan}.
	 */
	private TotalCount totalCount = TotalCount.EXACT;

	/**
	 * Maximum number of entities one list request reads from storage, to refill a page or compute an exact total, and
	 * so of the renders and PDP calls it makes. A refill that runs out of it fails rather than return a truncated page,
	 * whatever the client's limit. Whether a request fails tells whether its whole match set, hidden entities
	 * included, exceeds it: a lower value sharpens that count oracle.
	 */
	private int maxScan = DEFAULT_MAX_SCAN;

	/**
	 * Multiple of the page size read per storage call when refilling a filtered page.
	 */
	private int overfetchFactor = DEFAULT_OVERFETCH_FACTOR;

	/**
	 * Largest window one storage call may request, so it stays within the backend's page cap. Never applied below the
	 * client's {@code limit}.
	 */
	private int maxWindow = DEFAULT_MAX_WINDOW;

	/**
	 * Decided lists in flight across all requests, so total list work is about this times {@code max-scan}. In
	 * {@code enforce} a list beyond it answers {@code 503} at once rather than queue; {@code observe} returns it undecided.
	 */
	private int maxConcurrentLists = DEFAULT_MAX_CONCURRENT_LISTS;

	/**
	 * Decided lists in flight per identity, anonymous callers per client address, so a single caller cannot take every
	 * slot of {@code max-concurrent-lists}.
	 */
	private int maxConcurrentListsPerSubject = DEFAULT_MAX_CONCURRENT_LISTS_PER_SUBJECT;

	/**
	 * Most catalogs and categories, together, read to find the containers that list an entity. Past it, every
	 * contained entity fails closed.
	 */
	private int maxContainerScan = DEFAULT_MAX_CONTAINER_SCAN;

	/**
	 * Most distinct offerings one order or quote write may reference, each a storage read and a PDP call; past it the
	 * write answers {@code 400}.
	 */
	private int maxContractOfferings = DEFAULT_MAX_CONTRACT_OFFERINGS;

	/**
	 * Most ids the reference checks of one request may name, summed over its reference lists (distinct within each),
	 * each governed one a storage read and possibly a PDP call; past it the write answers {@code 400} before the
	 * lookup that passes it, so the answer depends on the body alone.
	 */
	private int maxReferences = DEFAULT_MAX_REFERENCES;

	/**
	 * NGSI-LD types a third-party {@link PolicyCarrier} governs, besides {@link GovernedEntityTypes#ALL}. Every module of
	 * the deployment must list them, so one without that carrier still drops references to them.
	 */
	private List<String> additionalGovernedTypes = List.of();

	/**
	 * How long one load of the container index may take, its scan and one read by id per container included. Past it
	 * the load fails like a failed scan, so raise it with {@code max-container-scan} or on a slow broker.
	 */
	private Duration indexLoadTimeout = DEFAULT_INDEX_LOAD_TIMEOUT;

	/**
	 * How long a PDP decision is cached. A unit is mandatory.
	 */
	private Duration decisionTtl = DEFAULT_DECISION_TTL;

	/**
	 * Whether an unreachable PDP allows. Off by default: it denies, so a governed list answers an empty page, or
	 * {@code 400} once it has scanned {@code max-scan} entities.
	 */
	private boolean failOpen = false;

	/**
	 * Deprecated: whether the legacy bindings (a term's {@code accessPolicy}, an {@code authorizationPolicy}
	 * characteristic) are still read as visibility policies. Read per call, so cached compositions do not depend on it.
	 */
	private boolean legacyBindings = DEFAULT_LEGACY_BINDINGS;

	private Pdp pdp = new Pdp();

	private Jwt jwt = new Jwt();

	private Audit audit = new Audit();

	private CursorMemoSettings cursorMemo = new CursorMemoSettings();

	private ResourceConstraints resourceConstraints = new ResourceConstraints();

	/** {@link GovernedEntityTypes#ALL} plus {@code additional-governed-types}. */
	public Set<String> governedTypes() {
		Stream<String> additional = additionalGovernedTypes == null ? Stream.empty()
				: additionalGovernedTypes.stream().filter(Objects::nonNull).map(String::trim)
						.filter(type -> !type.isEmpty());
		return Stream.concat(GovernedEntityTypes.ALL.stream(), additional).collect(Collectors.toUnmodifiableSet());
	}

	/**
	 * Whether decisions are enforced or only observed.
	 */
	public enum Mode {
		ENFORCE, OBSERVE
	}

	/** The default decision at {@code action}: {@link #defaultDecisionUse} for {@code use} when set. */
	public Decision defaultDecisionFor(PolicyAction action) {
		return action == PolicyAction.USE && defaultDecisionUse != null ? defaultDecisionUse : defaultDecision;
	}

	/**
	 * Outcome of an access decision.
	 */
	public enum Decision {
		ALLOW, DENY
	}

	/**
	 * Which per-entity records a list writes besides its summary.
	 */
	public enum ListDetail {
		SUMMARY, DENIED, ALL
	}

	/**
	 * Strategy for the total count of a filtered collection.
	 */
	public enum TotalCount {
		EXACT, OMIT, UPSTREAM
	}

	/**
	 * Endpoint of the external policy decision point.
	 */
	@ConfigurationProperties("pdp")
	@Data
	public static class Pdp {

		/**
		 * Base URL of the PDP. No default.
		 */
		private String url;

		/**
		 * Path of the decision endpoint below {@link #url}.
		 */
		private String path = DEFAULT_PDP_PATH;

		/**
		 * Timeout of a single decision request.
		 */
		private Duration timeout = DEFAULT_PDP_TIMEOUT;

		/**
		 * The {@code scope} sent with a request, per action ({@code read}, {@code use}), for a PAP whose rules are keyed
		 * on it; an action without an entry is sent without scope. Read per call.
		 */
		private Map<String, String> requestScopes = DEFAULT_REQUEST_SCOPES;

		/**
		 * Whether the PDP answers a request with action {@code a} only from rules whose action is {@code a} or broader.
		 * Set false for a PDP that ignores action: the {@code use} check then refuses a policy any of whose rules,
		 * {@code read} rules included, may constrain the caller-written order or quote.
		 */
		private boolean matchesAction = true;
	}

	/**
	 * Validation of the caller's bearer token.
	 */
	@ConfigurationProperties("jwt")
	@Data
	public static class Jwt {

		/**
		 * Where the token's signing keys are published. No default.
		 */
		private String jwksUri;

		/**
		 * Expected {@code iss} of the token. No default.
		 */
		private String issuer;

		/**
		 * Expected {@code aud} of the token. Required while the feature is enabled: without it any token the issuer
		 * minted for another relying party would be accepted here.
		 */
		private String audience;

		/**
		 * Claim path identifying the subject.
		 */
		private String identityClaim = DEFAULT_IDENTITY_CLAIM;
	}

	/**
	 * Audit log of decisions.
	 */
	@ConfigurationProperties("audit")
	@Data
	public static class Audit {

		/**
		 * Whether each decision is written to the audit log.
		 */
		private boolean enabled = false;

		/**
		 * Per-entity records of a list besides its one summary: none, the denials, or every decision.
		 */
		private ListDetail listDetail = ListDetail.SUMMARY;

		/**
		 * Records waiting for the sink; past it a record is dropped and counted, never waited for. Read at startup.
		 */
		private int queueCapacity = DEFAULT_AUDIT_QUEUE_CAPACITY;
	}

	/**
	 * Memo of where the next filtered page of a sequential walk begins in storage, see {@link CursorMemo}.
	 */
	@ConfigurationProperties("cursor-memo")
	@Data
	public static class CursorMemoSettings {

		/**
		 * Whether an enforced list resumes from a memo entry. Read per call.
		 */
		private boolean enabled = true;

		/**
		 * Longest age of a memoised prefix, counted from the scan from offset 0 it rests on; never beyond
		 * {@code decision-ttl}. A unit is mandatory.
		 */
		private Duration ttl = DEFAULT_CURSOR_MEMO_TTL;
	}

	/**
	 * The vocabulary {@link ResourceConstraintDetector} reads policies with, to tell whether a decision may be shared
	 * across resources. Read at startup; a configured value replaces its default whole.
	 */
	@ConfigurationProperties("resource-constraints")
	@Data
	public static class ResourceConstraints {

		/**
		 * Left-operand IRIs that constrain only the caller. Too broad an entry shares one resource's verdict with another.
		 */
		private Set<String> subjectSideOperands = DEFAULT_SUBJECT_SIDE_OPERANDS;

		/**
		 * Namespaces whose every IRI, the namespace itself excluded, is a subject-side left operand.
		 */
		private Set<String> subjectSideNamespaces = DEFAULT_SUBJECT_SIDE_NAMESPACES;

		/**
		 * Prefixes a compact IRI expands with unless the policy's own context binds them. A configured map replaces the
		 * defaults, so keep {@code odrl} and {@code vc} in it; an action under a dropped prefix may name any action.
		 */
		private Map<String, String> prefixes = DEFAULT_PREFIXES;

		/**
		 * Remote contexts read as harmless, never fetched. Any other remote context makes a policy opaque. An entry must
		 * set no {@code @vocab} and alias no ODRL resource key ({@code target}, {@code inheritFrom}, ...).
		 */
		private Set<String> trustedRemoteContexts = DEFAULT_TRUSTED_REMOTE_CONTEXTS;
	}
}
