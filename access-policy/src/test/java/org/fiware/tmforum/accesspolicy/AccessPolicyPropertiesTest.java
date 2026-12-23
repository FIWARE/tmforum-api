package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.convert.ConversionService;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.ListDetail;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the binding of the access-policy configuration, since a silently dropped value would weaken the access
 * control without notice.
 */
class AccessPolicyPropertiesTest {

	static final String VALID_PDP_URL = "http://odrl-pap.example.org:8080";

	private static final String PDP_SERVICE_URL_KEY = "micronaut.http.services.pdp.url";
	private static final String PDP_SERVICE_URLS_KEY = "micronaut.http.services.pdp.urls";
	private static final String JWKS_SERVICE_URL_KEY = "micronaut.http.services.jwks.url";
	private static final String JWKS_SERVICE_URLS_KEY = "micronaut.http.services.jwks.urls";
	private static final String JWKS_SERVICE_PATH_KEY = "micronaut.http.services.jwks.path";

	private static String key(String suffix) {
		return AccessPolicyProperties.PREFIX + "." + suffix;
	}

	private static final String CLAIMS_NAMESPACE = "https://example.org/claims#";
	private static final String CLAIMS_TIER = CLAIMS_NAMESPACE + "tier";

	private static Stream<Arguments> defaults() {
		return Stream.of(
				Arguments.of("enabled", (Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isEnabled,
						false),
				Arguments.of("mode", (Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMode,
						Mode.ENFORCE),
				Arguments.of("default-decision",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDefaultDecision,
						Decision.ALLOW),
				Arguments.of("default-decision-use",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDefaultDecisionUse, null),
				Arguments.of("total-count",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getTotalCount,
						TotalCount.EXACT),
				Arguments.of("max-scan", (Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxScan,
						2000),
				Arguments.of("overfetch-factor",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getOverfetchFactor, 4),
				Arguments.of("max-window",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxWindow, 1000),
				Arguments.of("max-concurrent-lists",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxConcurrentLists, 32),
				Arguments.of("max-concurrent-lists-per-subject", (Function<AccessPolicyProperties, Object>)
						AccessPolicyProperties::getMaxConcurrentListsPerSubject, 4),
				Arguments.of("max-container-scan",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxContainerScan, 5000),
				Arguments.of("max-references",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxReferences, 1000),
				Arguments.of("index-load-timeout",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getIndexLoadTimeout,
						Duration.ofSeconds(60)),
				Arguments.of("decision-ttl",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDecisionTtl,
						Duration.ofSeconds(60)),
				Arguments.of("fail-open",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isFailOpen, false),
				Arguments.of("legacy-bindings",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isLegacyBindings, true),
				Arguments.of("pdp.url",
						(Function<AccessPolicyProperties, Object>) p -> p.getPdp().getUrl(), null),
				Arguments.of("pdp.path",
						(Function<AccessPolicyProperties, Object>) p -> p.getPdp().getPath(), "/validate"),
				Arguments.of("pdp.timeout",
						(Function<AccessPolicyProperties, Object>) p -> p.getPdp().getTimeout(),
						Duration.ofSeconds(2)),
				Arguments.of("jwt.jwks-uri",
						(Function<AccessPolicyProperties, Object>) p -> p.getJwt().getJwksUri(), null),
				Arguments.of("jwt.issuer",
						(Function<AccessPolicyProperties, Object>) p -> p.getJwt().getIssuer(), null),
				Arguments.of("jwt.audience",
						(Function<AccessPolicyProperties, Object>) p -> p.getJwt().getAudience(), null),
				Arguments.of("jwt.identity-claim",
						(Function<AccessPolicyProperties, Object>) p -> p.getJwt().getIdentityClaim(),
						"verifiableCredential.issuer"),
				Arguments.of("audit.enabled",
						(Function<AccessPolicyProperties, Object>) p -> p.getAudit().isEnabled(), false),
				Arguments.of("cursor-memo.enabled",
						(Function<AccessPolicyProperties, Object>) p -> p.getCursorMemo().isEnabled(), true),
				Arguments.of("cursor-memo.ttl",
						(Function<AccessPolicyProperties, Object>) p -> p.getCursorMemo().getTtl(),
						Duration.ofSeconds(60)),
				Arguments.of("resource-constraints.subject-side-operands",
						(Function<AccessPolicyProperties, Object>) p -> p.getResourceConstraints()
								.getSubjectSideOperands(), AccessPolicyProperties.DEFAULT_SUBJECT_SIDE_OPERANDS),
				Arguments.of("resource-constraints.subject-side-namespaces",
						(Function<AccessPolicyProperties, Object>) p -> p.getResourceConstraints()
								.getSubjectSideNamespaces(), AccessPolicyProperties.DEFAULT_SUBJECT_SIDE_NAMESPACES),
				Arguments.of("resource-constraints.prefixes",
						(Function<AccessPolicyProperties, Object>) p -> p.getResourceConstraints().getPrefixes(),
						AccessPolicyProperties.DEFAULT_PREFIXES),
				Arguments.of("resource-constraints.trusted-remote-contexts",
						(Function<AccessPolicyProperties, Object>) p -> p.getResourceConstraints()
								.getTrustedRemoteContexts(), AccessPolicyProperties.DEFAULT_TRUSTED_REMOTE_CONTEXTS));
	}

	@DisplayName("The defaults are applied if nothing is configured.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("defaults")
	void defaultsAreApplied(String property, Function<AccessPolicyProperties, Object> getter, Object expected) {
		try (ApplicationContext context = ApplicationContext.run()) {
			assertEquals(expected, getter.apply(context.getBean(AccessPolicyProperties.class)),
					String.format("%s should default to %s.", property, expected));
		}
	}

	@DisplayName("Without any access-policy key, neither the guard, the PDP client nor the decision cache exists.")
	@ParameterizedTest(name = "{0}")
	@ValueSource(classes = {AccessPolicyConfigurationGuard.class, PolicyDecisionPoint.class, DecisionCache.class,
			CursorMemo.class})
	void featureBeansAreAbsentWhenUnconfigured(Class<?> bean) {
		try (ApplicationContext context = ApplicationContext.run()) {
			assertFalse(context.containsBean(bean), "Without configuration, the module must not create any bean.");
		}
	}

	private static Stream<Arguments> validValues() {
		return Stream.of(
				Arguments.of("mode", "observe",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMode, Mode.OBSERVE),
				Arguments.of("default-decision", "deny",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDefaultDecision,
						Decision.DENY),
				Arguments.of("default-decision", "DENY",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDefaultDecision,
						Decision.DENY),
				Arguments.of("total-count", "omit",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getTotalCount,
						TotalCount.OMIT),
				Arguments.of("total-count", "upstream",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getTotalCount,
						TotalCount.UPSTREAM),
				Arguments.of("max-scan", "500",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxScan, 500),
				Arguments.of("overfetch-factor", "1",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getOverfetchFactor, 1),
				Arguments.of("max-window", "5000",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxWindow, 5000),
				Arguments.of("max-concurrent-lists", "4",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxConcurrentLists, 4),
				Arguments.of("max-concurrent-lists-per-subject", "2", (Function<AccessPolicyProperties, Object>)
						AccessPolicyProperties::getMaxConcurrentListsPerSubject, 2),
				Arguments.of("max-container-scan", "50",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxContainerScan, 50),
				Arguments.of("max-references", "20",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getMaxReferences, 20),
				Arguments.of("index-load-timeout", "3m",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getIndexLoadTimeout,
						Duration.ofMinutes(3)),
				Arguments.of("decision-ttl", "30s",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDecisionTtl,
						Duration.ofSeconds(30)),
				Arguments.of("decision-ttl", "5m",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDecisionTtl,
						Duration.ofMinutes(5)),
				Arguments.of("decision-ttl", "PT1M",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDecisionTtl,
						Duration.ofMinutes(1)),
				Arguments.of("pdp.timeout", "500ms",
						(Function<AccessPolicyProperties, Object>) p -> p.getPdp().getTimeout(),
						Duration.ofMillis(500)),
				Arguments.of("fail-open", "TRUE",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isFailOpen, true),
				Arguments.of("fail-open", "false",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isFailOpen, false),
				Arguments.of("legacy-bindings", "false",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isLegacyBindings, false),
				Arguments.of("default-decision-use", "deny",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::getDefaultDecisionUse,
						Decision.DENY),
				Arguments.of("pdp.request-scopes.use", "contract.negotiation",
						(Function<AccessPolicyProperties, Object>) p -> p.getPdp().getRequestScopes(),
						Map.of("use", "contract.negotiation")),
				Arguments.of("legacy-bindings", "TRUE",
						(Function<AccessPolicyProperties, Object>) AccessPolicyProperties::isLegacyBindings, true),
				Arguments.of("audit.enabled", "true",
						(Function<AccessPolicyProperties, Object>) p -> p.getAudit().isEnabled(), true),
				Arguments.of("audit.list-detail", "denied",
						(Function<AccessPolicyProperties, Object>) p -> p.getAudit().getListDetail(), ListDetail.DENIED),
				Arguments.of("audit.list-detail", "ALL",
						(Function<AccessPolicyProperties, Object>) p -> p.getAudit().getListDetail(), ListDetail.ALL),
				Arguments.of("audit.queue-capacity", "1",
						(Function<AccessPolicyProperties, Object>) p -> p.getAudit().getQueueCapacity(), 1),
				Arguments.of("cursor-memo.enabled", "false",
						(Function<AccessPolicyProperties, Object>) p -> p.getCursorMemo().isEnabled(), false),
				Arguments.of("cursor-memo.ttl", "30s",
						(Function<AccessPolicyProperties, Object>) p -> p.getCursorMemo().getTtl(),
						Duration.ofSeconds(30)),
				Arguments.of("pdp.url", "http://odrl-pap:8080",
						(Function<AccessPolicyProperties, Object>) p -> p.getPdp().getUrl(), "http://odrl-pap:8080"),
				Arguments.of("resource-constraints.subject-side-operands", CLAIMS_TIER,
						(Function<AccessPolicyProperties, Object>) p -> p.getResourceConstraints()
								.getSubjectSideOperands(), Set.of(CLAIMS_TIER)),
				Arguments.of("resource-constraints.prefixes.claims", CLAIMS_NAMESPACE,
						(Function<AccessPolicyProperties, Object>) p -> p.getResourceConstraints().getPrefixes(),
						Map.of("claims", CLAIMS_NAMESPACE)));
	}

	@DisplayName("Valid values are bound.")
	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("validValues")
	void validValuesAreBound(String property, String value, Function<AccessPolicyProperties, Object> getter,
			Object expected) {
		try (ApplicationContext context = ApplicationContext.run(Map.of(key(property), value))) {
			assertEquals(expected, getter.apply(context.getBean(AccessPolicyProperties.class)),
					String.format("%s: '%s' should bind to %s.", property, value, expected));
		}
	}

	@DisplayName("Micronaut converts any unknown string to false instead of failing, which is why the guard checks booleans on the raw value.")
	@ParameterizedTest
	@ValueSource(strings = {"ture", "1", "enabled"})
	void conversionServiceTurnsUnknownBooleansIntoFalse(String value) {
		assertEquals(Optional.of(Boolean.FALSE), ConversionService.SHARED.convert(value, Boolean.class),
				"If this changes, the raw boolean check of the guard may no longer be needed.");
	}

	private static Stream<Arguments> invalidValues() {
		Stream<Arguments> belowOne = Stream.of("max-scan", "overfetch-factor", "max-window", "max-concurrent-lists",
				"max-concurrent-lists-per-subject", "max-references", "audit.queue-capacity")
				.flatMap(property -> Stream.of("0", "-1")
						.map(value -> Arguments.of(Map.of(key(property), value), property)));
		return Stream.concat(belowOne, Stream.of(
				Arguments.of(Map.of(key("mode"), "audit"), "mode"),
				Arguments.of(Map.of(key("default-decision"), "permit"), "default-decision"),
				Arguments.of(Map.of(key("default-decision-use"), "permit"), "default-decision-use"),
				Arguments.of(Map.of(key("total-count"), "approximate"), "total-count"),
				Arguments.of(Map.of(key("decision-ttl"), "60"), "decision-ttl"),
				Arguments.of(Map.of(key("pdp.timeout"), "2"), "pdp.timeout"),
				Arguments.of(Map.of(key("index-load-timeout"), "60"), "index-load-timeout"),
				Arguments.of(Map.of(key("decision-ttl"), 60), "decision-ttl"),
				Arguments.of(Map.of(key("pdp.timeout"), 2), "pdp.timeout"),
				Arguments.of(Map.of(key("fail-open"), 1), "fail-open"),
				Arguments.of(Map.of(key("max-scan"), "many"), "max-scan"),
				Arguments.of(Map.of(key("fail-open"), "ture"), "fail-open"),
				Arguments.of(Map.of(key("legacy-bindings"), "ture"), "legacy-bindings"),
				Arguments.of(Map.of(key("legacy-bindings"), 1), "legacy-bindings"),
				Arguments.of(Map.of(key("audit.enabled"), "yes"), "audit.enabled"),
				Arguments.of(Map.of(key("audit.queue-capacity"), "many"), "audit.queue-capacity"),
				Arguments.of(Map.of(key("max-window"), "many"), "max-window"),
				Arguments.of(Map.of(key("max-concurrent-lists"), "many"), "max-concurrent-lists"),
				Arguments.of(Map.of(key("max-concurrent-lists-per-subject"), "many"),
						"max-concurrent-lists-per-subject"),
				Arguments.of(Map.of(key("max-container-scan"), "many"), "max-container-scan"),
				Arguments.of(Map.of(key("max-references"), "many"), "max-references"),
				Arguments.of(Map.of(key("cursor-memo.enabled"), "yes"), "cursor-memo.enabled"),
				Arguments.of(Map.of(key("cursor-memo.ttl"), "60"), "cursor-memo.ttl"),
				Arguments.of(Map.of(key("enabled"), "false", key("decision-ttl"), "60"), "decision-ttl"),
				Arguments.of(Map.of(key("resource-constraints.prefixes.claims"), "claims#"),
						"resource-constraints.prefixes.claims"),
				Arguments.of(Map.of(key("resource-constraints.prefixes.claims"), "urn:example:claims#"),
						"resource-constraints.prefixes.claims"),
				Arguments.of(Map.of(key("resource-constraints.subject-side-operands"), "vc:country"),
						"resource-constraints.subject-side-operands"),
				Arguments.of(Map.of(key("resource-constraints.subject-side-namespaces"),
						List.of(CLAIMS_NAMESPACE, "claims#")), "resource-constraints.subject-side-namespaces"),
				Arguments.of(Map.of(key("resource-constraints.trusted-remote-contexts"), "/context.jsonld"),
						"resource-constraints.trusted-remote-contexts"),
				Arguments.of(Map.of(key("pdp.request-scopes.reed"), "catalog"), "pdp.request-scopes.reed"),
				Arguments.of(Map.of(key("pdp.request-scopes.negotiate"), "contract.negotiation"),
						"pdp.request-scopes.negotiate")));
	}

	@DisplayName("A value that does not convert, or a refill bound below 1, fails the startup instead of falling back to the default.")
	@ParameterizedTest(name = "{1}: {0}")
	@MethodSource("invalidValues")
	void invalidValuesFailStartup(Map<String, Object> configuration, String property) {
		assertGuardRejects(configuration, key(property));
	}

	@DisplayName("An unknown list detail fails the startup and lists the accepted values.")
	@Test
	void invalidListDetailNamesTheAcceptedValues() {
		Throwable thrown = assertThrows(Throwable.class, () -> {
			try (ApplicationContext context = withCaches(Map.of(key("audit.list-detail"), "denials"))) {
				context.getBean(AccessPolicyProperties.class);
			}
		}, "An unknown list detail must fail the startup.");
		assertTrue(guardRejected(thrown, key("audit.list-detail"), Arrays.toString(ListDetail.values())),
				String.format("The guard should name the accepted list details, but the failure was: %s", thrown));
	}

	private static void assertGuardRejects(Map<String, Object> configuration, String rejectedKey) {
		Throwable thrown = assertThrows(Throwable.class, () -> {
			try (ApplicationContext context = withCaches(configuration)) {
				context.getBean(AccessPolicyProperties.class);
			}
		}, String.format("An invalid %s must fail the startup.", rejectedKey));
		assertTrue(guardRejected(thrown, rejectedKey),
				String.format("The guard should reject %s, but the failure was: %s", rejectedKey, thrown));
	}

	private static final String PDP_DECIDES = "was removed, the PDP now decides it";
	private static final String NO_UPWARD_RULE = "was removed, no rule derives it any more; a catalog's visibility "
			+ "follows its own accessPolicy only";

	private record RemovedKey(String suffix, Object value, String reason) {
	}

	private static Stream<Arguments> removedKeys() {
		List<RemovedKey> removed = List.of(
				new RemovedKey("owner-exempt", "true", PDP_DECIDES),
				new RemovedKey("anonymous-decision", "allow", PDP_DECIDES),
				new RemovedKey("bypass-unauthenticated", "true", PDP_DECIDES),
				new RemovedKey("bypass-roles", List.of("admin"), PDP_DECIDES),
				new RemovedKey("bypass-subjects", List.of("did:web:connector.example.org"), PDP_DECIDES),
				new RemovedKey("derive-catalog-visibility", "true", NO_UPWARD_RULE),
				new RemovedKey("derive-catalog-visibility", "false", NO_UPWARD_RULE));
		return removed.stream().flatMap(entry -> {
			Map<String, Object> disabled = new HashMap<>(Map.of(key("enabled"), "false"));
			Map<String, Object> enabled = enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL));
			return Stream.of(disabled, enabled).map(configuration -> {
				configuration.put(key(entry.suffix()), entry.value());
				return Arguments.of(entry.suffix(), entry.value(), configuration.get(key("enabled")), entry.reason(),
						configuration);
			});
		});
	}

	@DisplayName("A removed key fails the startup and names its own reason, whatever its value and whether enabled "
			+ "or not.")
	@ParameterizedTest(name = "{0}: {1}, enabled {2}")
	@MethodSource("removedKeys")
	void removedKeysFailStartup(String property, Object value, Object enabled, String reason,
			Map<String, Object> configuration) {
		Throwable thrown = assertThrows(Throwable.class, () -> {
			try (ApplicationContext context = withCaches(configuration)) {
				context.getBean(AccessPolicyProperties.class);
			}
		}, String.format("A removed %s must fail the startup.", property));
		assertTrue(guardRejected(thrown, key(property), reason),
				String.format("The guard should reject %s with \"%s\", but the failure was: %s", property, reason,
						thrown));
	}

	static final String VALID_AUDIENCE = "tmforum-api";
	private static final String VALID_JWKS_URI = "https://keycloak.example.org/realms/test/protocol/openid-connect/certs";
	private static final String VALID_ISSUER = "https://keycloak.example.org/realms/test";

	private static Stream<Arguments> incompleteJwtSettings() {
		return Stream.of(
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.issuer"), VALID_ISSUER), "jwt.jwks-uri"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "/certs",
						key("jwt.issuer"), VALID_ISSUER), "jwt.jwks-uri"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "keycloak:8080/certs",
						key("jwt.issuer"), VALID_ISSUER), "jwt.jwks-uri"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "file:///etc/jwks.json",
						key("jwt.issuer"), VALID_ISSUER), "jwt.jwks-uri"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "https://in valid",
						key("jwt.issuer"), VALID_ISSUER), "jwt.jwks-uri"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI), "jwt.issuer"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI,
						key("jwt.issuer"), " "), "jwt.issuer"),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI,
						key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), " "), "jwt.audience"),
				// without an audience a token the issuer minted for another relying party would be accepted here
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI,
						key("jwt.issuer"), VALID_ISSUER), "jwt.audience"),
				// a key set anyone on the path can substitute forges any identity
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "http://keycloak:8080/certs",
						key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), VALID_AUDIENCE), "jwt.jwks-uri"));
	}

	@DisplayName("An enabled access control without a JWKS URI, an issuer or an audience, or with a plain-http key "
			+ "set outside loopback, fails the startup.")
	@ParameterizedTest(name = "{1}: {0}")
	@MethodSource("incompleteJwtSettings")
	void incompleteJwtSettingsFailStartup(Map<String, Object> configuration, String property) {
		invalidValuesFailStartup(configuration, property);
	}

	private static Stream<Arguments> acceptedJwtSettings() {
		return Stream.of(
				Arguments.of(Map.of(key("enabled"), "false")),
				Arguments.of(Map.of(key("enabled"), "false", JWKS_SERVICE_URL_KEY, VALID_JWKS_URI)),
				Arguments.of(Map.of(key("mode"), "observe")),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI,
						key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), VALID_AUDIENCE,
						key("pdp.url"), VALID_PDP_URL)),
				// http is tolerated on loopback, where no one can sit between this service and the key set
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "http://localhost:8080/certs",
						key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), VALID_AUDIENCE,
						key("pdp.url"), VALID_PDP_URL)),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), "http://127.0.0.1:8080/certs",
						key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), VALID_AUDIENCE,
						key("pdp.url"), VALID_PDP_URL)));
	}

	@DisplayName("A disabled access control needs no token settings, an enabled one starts with both set.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("acceptedJwtSettings")
	void acceptedJwtSettingsStart(Map<String, Object> configuration) {
		try (ApplicationContext context = withCaches(configuration)) {
			assertTrue(context.containsBean(AccessPolicyConfigurationGuard.class),
					"The guard should exist and accept the configuration.");
		}
	}

	private static Map<String, Object> enabledWith(Map<String, Object> pdpEndpoint) {
		Map<String, Object> configuration = new HashMap<>(pdpEndpoint);
		configuration.putAll(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI,
				key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), VALID_AUDIENCE));
		return configuration;
	}

	private static Stream<Arguments> invalidPdpEndpoints() {
		return Stream.of(
				Arguments.of("neither", enabledWith(Map.of()), key("pdp.url")),
				Arguments.of("blank url", enabledWith(Map.of(key("pdp.url"), " ")), key("pdp.url")),
				Arguments.of("relative url", enabledWith(Map.of(key("pdp.url"), "/validate")), key("pdp.url")),
				Arguments.of("url without scheme", enabledWith(Map.of(key("pdp.url"), "odrl-pap:8080")), key("pdp.url")),
				Arguments.of("both, service url", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						PDP_SERVICE_URL_KEY, VALID_PDP_URL)), key("pdp.url")),
				Arguments.of("both, service urls", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						PDP_SERVICE_URLS_KEY, List.of(VALID_PDP_URL))), key("pdp.url")),
				Arguments.of("blank service url", enabledWith(Map.of(PDP_SERVICE_URL_KEY, "")), key("pdp.url")),
				Arguments.of("blank service url, blank url", enabledWith(Map.of(key("pdp.url"), "",
						PDP_SERVICE_URL_KEY, " ")), key("pdp.url")),
				Arguments.of("blank service urls", enabledWith(Map.of(PDP_SERVICE_URLS_KEY, List.of(" "))),
						key("pdp.url")),
				Arguments.of("relative service url", enabledWith(Map.of(PDP_SERVICE_URL_KEY, "/validate")),
						PDP_SERVICE_URL_KEY),
				Arguments.of("service urls without scheme", enabledWith(Map.of(PDP_SERVICE_URLS_KEY,
						List.of(VALID_PDP_URL, "odrl-pap:8080"))), PDP_SERVICE_URLS_KEY),
				Arguments.of("service url with base path", enabledWith(Map.of(PDP_SERVICE_URL_KEY,
						VALID_PDP_URL + "/base")), PDP_SERVICE_URL_KEY),
				Arguments.of("service urls with base path", enabledWith(Map.of(PDP_SERVICE_URLS_KEY,
						List.of(VALID_PDP_URL, VALID_PDP_URL + "/base"))), PDP_SERVICE_URLS_KEY),
				Arguments.of("invalid path", enabledWith(Map.of(PDP_SERVICE_URL_KEY, VALID_PDP_URL,
						key("pdp.path"), "/val idate")), key("pdp.path")),
				Arguments.of("absolute path", enabledWith(Map.of(PDP_SERVICE_URL_KEY, VALID_PDP_URL,
						key("pdp.path"), VALID_PDP_URL + "/validate")), key("pdp.path")),
				Arguments.of("blank path", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("pdp.path"), " ")), key("pdp.path")),
				Arguments.of("zero timeout", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("pdp.timeout"), "0s")), key("pdp.timeout")),
				Arguments.of("negative timeout", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("pdp.timeout"), "PT-1S")), key("pdp.timeout")),
				Arguments.of("zero index load timeout", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("index-load-timeout"), "0s")), key("index-load-timeout")),
				Arguments.of("negative index load timeout", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("index-load-timeout"), "PT-1S")), key("index-load-timeout")),
				Arguments.of("zero cursor memo ttl", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("cursor-memo.ttl"), "0s")), key("cursor-memo.ttl")),
				Arguments.of("negative cursor memo ttl", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("cursor-memo.ttl"), "PT-1S")), key("cursor-memo.ttl")),
				// a decision ttl of zero expires every entry at once, so every read would ask the PDP again
				Arguments.of("zero decision ttl", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("decision-ttl"), "0s")), key("decision-ttl")),
				Arguments.of("negative decision ttl", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						key("decision-ttl"), "PT-1S")), key("decision-ttl")),
				// the key set is fetched from the absolute jwt.jwks-uri, so a jwks service endpoint would never be used
				Arguments.of("jwks service url", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						JWKS_SERVICE_URL_KEY, VALID_JWKS_URI)), JWKS_SERVICE_URL_KEY),
				Arguments.of("jwks service urls", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						JWKS_SERVICE_URLS_KEY, List.of(VALID_JWKS_URI))), JWKS_SERVICE_URLS_KEY),
				Arguments.of("jwks service path", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						JWKS_SERVICE_PATH_KEY, "/certs")), JWKS_SERVICE_PATH_KEY));
	}

	@DisplayName("An enabled access control needs exactly one absolute http(s) PDP endpoint, a path and positive "
			+ "timeouts, and no jwks service endpoint.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidPdpEndpoints")
	void invalidPdpEndpointFailsStartup(String name, Map<String, Object> configuration, String rejectedKey) {
		assertGuardRejects(configuration, rejectedKey);
	}

	private static Stream<Arguments> acceptedPdpEndpoints() {
		return Stream.of(
				Arguments.of("pdp.url", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL))),
				Arguments.of("service url", enabledWith(Map.of(PDP_SERVICE_URL_KEY, VALID_PDP_URL))),
				Arguments.of("service urls", enabledWith(Map.of(PDP_SERVICE_URLS_KEY, List.of(VALID_PDP_URL)))),
				Arguments.of("service url with root path", enabledWith(Map.of(PDP_SERVICE_URL_KEY, VALID_PDP_URL + "/"))),
				Arguments.of("service url and service path", enabledWith(Map.of(PDP_SERVICE_URL_KEY, VALID_PDP_URL,
						"micronaut.http.services.pdp.path", "/base"))),
				Arguments.of("jwks service without endpoint", enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL,
						"micronaut.http.services.jwks.proxy-type", "direct"))));
	}

	@DisplayName("Either PDP endpoint starts an enabled access control with a PDP client.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("acceptedPdpEndpoints")
	void acceptedPdpEndpointStarts(String name, Map<String, Object> configuration) {
		try (ApplicationContext context = withCaches(configuration)) {
			assertNotNull(context.getBean(PolicyDecisionPoint.class), "The PDP client should exist once enabled.");
		}
	}

	private static Stream<Arguments> nonCanonicalEnabledValues() {
		return Stream.of(
				Arguments.of("TRUE"),
				Arguments.of("True"),
				Arguments.of("FALSE"),
				Arguments.of("ture"));
	}

	@DisplayName("Only lowercase true or false is accepted for enabled, since the bean gate matches the raw string exactly.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("nonCanonicalEnabledValues")
	void nonCanonicalEnabledFailsStartup(String value) {
		invalidValuesFailStartup(Map.of(key("enabled"), value, key("jwt.jwks-uri"), VALID_JWKS_URI,
				key("jwt.issuer"), VALID_ISSUER), "enabled");
	}

	@DisplayName("Micronaut's @Requires(value = \"true\") does not match a differently cased true, which is why the guard rejects it.")
	@ParameterizedTest(name = "{0} -> {1}")
	@CsvSource({"true, true", "TRUE, false", "True, false"})
	void requiresGateMatchesExactly(String value, boolean expected) {
		try (ApplicationContext context = ApplicationContext.run(Map.of(GateProbes.CASE_PROBE_PROPERTY, value))) {
			assertEquals(expected, context.containsBean(GateProbes.CaseProbe.class),
					"If this changes, the guard may accept any casing of enabled.");
		}
	}

	private static Stream<Arguments> acceptedEnabledValues() {
		return Stream.of(
				Arguments.of(Map.of(key("mode"), "observe")),
				Arguments.of(Map.of(key("enabled"), "false")),
				Arguments.of(Map.of(key("enabled"), "true", key("jwt.jwks-uri"), VALID_JWKS_URI,
						key("jwt.issuer"), VALID_ISSUER, key("jwt.audience"), VALID_AUDIENCE,
						key("pdp.url"), VALID_PDP_URL)));
	}

	@DisplayName("Every enabled value the guard accepts is read alike by the bound properties and by the bean gate.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("acceptedEnabledValues")
	void guardAndGateAgreeOnEnabled(Map<String, Object> configuration) {
		try (ApplicationContext context = withCaches(configuration)) {
			assertEquals(context.getBean(AccessPolicyProperties.class).isEnabled(),
					context.containsBean(GateProbes.EnabledProbe.class),
					"A bean gated on enabled must exist exactly when the properties report the feature as enabled.");
		}
	}

	@DisplayName("An enabled upstream total warns at startup, since it leaks the size of the hidden set.")
	@ParameterizedTest(name = "enabled {0}, total-count {1}: warns {2}")
	@CsvSource({"true, upstream, true", "true, exact, false", "true, omit, false", "false, upstream, false"})
	void upstreamTotalWarnsWhenEnabled(boolean enabled, String totalCount, boolean warns) {
		Map<String, Object> configuration = new HashMap<>(enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL)));
		configuration.put(key("enabled"), Boolean.toString(enabled));
		configuration.put(key("total-count"), totalCount);
		Logger logger = (Logger) LoggerFactory.getLogger(AccessPolicyConfigurationGuard.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try (ApplicationContext context = withCaches(configuration)) {
			assertTrue(context.containsBean(AccessPolicyConfigurationGuard.class), "The guard should accept it.");
		} finally {
			logger.detachAppender(appender);
		}
		assertEquals(warns, appender.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
				&& event.getFormattedMessage().contains(key("total-count"))), appender.list.toString());
	}

	@DisplayName("Legacy bindings warn at startup while the feature is enabled and they are not switched off, since they are deprecated.")
	@ParameterizedTest(name = "enabled {0}, legacy-bindings {1}: warns {2}")
	@CsvSource({"true, , true", "true, true, true", "true, false, false", "false, , false", "false, true, false"})
	void legacyBindingsWarnWhenEnabled(boolean enabled, String legacyBindings, boolean warns) {
		Map<String, Object> configuration = new HashMap<>(enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL)));
		configuration.put(key("enabled"), Boolean.toString(enabled));
		if (legacyBindings != null) {
			configuration.put(key("legacy-bindings"), legacyBindings);
		}
		Logger logger = (Logger) LoggerFactory.getLogger(AccessPolicyConfigurationGuard.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try (ApplicationContext context = withCaches(configuration)) {
			assertTrue(context.containsBean(AccessPolicyConfigurationGuard.class), "The guard should accept it.");
		} finally {
			logger.detachAppender(appender);
		}
		assertEquals(warns, appender.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
				&& event.getFormattedMessage().contains(key("legacy-bindings"))), appender.list.toString());
	}

	@DisplayName("A leftover pdp.matches-action boots and warns, since the use check sends the offering and nothing reads it.")
	@ParameterizedTest(name = "enabled {0}, pdp.matches-action {1}: warns {2}")
	@CsvSource({"true, , false", "true, true, true", "true, false, true", "true, ture, true", "false, false, true"})
	void ignoredMatchesActionWarns(boolean enabled, String matchesAction, boolean warns) {
		Map<String, Object> configuration = new HashMap<>(enabledWith(Map.of(key("pdp.url"), VALID_PDP_URL)));
		configuration.put(key("enabled"), Boolean.toString(enabled));
		if (matchesAction != null) {
			configuration.put(key("pdp.matches-action"), matchesAction);
		}
		Logger logger = (Logger) LoggerFactory.getLogger(AccessPolicyConfigurationGuard.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try (ApplicationContext context = withCaches(configuration)) {
			assertTrue(context.containsBean(AccessPolicyConfigurationGuard.class), "The guard should accept it.");
		} finally {
			logger.detachAppender(appender);
		}
		assertEquals(warns, appender.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
				&& event.getFormattedMessage().contains(key("pdp.matches-action"))), appender.list.toString());
	}

	// an enabled context also starts the eager DecisionCache and CompositionCache, which need their caches configured
	private static ApplicationContext withCaches(Map<String, Object> configuration) {
		Map<String, Object> merged = new HashMap<>(TestCaches.ENABLED_CACHES);
		merged.putAll(configuration);
		return ApplicationContext.run(merged);
	}

	private static boolean guardRejected(Throwable thrown, String key) {
		return guardRejected(thrown, key, "");
	}

	private static boolean guardRejected(Throwable thrown, String key, String reason) {
		for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
			if (cause instanceof ConfigurationException && cause.getMessage().startsWith(key + ":")
					&& cause.getMessage().contains(reason)) {
				return true;
			}
		}
		return false;
	}
}
