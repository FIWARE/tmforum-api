package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.Environment;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.type.Argument;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.ListDetail;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Fails the startup on a removed access-policy key, on a refill bound below 1, on a value that does not convert, since
 * Micronaut binds any unknown boolean string as {@code false} and the default would win silently, and on an enabled
 * feature without the token settings, without exactly one PDP endpoint, or with a PDP path or timeout every call would
 * fail on, an index load timeout every load would fail on, or a cursor-memo ttl that stores nothing, and on a
 * resource-constraints IRI that is not absolute http(s), which the detector would never match, on a JWKS URI that is
 * not https outside loopback, and on a missing audience, both of which let a token of another relying party through,
 * and on a {@code jwks} service endpoint, which the absolute JWKS URI would silently override.
 * Warns about an enabled {@code total-count: upstream}, which leaks the size of the hidden set, and about the ignored
 * {@code pdp.matches-action}.
 */
@Slf4j
@Context
@Requires(property = AccessPolicyProperties.PREFIX)
public class AccessPolicyConfigurationGuard {

	private static final String TRUE = Boolean.TRUE.toString();
	private static final String FALSE = Boolean.FALSE.toString();

	private static final String JWKS_URI_KEY = AccessPolicyProperties.PREFIX + ".jwt.jwks-uri";
	private static final String ISSUER_KEY = AccessPolicyProperties.PREFIX + ".jwt.issuer";
	private static final String AUDIENCE_KEY = AccessPolicyProperties.PREFIX + ".jwt.audience";
	private static final String PDP_URL_KEY = AccessPolicyProperties.PREFIX + ".pdp.url";
	private static final String PDP_PATH_KEY = AccessPolicyProperties.PREFIX + ".pdp.path";
	private static final String PDP_TIMEOUT_KEY = AccessPolicyProperties.PREFIX + ".pdp.timeout";
	private static final String INDEX_LOAD_TIMEOUT_KEY = AccessPolicyProperties.PREFIX + ".index-load-timeout";
	private static final String CURSOR_MEMO_TTL_KEY = AccessPolicyProperties.PREFIX + ".cursor-memo.ttl";
	private static final String DECISION_TTL_KEY = AccessPolicyProperties.PREFIX + ".decision-ttl";
	private static final String TOTAL_COUNT_KEY = AccessPolicyProperties.PREFIX + ".total-count";
	private static final String UPSTREAM_TOTAL_LOG = TOTAL_COUNT_KEY + " is upstream: every enforced list reports the "
			+ "storage's unfiltered total and links to its last page, which tells any caller how many entities it "
			+ "may not see. Use exact or omit unless that count is not confidential.";
	private static final String MATCHES_ACTION_KEY = AccessPolicyProperties.PREFIX + ".pdp.matches-action";
	private static final String IGNORED_MATCHES_ACTION_LOG = MATCHES_ACTION_KEY + " is ignored: the use check sends the "
			+ "offering, so no rule is refused for its action. Remove it.";
	private static final String LEGACY_BINDINGS_KEY = AccessPolicyProperties.PREFIX + ".legacy-bindings";
	private static final String REQUEST_SCOPES_KEY = AccessPolicyProperties.PREFIX + ".pdp.request-scopes";
	private static final Set<String> ACTION_VALUES = Arrays.stream(PolicyAction.values()).map(PolicyAction::value)
			.collect(Collectors.toUnmodifiableSet());
	private static final String LEGACY_BINDINGS_LOG = LEGACY_BINDINGS_KEY + " is on (deprecated): a term's "
			+ "accessPolicy and an authorizationPolicy characteristic are still read as visibility policies. Move them "
			+ "into the entity's top-level accessPolicy and set it to false.";
	private static final String RESOURCE_CONSTRAINTS_PREFIX = AccessPolicyProperties.PREFIX + ".resource-constraints";
	private static final String PREFIXES_KEY = RESOURCE_CONSTRAINTS_PREFIX + ".prefixes";
	private static final List<String> IRI_LIST_KEYS = List.of(RESOURCE_CONSTRAINTS_PREFIX + ".subject-side-operands",
			RESOURCE_CONSTRAINTS_PREFIX + ".subject-side-namespaces",
			RESOURCE_CONSTRAINTS_PREFIX + ".trusted-remote-contexts");
	private static final String PDP_SERVICE_URL_KEY = PolicyDecisionPoint.SERVICE_PREFIX + ".url";
	private static final String PDP_SERVICE_URLS_KEY = PolicyDecisionPoint.SERVICE_PREFIX + ".urls";
	private static final String PDP_SERVICE_PATH_KEY = PolicyDecisionPoint.SERVICE_PREFIX + ".path";
	private static final String PDP_SERVICE_KEYS = PDP_SERVICE_URL_KEY + " / " + PDP_SERVICE_URLS_KEY;
	private static final List<String> JWKS_SERVICE_ENDPOINT_KEYS = List.of(HttpJwkSetProvider.SERVICE_PREFIX + ".url",
			HttpJwkSetProvider.SERVICE_PREFIX + ".urls", HttpJwkSetProvider.SERVICE_PREFIX + ".path");
	private static final String JWKS_SERVICE_ENDPOINT = "is ignored, the key set is fetched from the absolute "
			+ JWKS_URI_KEY + "; set the endpoint there";
	private static final String ROOT_PATH = "/";
	private static final String HTTPS_SCHEME = "https";
	private static final Set<String> HTTP_SCHEMES = Set.of("http", HTTPS_SCHEME);
	private static final String NO_AUDIENCE = "is required while enabled: without it any token the issuer minted for "
			+ "another service is accepted here";
	private static final String PLAIN_HTTP_JWKS = "must be https outside loopback: whoever can alter that network path "
			+ "can substitute the signing keys and mint any identity";
	private static final String LOOPBACK_JWKS_LOG = JWKS_URI_KEY + " {} is not https. That is only tolerated because "
			+ "the host is loopback; a deployed key set must be https.";
	private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

	private static final Map<String, Class<?>> TYPED_KEYS = Map.ofEntries(
			typedKey("enabled", Boolean.class),
			typedKey("mode", Mode.class),
			typedKey("default-decision", Decision.class),
			typedKey("default-decision-use", Decision.class),
			typedKey("total-count", TotalCount.class),
			typedKey("max-scan", Integer.class),
			typedKey("overfetch-factor", Integer.class),
			typedKey("max-window", Integer.class),
			typedKey("max-concurrent-lists", Integer.class),
			typedKey("max-concurrent-lists-per-subject", Integer.class),
			typedKey("max-container-scan", Integer.class),
			typedKey("max-contract-offerings", Integer.class),
			typedKey("max-references", Integer.class),
			Map.entry(DECISION_TTL_KEY, Duration.class),
			Map.entry(INDEX_LOAD_TIMEOUT_KEY, Duration.class),
			typedKey("fail-open", Boolean.class),
			typedKey("legacy-bindings", Boolean.class),
			Map.entry(PDP_TIMEOUT_KEY, Duration.class),
			typedKey("audit.enabled", Boolean.class),
			typedKey("audit.list-detail", ListDetail.class),
			typedKey("audit.queue-capacity", Integer.class),
			typedKey("cursor-memo.enabled", Boolean.class),
			Map.entry(CURSOR_MEMO_TTL_KEY, Duration.class));

	// a window below 1 would loop on empty pages or reach the backend as a negative limit, a capacity below 1 lists nothing
	private static final int MIN_POSITIVE = 1;
	private static final Set<String> POSITIVE_KEYS = Set.of(AccessPolicyProperties.PREFIX + ".max-scan",
			AccessPolicyProperties.PREFIX + ".overfetch-factor", AccessPolicyProperties.PREFIX + ".max-window",
			AccessPolicyProperties.PREFIX + ".max-concurrent-lists",
			AccessPolicyProperties.PREFIX + ".max-concurrent-lists-per-subject",
			AccessPolicyProperties.PREFIX + ".max-container-scan",
			AccessPolicyProperties.PREFIX + ".max-contract-offerings",
			AccessPolicyProperties.PREFIX + ".max-references",
			AccessPolicyProperties.PREFIX + ".audit.queue-capacity");

	private static final String PDP_DECIDES = "the PDP now decides it";
	private static final String NO_UPWARD_RULE = "no rule derives it any more";
	private static final String OWNER_HINT = "write the owner exemption in the policy over the forwarded entity's "
			+ "relatedParty, see doc/access-policies/POLICY_EXAMPLES.md";
	private static final String ANONYMOUS_HINT = "a request without a valid token goes to the PDP as anonymous";
	private static final String INFRASTRUCTURE_HINT = "an infrastructure caller presents a token the PAP permits, "
			+ "see doc/access-policies/ARCHITECTURE.md § Bypass";
	private static final String CATALOG_VISIBILITY_HINT = "a catalog's visibility follows its own accessPolicy only, "
			+ "never its offerings";

	// AP-09 moved every access decision to the PDP and AP-14 dropped the upward catalog rule, so a leftover key would
	// otherwise be dropped without notice
	private static final Map<String, String> REMOVED_KEYS = Map.ofEntries(
			removedKey("owner-exempt", PDP_DECIDES, OWNER_HINT),
			removedKey("anonymous-decision", PDP_DECIDES, ANONYMOUS_HINT),
			removedKey("bypass-unauthenticated", PDP_DECIDES, ANONYMOUS_HINT),
			removedKey("bypass-roles", PDP_DECIDES, INFRASTRUCTURE_HINT),
			removedKey("bypass-subjects", PDP_DECIDES, INFRASTRUCTURE_HINT),
			removedKey("derive-catalog-visibility", NO_UPWARD_RULE, CATALOG_VISIBILITY_HINT));

	public AccessPolicyConfigurationGuard(Environment environment) {
		REMOVED_KEYS.forEach((key, explanation) -> checkRemoved(environment, key, explanation));
		Optional<String> enabled = environment.getProperty(AccessPolicyProperties.ENABLED_PROPERTY, String.class);
		enabled.ifPresent(AccessPolicyConfigurationGuard::checkEnabled);
		TYPED_KEYS.forEach((key, type) -> environment.getProperty(key, String.class)
				.ifPresent(raw -> check(environment, key, raw, type)));
		checkResourceConstraints(environment);
		checkRequestScopes(environment);
		warnIgnoredMatchesAction(environment);
		if (enabled.filter(TRUE::equals).isPresent()) {
			checkJwt(environment);
			checkJwksService(environment);
			checkPdpEndpoint(environment);
			checkPdpPath(environment);
			checkPositive(environment, PDP_TIMEOUT_KEY);
			checkPositive(environment, INDEX_LOAD_TIMEOUT_KEY);
			checkPositive(environment, CURSOR_MEMO_TTL_KEY);
			// a ttl of zero would expire every entry at once, so every read would ask the PDP again
			checkPositive(environment, DECISION_TTL_KEY);
			warnUpstreamTotal(environment);
			warnLegacyBindings(environment);
		}
	}

	// an IRI that is not absolute never equals an expanded operand or context, so the entry would silently do nothing
	private static void checkResourceConstraints(Environment environment) {
		environment.getProperty(PREFIXES_KEY, Argument.mapOf(String.class, String.class))
				.ifPresent(prefixes -> prefixes.forEach((prefix, iri) -> checkIri(PREFIXES_KEY + "." + prefix, iri)));
		IRI_LIST_KEYS.forEach(key -> environment.getProperty(key, Argument.listOf(String.class))
				.ifPresent(iris -> iris.forEach(iri -> checkIri(key, iri))));
	}

	// a misspelt action is never looked up, so that action would silently go to the PDP without its scope
	private static void checkRequestScopes(Environment environment) {
		environment.getProperty(REQUEST_SCOPES_KEY, Argument.mapOf(String.class, String.class))
				.ifPresent(scopes -> scopes.keySet().stream().filter(action -> !ACTION_VALUES.contains(action))
						.findFirst().ifPresent(action -> {
							throw invalid(REQUEST_SCOPES_KEY + "." + action, action,
									"is not an action, must be one of " + ACTION_VALUES);
						}));
	}

	private static void checkIri(String key, String iri) {
		if (iri == null || !isAbsoluteHttpUri(iri)) {
			throw invalid(key, iri, "must be an absolute http(s) IRI");
		}
	}

	// nothing reads the key since the use check sends the offering; a warning, not a REMOVED_KEYS entry, keeps it booting
	private static void warnIgnoredMatchesAction(Environment environment) {
		if (environment.containsProperty(MATCHES_ACTION_KEY)) {
			log.warn(IGNORED_MATCHES_ACTION_LOG);
		}
	}

	private static void warnLegacyBindings(Environment environment) {
		if (environment.getProperty(LEGACY_BINDINGS_KEY, Boolean.class).orElse(AccessPolicyProperties.DEFAULT_LEGACY_BINDINGS)) {
			log.warn(LEGACY_BINDINGS_LOG);
		}
	}

	private static void warnUpstreamTotal(Environment environment) {
		if (environment.getProperty(TOTAL_COUNT_KEY, TotalCount.class).filter(TotalCount.UPSTREAM::equals)
				.isPresent()) {
			log.warn(UPSTREAM_TOTAL_LOG);
		}
	}

	// @Requires(value = "true") matches the raw string exactly, so a "TRUE" would bind as enabled while no gated bean exists
	private static void checkEnabled(String raw) {
		if (!TRUE.equals(raw) && !FALSE.equals(raw)) {
			throw invalid(AccessPolicyProperties.ENABLED_PROPERTY, raw, "must be lowercase true or false");
		}
	}

	// without a key set and an issuer, every token would degrade to anonymous and the feature would bite nobody
	private static void checkJwt(Environment environment) {
		String jwksUri = environment.getProperty(JWKS_URI_KEY, String.class).orElse("");
		if (!isAbsoluteHttpUri(jwksUri)) {
			throw invalid(JWKS_URI_KEY, jwksUri, "is required while enabled and must be an absolute http(s) URI");
		}
		String issuer = environment.getProperty(ISSUER_KEY, String.class).orElse("");
		if (issuer.isBlank()) {
			throw invalid(ISSUER_KEY, issuer, "is required while enabled");
		}
		String audience = environment.getProperty(AUDIENCE_KEY, String.class).orElse("");
		if (audience.isBlank()) {
			throw invalid(AUDIENCE_KEY, audience, NO_AUDIENCE);
		}
		checkJwksScheme(jwksUri);
	}

	// the client sends the absolute jwt.jwks-uri as it is, so a service endpoint would silently never be used
	private static void checkJwksService(Environment environment) {
		JWKS_SERVICE_ENDPOINT_KEYS.forEach(key -> environment.getProperty(key, Argument.listOf(String.class))
				.orElse(List.of()).stream().filter(raw -> !raw.isBlank()).findFirst().ifPresent(raw -> {
					throw invalid(key, raw, JWKS_SERVICE_ENDPOINT);
				}));
	}

	// an http key set can be substituted by anyone on the path, which forges any identity; loopback has no such path
	private static void checkJwksScheme(String jwksUri) {
		if (HTTPS_SCHEME.equalsIgnoreCase(URI.create(jwksUri).getScheme())) {
			return;
		}
		if (!isLoopback(URI.create(jwksUri).getHost())) {
			throw invalid(JWKS_URI_KEY, jwksUri, PLAIN_HTTP_JWKS);
		}
		log.warn(LOOPBACK_JWKS_LOG, jwksUri);
	}

	private static boolean isLoopback(String host) {
		return host != null && LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT));
	}

	// pdp.url is used as an absolute URI that bypasses the service, so setting both would silently ignore one of them
	private static void checkPdpEndpoint(Environment environment) {
		String url = environment.getProperty(PDP_URL_KEY, String.class).orElse("");
		boolean serviceUrlSet = checkServiceUrls(PDP_SERVICE_URL_KEY,
				environment.getProperty(PDP_SERVICE_URL_KEY, String.class).map(List::of).orElse(List.of()));
		boolean serviceUrlsSet = checkServiceUrls(PDP_SERVICE_URLS_KEY,
				environment.getProperty(PDP_SERVICE_URLS_KEY, Argument.listOf(String.class)).orElse(List.of()));
		boolean serviceConfigured = serviceUrlSet || serviceUrlsSet;
		if (url.isBlank() && !serviceConfigured) {
			throw invalid(PDP_URL_KEY, url, String.format("or %s is required while enabled", PDP_SERVICE_KEYS));
		}
		if (!url.isBlank() && serviceConfigured) {
			throw invalid(PDP_URL_KEY, url, String.format("and %s are mutually exclusive, set only one", PDP_SERVICE_KEYS));
		}
		if (!url.isBlank() && !isAbsoluteHttpUri(url)) {
			throw invalid(PDP_URL_KEY, url, "must be an absolute http(s) URI");
		}
	}

	// blank counts as unset, like pdp.url, since Helm charts default env values to empty strings
	private static boolean checkServiceUrls(String key, List<String> urls) {
		List<String> configured = urls.stream().filter(url -> !url.isBlank()).toList();
		configured.stream().filter(url -> !isAbsoluteHttpUri(url)).findFirst().ifPresent(url -> {
			throw invalid(key, url, "must be an absolute http(s) URI");
		});
		// the client resolves pdp.path past a service url's own path, so the PDP would answer 404 to every call
		configured.stream().filter(AccessPolicyConfigurationGuard::hasPath).findFirst().ifPresent(url -> {
			throw invalid(key, url, String.format("must not carry a path, set %s instead", PDP_SERVICE_PATH_KEY));
		});
		return !configured.isEmpty();
	}

	// the path is parsed only on the first call, so a malformed one would otherwise surface on every request
	private static void checkPdpPath(Environment environment) {
		environment.getProperty(PDP_PATH_KEY, String.class).ifPresent(path -> {
			if (!isRelativePath(path)) {
				throw invalid(PDP_PATH_KEY, path, "must be a path, e.g. " + AccessPolicyProperties.DEFAULT_PDP_PATH);
			}
		});
	}

	// a non-positive timeout fails every call or index load, which fail-open would turn into a silent permit-all; a
	// non-positive memo ttl would store nothing
	private static void checkPositive(Environment environment, String key) {
		environment.getProperty(key, String.class).ifPresent(raw -> {
			Duration timeout = environment.getConversionService().convert(raw, Duration.class).orElseThrow();
			if (timeout.isZero() || timeout.isNegative()) {
				throw invalid(key, raw, "must be positive while enabled");
			}
		});
	}

	private static boolean isRelativePath(String raw) {
		try {
			URI uri = new URI(raw);
			return !raw.isBlank() && uri.getScheme() == null && uri.getRawAuthority() == null;
		} catch (URISyntaxException e) {
			return false;
		}
	}

	private static boolean hasPath(String absoluteUri) {
		String path = URI.create(absoluteUri).getRawPath();
		return !path.isEmpty() && !ROOT_PATH.equals(path);
	}

	private static boolean isAbsoluteHttpUri(String raw) {
		try {
			URI uri = new URI(raw);
			return uri.isAbsolute() && uri.getHost() != null
					&& HTTP_SCHEMES.contains(uri.getScheme().toLowerCase(Locale.ROOT));
		} catch (URISyntaxException e) {
			return false;
		}
	}

	private static Map.Entry<String, Class<?>> typedKey(String suffix, Class<?> type) {
		return Map.entry(AccessPolicyProperties.PREFIX + "." + suffix, type);
	}

	private static Map.Entry<String, String> removedKey(String suffix, String reason, String hint) {
		return Map.entry(AccessPolicyProperties.PREFIX + "." + suffix, reason + "; " + hint);
	}

	// containsProperties also catches a list key set only through its indexed entries (bypass-roles[0])
	private static void checkRemoved(Environment environment, String key, String explanation) {
		if (environment.containsProperty(key) || environment.containsProperties(key)) {
			throw new ConfigurationException(String.format("%s: was removed, %s", key, explanation));
		}
	}

	private static void check(Environment environment, String key, String raw, Class<?> type) {
		if (type == Boolean.class) {
			// the conversion service maps every unknown string to false, so only the raw value tells a typo
			if (!TRUE.equalsIgnoreCase(raw) && !FALSE.equalsIgnoreCase(raw)) {
				throw invalid(key, raw, "is not a boolean, use true or false");
			}
			return;
		}
		Optional<?> converted;
		try {
			converted = environment.getConversionService().convert(raw, type);
		} catch (RuntimeException e) {
			converted = Optional.empty();
		}
		if (converted.isEmpty()) {
			throw invalid(key, raw, describe(type));
		}
		if (POSITIVE_KEYS.contains(key) && (Integer) converted.get() < MIN_POSITIVE) {
			throw invalid(key, raw, "must be at least " + MIN_POSITIVE);
		}
	}

	private static String describe(Class<?> type) {
		if (type == Duration.class) {
			return "is not a duration, a unit is mandatory (e.g. 60s)";
		}
		if (type.isEnum()) {
			return String.format("is not one of %s", Arrays.toString(type.getEnumConstants()));
		}
		return String.format("is not a valid %s", type.getSimpleName());
	}

	private static ConfigurationException invalid(String key, String raw, String reason) {
		return new ConfigurationException(String.format("%s: '%s' %s", key, raw, reason));
	}
}
