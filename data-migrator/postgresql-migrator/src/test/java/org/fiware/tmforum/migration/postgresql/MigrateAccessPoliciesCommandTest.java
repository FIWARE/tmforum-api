package org.fiware.tmforum.migration.postgresql;

import io.github.wistefan.mapping.UnmappedProperty;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.Environment;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.ResourceConstraintDetector.Vocabulary;
import org.fiware.tmforum.common.domain.Entity;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.common.mapping.ForbiddenCharacterEscaper;
import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Entry;
import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Outcome;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationCharacteristic;
import org.fiware.tmforum.service.CharacteristicSpecification;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrateAccessPoliciesCommandTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final EntityTypeRegistry REGISTRY = EntityTypeRegistry.scan();
	private static final URI SCHEMA = URI.create(
			"https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json");
	private static final URI FOREIGN_SCHEMA = URI.create("https://example.org/own-extension.json");
	private static final String ACCESS_POLICY = "accessPolicy";
	private static final String AUTHORIZATION_POLICY = "authorizationPolicy";
	private static final String TERM_LOCATION = "productOfferingTerm[0].accessPolicy";
	private static final String OFFERING_ID = "urn:ngsi-ld:product-offering:one";
	private static final String PRODUCT_SPEC_ID = "urn:ngsi-ld:product-specification:one";
	private static final String SERVICE_SPEC_ID = "urn:ngsi-ld:service-specification:one";
	private static final String CATALOG_ID = "urn:ngsi-ld:catalog:one";
	private static final String ODRL_CONTEXT = "http://www.w3.org/ns/odrl.jsonld";
	private static final String POLICY_UID = "urn:policy:one";
	private static final String OTHER_CHARACTERISTIC = "colour";
	private static final int PAGE_SIZE = 2;
	// the tests start the target without a database
	private static final Map<String, Object> NO_DATABASE = Map.of(MigrationContexts.FLYWAY_ENABLED_PROPERTY, false);

	private static final Map<String, Object> READ_POLICY = Map.of(
			"@type", "odrl:Set", "permission", List.of(Map.of("action", "odrl:read")));
	private static final Map<String, Object> READ_POLICY_REORDERED = new LinkedHashMap<>(Map.of(
			"permission", List.of(Map.of("action", "odrl:read")), "@type", "odrl:Set"));
	private static final Map<String, Object> USE_POLICY = Map.of("permission", List.of(Map.of("action", "odrl:use")));
	private static final Map<String, Object> READ_AND_USE_POLICY = Map.of("permission",
			List.of(Map.of("action", "odrl:read"), Map.of("action", "odrl:use")));
	// UC-7: the read rule checks the forwarded entity's owner, which at use is the caller-written order
	private static final Map<String, Object> OWNER_CLAUSE_READ_POLICY = Map.of("permission", List.of(
			Map.of("action", "odrl:read", "constraint", List.of(Map.of(
					"leftOperand", "tmf:relatedParty", "operator", "odrl:eq", "rightOperand", "urn:party:provider"))),
			Map.of("action", "odrl:use")));
	private static final Map<String, Object> TARGETED_USE_POLICY = Map.of("permission", List.of(
			Map.of("action", "odrl:read"), Map.of("action", "odrl:use", "target", "urn:asset:one")));

	private final FakeStore store = new FakeStore();
	private MigrationContexts contexts;

	@AfterEach
	void closeContexts() {
		if (contexts != null) {
			contexts.close();
		}
		ForbiddenCharacterEscaper.setEnabled(true);
	}

	private record MigrationCase(String name, Object entity, Outcome expected, boolean written) {
		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<MigrationCase> migrationCases() {
		return Stream.of(
				new MigrationCase("term policy moves", offering(term(READ_POLICY)), Outcome.MIGRATED, true),
				new MigrationCase("equal term bodies collapse",
						offering(term(READ_POLICY), term(READ_POLICY_REORDERED)), Outcome.MIGRATED, true),
				new MigrationCase("product spec characteristic moves",
						productSpecification(READ_POLICY), Outcome.MIGRATED, true),
				new MigrationCase("service spec characteristic moves",
						serviceSpecification(READ_POLICY), Outcome.MIGRATED, true),
				new MigrationCase("configured schema is kept",
						withSchema(offering(term(READ_POLICY)), SCHEMA), Outcome.MIGRATED, true),
				new MigrationCase("different bodies need a manual merge",
						offering(term(READ_POLICY), term(USE_POLICY)), Outcome.SKIPPED_MANUAL_MERGE, false),
				new MigrationCase("equal top-level policy",
						withTop(offering(term(READ_POLICY)), READ_POLICY_REORDERED), Outcome.SKIPPED_EQUAL, false),
				new MigrationCase("different top-level policy",
						withTop(offering(term(READ_POLICY)), READ_AND_USE_POLICY), Outcome.CONFLICT, false),
				new MigrationCase("foreign schema",
						withSchema(offering(term(READ_POLICY)), FOREIGN_SCHEMA), Outcome.SKIPPED_CUSTOM_SCHEMA, false),
				new MigrationCase("legacy body not an object",
						offering(term("not a policy")), Outcome.SKIPPED_NOT_AN_OBJECT, false));
	}

	@ParameterizedTest
	@MethodSource("migrationCases")
	void migratesOrSkips(MigrationCase migrationCase) {
		store.add(migrationCase.entity());

		MigrateAccessPoliciesReport report = run(true, false);

		assertTrue(report.succeeded(), printed(report));
		assertEquals(1, report.entries(migrationCase.expected()).size(), printed(report));
		assertEquals(migrationCase.written() ? 1 : 0, store.updates.size(), printed(report));
		assertEquals(migrationCase.written() ? 1 : 0, report.entries(Outcome.GOVERNS_ORDERS).size(), printed(report));
	}

	@Test
	void writesOnlyThePolicyAndTheMissingSchemaLocation() {
		store.add(offering(term(READ_POLICY)));

		run(true, false);

		ProductOffering partial = (ProductOffering) store.updates.get(OFFERING_ID);
		assertEquals(List.of(new UnmappedProperty(ACCESS_POLICY, READ_POLICY)), partial.getAdditionalProperties());
		assertEquals(SCHEMA, partial.getAtSchemaLocation());
		assertNull(partial.getProductOfferingTerm());
		assertNull(partial.getName());
	}

	@Test
	void leavesAPresentSchemaLocationOutOfTheWrite() {
		store.add(withSchema(offering(term(READ_POLICY)), SCHEMA));

		run(true, false);

		assertNull(((Entity) store.updates.get(OFFERING_ID)).getAtSchemaLocation());
	}

	@Test
	void dryRunWritesNothing() {
		store.add(offering(term(READ_POLICY)));

		MigrateAccessPoliciesReport report = run(false, true);

		assertEquals(1, report.entries(Outcome.MIGRATED).size(), printed(report));
		assertTrue(store.updates.isEmpty());
	}

	@Test
	void aSecondApplyChangesNothing() {
		store.add(offering(term(READ_POLICY)));
		store.add(productSpecification(READ_POLICY));
		run(true, false);
		store.updates.clear();

		MigrateAccessPoliciesReport second = run(true, false);

		assertTrue(store.updates.isEmpty(), printed(second));
		assertTrue(second.entries(Outcome.MIGRATED).isEmpty(), printed(second));
		assertEquals(2, second.entries(Outcome.SKIPPED_EQUAL).size(), printed(second));
		// the top-level copy was read before, through the legacy binding it still has
		assertTrue(second.entries(Outcome.PREVIOUSLY_NOT_READ).isEmpty(), printed(second));
	}

	@Test
	void removeLegacyDropsOnlyTheAuthorizationPolicyCharacteristic() {
		store.add(productSpecification(READ_POLICY));
		store.add(serviceSpecification(READ_POLICY));

		MigrateAccessPoliciesReport report = run(true, true);

		assertEquals(2, report.entries(Outcome.MIGRATED).size(), printed(report));
		ProductSpecification product = (ProductSpecification) store.updates.get(PRODUCT_SPEC_ID);
		assertEquals(List.of(OTHER_CHARACTERISTIC), product.getProductSpecCharacteristic().stream()
				.map(ProductSpecificationCharacteristic::getName).toList());
		ServiceSpecification service = (ServiceSpecification) store.updates.get(SERVICE_SPEC_ID);
		assertEquals(List.of(OTHER_CHARACTERISTIC), service.getSpecCharacteristic().stream()
				.map(CharacteristicSpecification::getName).toList());
		assertEquals(Map.of(PRODUCT_SPEC_ID, "productSpecCharacteristic", SERVICE_SPEC_ID, "specCharacteristic"),
				store.replacements, "The store must learn which list is written whole.");
	}

	@Test
	void removeLegacyKeepsATermsAccessPolicy() {
		store.add(offering(term(READ_POLICY)));

		run(true, true);

		assertNull(((ProductOffering) store.updates.get(OFFERING_ID)).getProductOfferingTerm());
		assertEquals(1, ((ProductOffering) store.stored(OFFERING_ID)).getProductOfferingTerm().size());
	}

	@Test
	void removeLegacyAfterAnEarlierApplyRemovesOnlyTheCharacteristic() {
		store.add(productSpecification(READ_POLICY));
		run(true, false);
		store.updates.clear();

		MigrateAccessPoliciesReport report = run(true, true);

		assertEquals(1, report.entries(Outcome.LEGACY_REMOVED).size(), printed(report));
		ProductSpecification partial = (ProductSpecification) store.updates.get(PRODUCT_SPEC_ID);
		assertNull(partial.getAdditionalProperties());
		assertEquals(1, partial.getProductSpecCharacteristic().size());
	}

	@Test
	void reportsADroppedContractPolicy() {
		ProductOfferingTerm term = term(READ_POLICY);
		term.addAdditionalProperties(MigrateAccessPoliciesCommand.CONTRACT_POLICY, USE_POLICY);
		store.add(offering(term));

		MigrateAccessPoliciesReport report = run(false, false);

		List<Entry> dropped = report.entries(Outcome.CONTRACT_POLICY_DROPPED);
		assertEquals(1, dropped.size(), printed(report));
		assertEquals("productOfferingTerm[0].contractPolicy", dropped.getFirst().location());
	}

	private record RefusedCase(String name, Map<String, Object> body, boolean refusedIgnoringAction,
			boolean refusedWhenMatchingAction) {
		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<RefusedCase> refusedCases() {
		return Stream.of(
				new RefusedCase("subject-only rules", READ_AND_USE_POLICY, false, false),
				new RefusedCase("owner clause on the read rule", OWNER_CLAUSE_READ_POLICY, true, false),
				new RefusedCase("target on the use rule", TARGETED_USE_POLICY, true, true));
	}

	// the order check reads every rule when the PDP is not known to match on action, see ContractPolicyCheck
	@ParameterizedTest
	@MethodSource("refusedCases")
	void flagsATopLevelPolicyTheOrderCheckRefuses(RefusedCase refusedCase) {
		store.add(withTop(new ProductOffering(OFFERING_ID), refusedCase.body()));

		MigrateAccessPoliciesReport ignoringAction = run(false, false, Vocabulary.DEFAULTS, false);
		MigrateAccessPoliciesReport matchingAction = run(false, false, Vocabulary.DEFAULTS, true);

		assertEquals(refusedCase.refusedIgnoringAction() ? 1 : 0, ignoringAction.entries(Outcome.REFUSED_AT_USE).size(),
				printed(ignoringAction));
		assertEquals(refusedCase.refusedWhenMatchingAction() ? 1 : 0,
				matchingAction.entries(Outcome.REFUSED_AT_USE).size(), printed(matchingAction));
		assertEquals(refusedCase.refusedIgnoringAction(), ignoringAction.hasOrderFindings(), printed(ignoringAction));
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void flagsAMigratedBodyTheOrderCheckRefuses(boolean matchesAction) {
		store.add(offering(term(OWNER_CLAUSE_READ_POLICY)));

		MigrateAccessPoliciesReport report = run(false, false, Vocabulary.DEFAULTS, matchesAction);

		assertEquals(1, report.entries(Outcome.MIGRATED).size(), printed(report));
		List<Entry> refused = report.entries(Outcome.REFUSED_AT_USE);
		assertEquals(matchesAction ? 0 : 1, refused.size(), printed(report));
		refused.forEach(entry -> assertEquals(ACCESS_POLICY, entry.location(), printed(report)));
	}

	@Test
	void skipsEntitiesWithoutLegacyPolicy() {
		store.add(new ProductOffering(OFFERING_ID));

		MigrateAccessPoliciesReport report = run(true, false);

		assertTrue(report.entries().isEmpty(), printed(report));
		assertTrue(store.updates.isEmpty());
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void flagsATopLevelPolicyWithoutUsePermissionAsUnorderable(boolean usable) {
		store.add(withTop(new ProductOffering(OFFERING_ID), usable ? READ_AND_USE_POLICY : READ_POLICY));

		MigrateAccessPoliciesReport report = run(false, false);

		assertEquals(usable ? 0 : 1, report.entries(Outcome.UNORDERABLE).size(), printed(report));
	}

	private record VisibilityCase(String name, Object entity, String expectedMessage) {
		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<VisibilityCase> visibilityCases() {
		String qualified = MigrateAccessPoliciesCommand.HIDDEN_ON_DEPLOY
				+ MigrateAccessPoliciesCommand.EXACT_MATCHING_QUALIFIER;
		Map<String, Object> negotiationOnly = Map.of("permission",
				List.of(Map.of("action", "use", "dspace:scope", "contract.negotiation")));
		return Stream.of(
				new VisibilityCase("term policy with only odrl:use", offering(term(USE_POLICY)), qualified),
				new VisibilityCase("authorizationPolicy with only contract.negotiation rules",
						productSpecification(negotiationOnly), qualified),
				new VisibilityCase("top-level policy with only use rules",
						withTop(new ProductOffering(OFFERING_ID), USE_POLICY), qualified),
				new VisibilityCase("catalog with only use rules", withTop(new Catalog("urn:ngsi-ld:catalog:one"),
						USE_POLICY), qualified),
				new VisibilityCase("unrelated action only", withTop(new Category("urn:ngsi-ld:category:one"),
						Map.of("permission", List.of(Map.of("action", "odrl:print")))),
						MigrateAccessPoliciesCommand.HIDDEN_ON_DEPLOY),
				new VisibilityCase("use under the trusted ODRL context",
						withTop(new ProductOffering(OFFERING_ID), Map.of("@context", "http://www.w3.org/ns/odrl.jsonld",
								"permission", List.of(Map.of("action", "use")))), qualified),
				new VisibilityCase("read permission", withTop(new ProductOffering(OFFERING_ID), READ_POLICY), null),
				new VisibilityCase("rule without action", withTop(new ProductOffering(OFFERING_ID),
						Map.of("permission", List.of(Map.of("target", "urn:x")))), null),
				new VisibilityCase("read under the trusted ODRL context",
						withTop(new ProductOffering(OFFERING_ID), Map.of("@context", "http://www.w3.org/ns/odrl.jsonld",
								"permission", List.of(Map.of("action", "read")))), null),
				new VisibilityCase("expanded read IRI", withTop(new ProductOffering(OFFERING_ID), Map.of("permission",
						List.of(Map.of("action", "http://www.w3.org/ns/odrl/2/read")))), null));
	}

	@ParameterizedTest
	@MethodSource("visibilityCases")
	void flagsBodiesHiddenOnDeploy(VisibilityCase visibilityCase) {
		store.add(visibilityCase.entity());

		MigrateAccessPoliciesReport report = run(false, false);

		List<String> messages = report.entries(Outcome.HIDDEN_ON_DEPLOY).stream().map(Entry::message).toList();
		assertEquals(visibilityCase.expectedMessage() == null ? List.of() : List.of(visibilityCase.expectedMessage()),
				messages, printed(report));
	}

	static Stream<Arguments> legacyReaderCases() {
		Map<String, Object> use = Map.of("action", "use");
		return Stream.of(
				Arguments.of("two scopes", legacyBody(Map.of("action", "use",
						"dspace:scope", List.of("catalog", "contract.negotiation"))), LegacyPolicyReader.UNREADABLE_SCOPE),
				Arguments.of("unknown scope", legacyBody(Map.of("action", "use", "dspace:scope", "unknown")),
						LegacyPolicyReader.UNKNOWN_SCOPE.formatted("unknown")),
				Arguments.of("scope given twice", legacyBody(Map.of("action", "use", "dspace:scope", "catalog",
						"https://w3id.org/dspace/2024/1/scope", "catalog")), LegacyPolicyReader.SCOPE_GIVEN_TWICE),
				Arguments.of("scope as a leftOperand", legacyBody(Map.of("action", "use", "constraint",
								List.of(Map.of("leftOperand", "dspace:scope", "rightOperand", "catalog")))),
						LegacyPolicyReader.SCOPE_LEFT_OPERAND),
				Arguments.of("no uid", Map.of("@context", ODRL_CONTEXT, "permission", List.of(use)),
						LegacyPolicyReader.NO_UID),
				Arguments.of("uids that disagree", Map.of("@context", ODRL_CONTEXT, "odrl:uid", "urn:policy:one",
						"http://www.w3.org/ns/odrl/2/uid", "urn:policy:two", "permission", List.of(use)),
						LegacyPolicyReader.UNREADABLE_UID),
				Arguments.of("inherited rules", Map.of("@context", ODRL_CONTEXT, "uid", POLICY_UID,
						"inheritFrom", "urn:policy:parent", "permission", List.of(use)),
						LegacyPolicyReader.INHERITED_RULES),
				Arguments.of("untrusted remote context", Map.of("@context", "https://example.org/context.json",
						"odrl:uid", POLICY_UID, "odrl:permission", List.of(Map.of("odrl:action", "odrl:use"))),
						LegacyPolicyReader.UNTRUSTED_CONTEXT),
				Arguments.of("bare key without the ODRL context", Map.of("odrl:uid", POLICY_UID,
						"permission", List.of(Map.of("odrl:action", "odrl:use"))),
						LegacyPolicyReader.UNINTERPRETED_KEY.formatted("permission")),
				Arguments.of("keyword-only rule", legacyBody(Map.of("@id", "urn:rule:one")),
						LegacyPolicyReader.KEYWORD_ONLY_RULE),
				Arguments.of("contract.negotiation", legacyBody(Map.of("action", "use",
						"dspace:scope", "contract.negotiation")), null),
				Arguments.of("prefixed keys without a context", Map.of("odrl:uid", POLICY_UID,
						"odrl:permission", List.of(Map.of("odrl:action", "odrl:use"))), null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("legacyReaderCases")
	void flagsBodiesThePreviousReleaseCouldNotRead(String name, Map<String, Object> body, String reason) {
		store.add(offering(term(body)));

		MigrateAccessPoliciesReport report = run(false, false);

		List<String> messages = report.entries(Outcome.PREVIOUSLY_UNREADABLE).stream().map(Entry::message).toList();
		assertEquals(reason == null ? List.of()
						: List.of(MigrateAccessPoliciesCommand.PREVIOUSLY_UNREADABLE.formatted(reason)),
				messages, printed(report));
	}

	static Stream<Arguments> ignoredRuleCases() {
		String catalogOnly = null;
		return Stream.of(
				Arguments.of("membership read plus an unconstrained transfer.process use",
						List.of(Map.of("action", "read", "dspace:scope", "catalog"),
								Map.of("action", "use", "dspace:scope", "transfer.process")),
						"1 of 2 rules not scoped catalog (transfer.process)"),
				Arguments.of("no scope at all", List.of(Map.of("action", "read"), Map.of("action", "use")),
						"2 of 2 rules not scoped catalog (unscoped)" + LegacyPolicyReader.WHOLE_BODY_IGNORED),
				Arguments.of("contract.negotiation only, expanded key",
						List.of(Map.of("action", "use", "https://w3id.org/dspace/2024/1/scope", "contract.negotiation")),
						"1 of 1 rules not scoped catalog (contract.negotiation)"
								+ LegacyPolicyReader.WHOLE_BODY_IGNORED),
				Arguments.of("catalog only, also as @value", List.of(Map.of("action", "read", "dspace:scope", "catalog"),
						Map.of("action", "read", "dspace:scope", Map.of("@value", "catalog"))), catalogOnly));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("ignoredRuleCases")
	void flagsRulesThePreviousReleaseIgnoredAtRead(String name, List<Map<String, Object>> rules, String reason) {
		store.add(withTop(new Catalog(CATALOG_ID), Map.of("@context", ODRL_CONTEXT, "uid", POLICY_UID,
				"permission", rules)));

		MigrateAccessPoliciesReport report = run(false, false);

		List<String> messages = report.entries(Outcome.PREVIOUSLY_IGNORED_RULES).stream().map(Entry::message).toList();
		assertEquals(reason == null ? List.of()
						: List.of(MigrateAccessPoliciesCommand.PREVIOUSLY_IGNORED_RULES.formatted(reason)),
				messages, printed(report));
	}

	// an EDC-style term body without a uid was hidden fail-closed, not ignored
	@Test
	void doesNotFlagIgnoredRulesOfAnUnreadableBody() {
		store.add(offering(term(Map.of("@context", ODRL_CONTEXT, "permission", List.of(Map.of("action", "use"))))));

		MigrateAccessPoliciesReport report = run(false, false);

		assertEquals(List.of(MigrateAccessPoliciesCommand.PREVIOUSLY_UNREADABLE.formatted(LegacyPolicyReader.NO_UID)),
				report.entries(Outcome.PREVIOUSLY_UNREADABLE).stream().map(Entry::message).toList(), printed(report));
		assertTrue(report.entries(Outcome.PREVIOUSLY_IGNORED_RULES).isEmpty(), printed(report));
	}

	static Stream<Arguments> topLevelCases() {
		// uid-less, so the previous reader would have rejected it had it read the binding
		Map<String, Object> body = Map.of("permission", List.of(Map.of("action", "use")));
		return Stream.of(
				Arguments.of(withTop(new ProductOffering(OFFERING_ID), body), true),
				Arguments.of(withTop(new ProductSpecification(PRODUCT_SPEC_ID), body), true),
				Arguments.of(withTop(new ServiceSpecification(SERVICE_SPEC_ID), body), true),
				Arguments.of(withTop(new Catalog(CATALOG_ID), body), false),
				Arguments.of(withTop(new Category("urn:ngsi-ld:category:one"), body), false));
	}

	@ParameterizedTest
	@MethodSource("topLevelCases")
	void flagsTopLevelBodiesThePreviousReleaseDidNotRead(Entity entity, boolean notReadBefore) {
		store.add(entity);

		MigrateAccessPoliciesReport report = run(false, false);

		assertEquals(notReadBefore ? 1 : 0, report.entries(Outcome.PREVIOUSLY_NOT_READ).size(), printed(report));
		assertEquals(notReadBefore ? 0 : 1, report.entries(Outcome.PREVIOUSLY_UNREADABLE).size(), printed(report));
	}

	private static Map<String, Object> legacyBody(Map<String, Object> rule) {
		return Map.of("@context", ODRL_CONTEXT, "uid", POLICY_UID, "permission", List.of(rule));
	}

	@Test
	void reportsAStoreFailureAsError() {
		store.failure = "urn:ngsi-ld:product-offering:broken: cannot map";

		MigrateAccessPoliciesReport report = run(false, false);

		assertFalse(report.succeeded());
	}

	// ex is bound only in the configuration file: without it, ex:use cannot be expanded and may be any action
	@ParameterizedTest
	@ValueSource(strings = {Application.TARGET_BROKER, Application.TARGET_POSTGRESQL})
	void readsBodiesWithTheConfiguredVocabulary(String storage, @TempDir Path directory) throws IOException {
		Path config = directory.resolve("application.yaml");
		Files.writeString(config, """
				access-policy:
				  enabled: true
				  resource-constraints:
				    prefixes:
				      ex: http://www.w3.org/ns/odrl/2/
				""");
		store.add(withTop(new ProductOffering(OFFERING_ID),
				Map.of("permission", List.of(Map.of("action", "ex:use")))));

		assertEquals(0, hiddenWith(storage, null), storage);
		assertEquals(1, hiddenWith(storage, config), storage);
	}

	private long hiddenWith(String storage, Path config) throws IOException {
		contexts = new MigrationContexts();
		new CommandLine(contexts).parseArgs();
		if (config != null) {
			contexts.addProperties(ResourceConstraintsConfig.read(config));
		}
		ApplicationContext context;
		if (Application.TARGET_BROKER.equals(storage)) {
			contexts.startSource();
			context = contexts.source();
		} else {
			contexts.startTarget(NO_DATABASE);
			context = contexts.target();
			assertThrows(IllegalStateException.class, contexts::source);
		}
		assertFalse(context.getProperty("access-policy.enabled", Boolean.class).orElse(false),
				"only resource-constraint keys are forwarded");
		long hidden = run(false, false, Application.vocabulary(context)).entries(Outcome.HIDDEN_ON_DEPLOY).size();
		contexts.close();
		contexts = null;
		ForbiddenCharacterEscaper.setEnabled(true);
		System.clearProperty(Environment.ENVIRONMENTS_PROPERTY);
		return hidden;
	}

	@Test
	void ignoresKeysOutsideTheResourceConstraints(@TempDir Path directory) throws IOException {
		Path config = directory.resolve("application.properties");
		Files.writeString(config, """
				access-policy.enabled=true
				access-policy.pdp.url=http://pdp
				access-policy.pdp.matches-action=true
				access-policy.resource-constraints.prefixes.ex=http://www.w3.org/ns/odrl/2/
				""");

		assertEquals(Map.of("access-policy.resource-constraints.prefixes.ex", "http://www.w3.org/ns/odrl/2/",
				"access-policy.pdp.matches-action", "true"), ResourceConstraintsConfig.read(config));
	}

	private MigrateAccessPoliciesReport run(boolean apply, boolean removeLegacy) {
		return run(apply, removeLegacy, Vocabulary.DEFAULTS);
	}

	private MigrateAccessPoliciesReport run(boolean apply, boolean removeLegacy, Vocabulary vocabulary) {
		return run(apply, removeLegacy, vocabulary, new AccessPolicyProperties.Pdp().isMatchesAction());
	}

	private MigrateAccessPoliciesReport run(boolean apply, boolean removeLegacy, Vocabulary vocabulary,
			boolean matchesAction) {
		return new MigrateAccessPoliciesCommand(store, REGISTRY, OBJECT_MAPPER, vocabulary, matchesAction,
				new MigrateAccessPoliciesCommand.Options(apply, removeLegacy, SCHEMA, PAGE_SIZE)).run(List.of());
	}

	private static String printed(MigrateAccessPoliciesReport report) {
		StringWriter out = new StringWriter();
		report.print(new PrintWriter(out));
		return out.toString();
	}

	private static ProductOfferingTerm term(Object policy) {
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.addAdditionalProperties(ACCESS_POLICY, policy);
		return term;
	}

	private static ProductOffering offering(ProductOfferingTerm... terms) {
		ProductOffering offering = new ProductOffering(OFFERING_ID);
		offering.setName("offering");
		offering.setProductOfferingTerm(List.of(terms));
		return offering;
	}

	private static ProductSpecification productSpecification(Map<String, Object> policy) {
		ProductSpecificationCharacteristic legacy = new ProductSpecificationCharacteristic();
		legacy.setAtValueType(AUTHORIZATION_POLICY);
		legacy.setProductSpecCharacteristicValue(List.of(value(policy)));
		ProductSpecificationCharacteristic other = new ProductSpecificationCharacteristic();
		other.setName(OTHER_CHARACTERISTIC);
		ProductSpecification specification = new ProductSpecification(PRODUCT_SPEC_ID);
		specification.setProductSpecCharacteristic(List.of(legacy, other));
		return specification;
	}

	private static ServiceSpecification serviceSpecification(Map<String, Object> policy) {
		CharacteristicSpecification legacy = new CharacteristicSpecification();
		legacy.setValueType(AUTHORIZATION_POLICY);
		legacy.setCharacteristicValueSpecification(List.of(value(policy)));
		CharacteristicSpecification other = new CharacteristicSpecification();
		other.setName(OTHER_CHARACTERISTIC);
		ServiceSpecification specification = new ServiceSpecification(SERVICE_SPEC_ID);
		specification.setSpecCharacteristic(List.of(legacy, other));
		return specification;
	}

	private static CharacteristicValueSpecification value(Map<String, Object> policy) {
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setTmfValue(policy);
		return value;
	}

	private static <T extends Entity> T withTop(T entity, Map<String, Object> policy) {
		entity.addAdditionalProperties(ACCESS_POLICY, policy);
		return entity;
	}

	private static <T extends Entity> T withSchema(T entity, URI schemaLocation) {
		entity.setAtSchemaLocation(schemaLocation);
		return entity;
	}

	/** Pages by exact class and merges every partial into the stored entity, as both adapters do. */
	private static class FakeStore implements AccessPolicyStore {

		private final List<Object> entities = new ArrayList<>();
		private final Map<String, Object> updates = new LinkedHashMap<>();
		private final Map<String, String> replacements = new LinkedHashMap<>();
		private String failure;

		void add(Object entity) {
			entities.add(entity);
		}

		Object stored(String id) {
			return entities.stream().filter(entity -> id.equals(String.valueOf(((EntityWithId) entity).getId())))
					.findFirst().orElseThrow();
		}

		@Override
		public Page page(String type, Class<?> domainClass, int offset, int limit) {
			List<Object> ofType = entities.stream().filter(entity -> entity.getClass() == domainClass).toList();
			List<Object> slice = ofType.subList(Math.min(offset, ofType.size()),
					Math.min(offset + limit, ofType.size()));
			List<String> failures = failure != null && domainClass == ProductOffering.class && offset == 0
					? List.of(failure) : List.of();
			return new Page(slice, failures, slice.size(), ofType.size());
		}

		@Override
		public void update(String id, Object partial, Optional<ListReplacement> replacement) {
			updates.put(id, partial);
			replacement.ifPresent(replaced -> replacements.put(id, replaced.attribute()));
			Object stored = stored(id);
			Entity carried = (Entity) partial;
			if (carried.getAdditionalProperties() != null) {
				carried.getAdditionalProperties().forEach(property ->
						((Entity) stored).addAdditionalProperties(property.getName(), property.getValue()));
			}
			if (carried.getAtSchemaLocation() != null) {
				((Entity) stored).setAtSchemaLocation(carried.getAtSchemaLocation());
			}
			merge(stored, partial, ProductSpecification.class, ProductSpecification::getProductSpecCharacteristic,
					ProductSpecification::setProductSpecCharacteristic);
			merge(stored, partial, ServiceSpecification.class, ServiceSpecification::getSpecCharacteristic,
					ServiceSpecification::setSpecCharacteristic);
		}

		private static <T, V> void merge(Object stored, Object partial, Class<T> type,
				Function<T, V> getter, BiConsumer<T, V> setter) {
			if (type.isInstance(partial) && getter.apply(type.cast(partial)) != null) {
				setter.accept(type.cast(stored), getter.apply(type.cast(partial)));
			}
		}
	}
}
