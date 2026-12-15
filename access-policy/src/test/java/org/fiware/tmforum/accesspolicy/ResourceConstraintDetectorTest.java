package org.fiware.tmforum.accesspolicy;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.text.ParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the detector that decides whether a cached decision may be shared across resources; a wrong {@code false}
 * would leak one resource's verdict to another.
 */
class ResourceConstraintDetectorTest {

	private static final String TMF_NAMESPACE = "https://www.tmforum.org/ns/odrl#";
	private static final String VC_NAMESPACE = AccessPolicyProperties.DEFAULT_VC_NAMESPACE;
	private static final ResourceConstraintDetector DETECTOR = new ResourceConstraintDetector(
			ResourceConstraintDetector.Vocabulary.DEFAULTS);
	private static final String INLINE_CONTEXT = """
			"@context": [ "http://www.w3.org/ns/odrl.jsonld",
			  { "vc": "https://w3id.org/fiware/dsc/vc#", "dspace": "https://w3id.org/dspace/2024/1/" } ]""";

	private static String permission(String constraint) {
		return """
				{ %s, "@type": "Offer", "odrl:uid": "urn:policy:1",
				  "permission": [ { "action": "read", "dspace:scope": "catalog", "constraint": %s } ] }"""
				.formatted(INLINE_CONTEXT, constraint);
	}

	private static String leftOperand(String operand) {
		return permission("""
				{ "leftOperand": %s, "operator": "odrl:eq", "rightOperand": "DE" }""".formatted(operand));
	}

	private static Map<String, Object> parse(String json) {
		try {
			return JSONObjectUtils.parse(json);
		} catch (ParseException e) {
			throw new IllegalArgumentException(json, e);
		}
	}

	private static Stream<Arguments> policies() {
		return Stream.of(
				Arguments.of("UC-1 compact", leftOperand("\"vc:country\""), false),
				Arguments.of("UC-1 expanded", """
						{ "@id": "urn:policy:1",
						  "http://www.w3.org/ns/odrl/2/permission": [ {
						    "http://www.w3.org/ns/odrl/2/action": [ { "@id": "http://www.w3.org/ns/odrl/2/read" } ],
						    "https://w3id.org/dspace/2024/1/scope": [ { "@value": "catalog" } ],
						    "http://www.w3.org/ns/odrl/2/constraint": [ {
						      "http://www.w3.org/ns/odrl/2/leftOperand": [ { "@id": "%scountry" } ],
						      "http://www.w3.org/ns/odrl/2/operator": [ { "@id": "http://www.w3.org/ns/odrl/2/isAnyOf" } ],
						      "http://www.w3.org/ns/odrl/2/rightOperand": [ { "@value": "DE" } ] } ] } ] }"""
						.formatted(VC_NAMESPACE), false),
				Arguments.of("odrl:spatial", leftOperand("\"odrl:spatial\""), false),
				Arguments.of("UC-2 dspace:membershipType under the dspace context", """
						{ "@context": [ "http://www.w3.org/ns/odrl.jsonld", "https://w3id.org/dspace/2024/1/context.json" ],
						  "@type": "Offer", "odrl:uid": "urn:policy:2",
						  "permission": [ { "action": "use", "dspace:scope": "contract.negotiation",
						    "constraint": { "leftOperand": "dspace:membershipType", "operator": "eq",
						                    "rightOperand": "FullMember" } } ] }""", false),
				Arguments.of("UC-6 nested odrl:leftOperand by @id", """
						{ "@context": { "odrl": "http://www.w3.org/ns/odrl/2/", "vc": "https://w3id.org/fiware/dsc/vc#" },
						  "odrl:permission": { "odrl:constraint": {
						    "odrl:leftOperand": { "@id": "vc:country" }, "odrl:rightOperand": "DE" } } }""", false),
				Arguments.of("cred prefix bound to the vc namespace", """
						{ "@context": { "cred": "https://w3id.org/fiware/dsc/vc#" },
						  "permission": [ { "constraint": { "leftOperand": "cred:country", "rightOperand": "DE" } } ] }""",
						false),
				Arguments.of("no constraint at all", """
						{ %s, "permission": [ { "action": "read", "assignee": "did:web:partner" } ] }"""
						.formatted(INLINE_CONTEXT), false),
				Arguments.of("inline typed compact IRI terms", """
						{ "@context": { "odrl": "http://www.w3.org/ns/odrl/2/", "vc": "https://w3id.org/fiware/dsc/vc#",
						                "odrl:leftOperand": { "@type": "@id" }, "odrl:action": { "@type": "@id" } },
						  "odrl:permission": { "odrl:action": "odrl:read", "odrl:constraint": {
						    "odrl:leftOperand": "vc:country", "odrl:rightOperand": "DE" } } }""", false),
				Arguments.of("UC-3 refinement on the target", """
						{ "@context": { "odrl": "http://www.w3.org/ns/odrl/2/", "dspace": "https://w3id.org/dspace/2024/1/" },
						  "odrl:permission": {
						    "odrl:assignee": { "@id": "did:web:fancy-marketplace.biz" },
						    "odrl:target": { "@type": "odrl:AssetCollection", "odrl:refinement": { "odrl:and": [
						      { "odrl:leftOperand": "tmf:resource", "odrl:rightOperand": "catalog" },
						      { "odrl:leftOperand": "tmf:resourceId", "odrl:rightOperand": "urn:ngsi-ld:Catalog:p" } ] } },
						    "dspace:scope": "catalog" } }""", true),
				Arguments.of("plain odrl:target id", """
						{ "odrl:permission": { "odrl:target": "urn:ngsi-ld:Catalog:p", "odrl:action": "read" } }""", true),
				Arguments.of("expanded target key", """
						{ "http://www.w3.org/ns/odrl/2/permission": [ {
						    "http://www.w3.org/ns/odrl/2/target": [ { "@id": "urn:ngsi-ld:Catalog:p" } ] } ] }""", true),
				Arguments.of("tmf:relatedParty in a permission constraint", leftOperand("\"tmf:relatedParty\""), true),
				Arguments.of("expanded unknown tmf operand",
						leftOperand("\"%sproductSpecification\"".formatted(TMF_NAMESPACE)), true),
				Arguments.of("aliased tmf prefix", """
						{ "@context": { "t": "%s" },
						  "permission": [ { "constraint": { "leftOperand": "t:catalog", "rightOperand": "c" } } ] }"""
						.formatted(TMF_NAMESPACE), true),
				Arguments.of("vc rebound to the tmf namespace", """
						{ "@context": { "vc": "%s" },
						  "permission": [ { "constraint": { "leftOperand": "vc:country", "rightOperand": "DE" } } ] }"""
						.formatted(TMF_NAMESPACE), true),
				Arguments.of("prefix bound twice", """
						{ "@context": { "cred": "https://w3id.org/fiware/dsc/vc#" },
						  "permission": [ { "@context": { "cred": "%s" },
						    "constraint": { "leftOperand": "cred:country", "rightOperand": "DE" } } ] }"""
						.formatted(TMF_NAMESPACE), true),
				Arguments.of("compact IRI redefined as a term", """
						{ "@context": { "vc:country": "%scatalog" },
						  "permission": [ { "constraint": { "leftOperand": "vc:country", "rightOperand": "DE" } } ] }"""
						.formatted(TMF_NAMESPACE), true),
				Arguments.of("term aliasing odrl:target", """
						{ "@context": { "odrl": "http://www.w3.org/ns/odrl/2/", "asset": "odrl:target" },
						  "permission": [ { "asset": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("inheritFrom a parent policy", """
						{ "inheritFrom": "urn:policy:parent", "permission": [ { "action": "read" } ] }""", true),
				Arguments.of("prefix splitting the odrl:target IRI", """
						{ "@context": { "ot": "http://www.w3.org/ns/odrl/2/tar" },
						  "permission": [ { "ot:get": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("term aliasing a split-prefix target", """
						{ "@context": { "ot": "http://www.w3.org/ns/odrl/2/tar", "asset": "ot:get" },
						  "permission": [ { "asset": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("prefix chained through a default prefix", """
						{ "@context": { "o": "odrl:", "asset": "o:target" },
						  "permission": [ { "asset": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("@vocab splitting the odrl:target IRI", """
						{ "@context": { "@vocab": "http://www.w3.org/ns/odrl/2/tar" },
						  "permission": [ { "get": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("any inline @vocab", """
						{ "@context": [ { "@vocab": "http://www.w3.org/ns/odrl/2/" },
						                { "vc": "https://w3id.org/fiware/dsc/vc#" } ],
						  "permission": [ { "constraint": { "leftOperand": "vc:country", "rightOperand": "DE" } } ] }""",
						true),
				Arguments.of("key term with a @reverse definition", """
						{ "@context": { "asset": { "@reverse": "http://www.w3.org/ns/odrl/2/target" } },
						  "permission": [ { "asset": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("cyclic term definitions", """
						{ "@context": { "a": "b:x", "b": "a:y" }, "permission": [ { "a": "urn:ngsi-ld:Catalog:p" } ] }""",
						true),
				Arguments.of("unknown remote context without constraints", """
						{ "@context": [ "http://www.w3.org/ns/odrl.jsonld", "https://example.org/context.jsonld" ],
						  "permission": [ { "action": "read", "asset": "urn:ngsi-ld:Catalog:p" } ] }""", true),
				Arguments.of("unbound prefix", leftOperand("\"foo:country\""), true),
				Arguments.of("bare term", leftOperand("\"country\""), true),
				Arguments.of("vc:country under an unknown remote context", """
						{ "@context": [ "http://www.w3.org/ns/odrl.jsonld", "https://example.org/context.jsonld" ],
						  "permission": [ { "constraint": { "leftOperand": "vc:country", "rightOperand": "DE" } } ] }""",
						true),
				Arguments.of("vc:country under an unknown @import", """
						{ "@context": { "@import": "https://example.org/context.jsonld" },
						  "permission": [ { "constraint": { "leftOperand": "vc:country", "rightOperand": "DE" } } ] }""",
						true),
				Arguments.of("subject-side next to a tmf operand inside an and", permission("""
						{ "and": [ { "leftOperand": "vc:country", "operator": "odrl:eq", "rightOperand": "DE" },
						           { "leftOperand": "tmf:catalog", "operator": "odrl:eq", "rightOperand": "c" } ] }"""),
						true),
				Arguments.of("tmf operand in a prohibition duty", """
						{ "prohibition": [ { "duty": [ { "constraint": [
						  { "leftOperand": "tmf:category", "rightOperand": "x" } ] } ] } ] }""", true),
				Arguments.of("rightOperandReference", permission("""
						{ "leftOperand": "vc:country", "operator": "odrl:eq", "rightOperandReference": "urn:ref" }"""),
						true),
				Arguments.of("leftOperand as a number", leftOperand("42"), true),
				Arguments.of("leftOperand as a @value object", leftOperand("{ \"@value\": \"vc:country\" }"), true),
				Arguments.of("leftOperand as a two-element list", leftOperand("[ \"vc:country\", \"tmf:catalog\" ]"),
						true),
				Arguments.of("vc namespace itself", leftOperand("\"%s\"".formatted(VC_NAMESPACE)), true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("policies")
	void detectsResourceConstraints(String description, String policy, boolean expected) {
		assertEquals(expected, DETECTOR.constrainsResource(parse(policy)));
	}

	@Test
	void treatsANullPolicyAsResourceConstrained() {
		assertTrue(DETECTOR.constrainsResource(null));
		assertTrue(DETECTOR.constrainsResourceFor(null, PolicyAction.USE));
	}

	private static final String SUBJECT_CONSTRAINT = """
			{ "leftOperand": "vc:country", "operator": "odrl:eq", "rightOperand": "DE" }""";
	private static final String OWNER_CLAUSE = """
			{ "leftOperand": "tmf:relatedParty", "operator": "odrl:eq", "rightOperand": "provider" }""";
	private static final String SCOPE_REFINEMENT_TARGET = """
			"target": { "@type": "AssetCollection", "refinement": {
			  "leftOperand": "dspace:scope", "operator": "eq", "rightOperand": "catalog" } }""";

	private static String rule(String action, String constraint) {
		return """
				{ %s"constraint": %s }""".formatted(action == null ? "" : "\"action\": %s, ".formatted(action),
				constraint);
	}

	private static String rulesWith(String policyLevel, String... permissions) {
		return """
				{ %s, "@type": "Offer", "odrl:uid": "urn:policy:1", %s"permission": [ %s ] }"""
				.formatted(INLINE_CONTEXT, policyLevel, String.join(", ", permissions));
	}

	private static String rules(String... permissions) {
		return rulesWith("", permissions);
	}

	private static Stream<Arguments> actionScopedPolicies() {
		String readOwner = rule("\"read\"", OWNER_CLAUSE);
		String useSubject = rule("\"use\"", SUBJECT_CONSTRAINT);
		return Stream.of(
				Arguments.of("read-only subject policy", rules(rule("\"read\"", SUBJECT_CONSTRAINT)),
						PolicyAction.USE, false),
				Arguments.of("read owner clause, subject-only use rule", rules(readOwner, useSubject),
						PolicyAction.USE, false),
				Arguments.of("read owner clause at read", rules(readOwner, useSubject), PolicyAction.READ, true),
				Arguments.of("dspace:scope target refinement on a read rule",
						rules("{ \"action\": \"read\", %s }".formatted(SCOPE_REFINEMENT_TARGET), useSubject),
						PolicyAction.USE, false),
				Arguments.of("use owner clause", rules(rule("\"use\"", OWNER_CLAUSE)), PolicyAction.USE, true),
				Arguments.of("odrl:use owner clause", rules(rule("\"odrl:use\"", OWNER_CLAUSE)),
						PolicyAction.USE, true),
				Arguments.of("expanded use owner clause",
						rules(rule("\"http://www.w3.org/ns/odrl/2/use\"", OWNER_CLAUSE)), PolicyAction.USE, true),
				Arguments.of("owner clause without action", rules(rule(null, OWNER_CLAUSE)), PolicyAction.USE, true),
				Arguments.of("owner clause under an object action",
						rules(rule("{ \"@id\": \"odrl:read\" }", OWNER_CLAUSE)), PolicyAction.USE, true),
				Arguments.of("owner clause under an array action", rules(rule("[ \"read\" ]", OWNER_CLAUSE)),
						PolicyAction.USE, true),
				Arguments.of("read owner clause in a prohibition", """
						{ %s, "permission": [ %s ], "prohibition": [ %s ] }"""
						.formatted(INLINE_CONTEXT, useSubject, readOwner), PolicyAction.USE, false),
				Arguments.of("use owner clause in an obligation", """
						{ %s, "permission": [ %s ], "obligation": [ %s ] }"""
						.formatted(INLINE_CONTEXT, useSubject, rule("\"use\"", OWNER_CLAUSE)),
						PolicyAction.USE, true),
				Arguments.of("policy-level target", rulesWith("\"target\": \"urn:ngsi-ld:Catalog:p\", ",
						rule("\"read\"", SUBJECT_CONSTRAINT)), PolicyAction.USE, true),
				Arguments.of("rule that is not an object", rules("\"urn:rule\""), PolicyAction.USE, true),
				Arguments.of("untrusted remote context", """
						{ "@context": "https://example.org/context.jsonld",
						  "permission": [ %s ] }""".formatted(readOwner), PolicyAction.USE, true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("actionScopedPolicies")
	void detectsResourceConstraintsOfTheActionsRules(String description, String policy, PolicyAction action,
			boolean expected) {
		assertEquals(expected, DETECTOR.constrainsResourceFor(parse(policy), action));
	}

	private static Stream<Arguments> refusedAtUse() {
		String readOwner = rule("\"read\"", OWNER_CLAUSE);
		String useSubject = rule("\"use\"", SUBJECT_CONSTRAINT);
		return Stream.of(
				Arguments.of("subject-only rules", rules(useSubject), false, false),
				Arguments.of("read owner clause", rules(readOwner, useSubject), true, false),
				Arguments.of("use owner clause", rules(rule("\"use\"", OWNER_CLAUSE)), true, true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("refusedAtUse")
	void refusesAtUseByTheConfiguredActionMatching(String description, String policy, boolean refusedByDefault,
			boolean refusedWhenMatchingAction) {
		assertEquals(refusedByDefault, ResourceConstraintDetector.refusedAtUse(parse(policy), false,
				ResourceConstraintDetector.Vocabulary.DEFAULTS));
		assertEquals(refusedWhenMatchingAction, ResourceConstraintDetector.refusedAtUse(parse(policy), true,
				ResourceConstraintDetector.Vocabulary.DEFAULTS));
	}

	private static Stream<Arguments> applicableRuleCounts() {
		return Stream.of(
				Arguments.of("read and use", rules(rule("\"read\"", SUBJECT_CONSTRAINT),
						rule("\"use\"", SUBJECT_CONSTRAINT)), PolicyAction.USE, 1),
				Arguments.of("read and use at read", rules(rule("\"read\"", SUBJECT_CONSTRAINT),
						rule("\"odrl:use\"", SUBJECT_CONSTRAINT)), PolicyAction.READ, 1),
				Arguments.of("action-less", rules(rule(null, SUBJECT_CONSTRAINT)), PolicyAction.READ, 1),
				Arguments.of("only another action", rules(rule("\"read\"", SUBJECT_CONSTRAINT)),
						PolicyAction.USE, 0));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("applicableRuleCounts")
	void keepsTheRulesThatCanApply(String description, String policy, PolicyAction action, int expected) {
		assertEquals(expected, ResourceConstraintDetector.applicableRules(parse(policy), action,
				ResourceConstraintDetector.Vocabulary.DEFAULTS).size());
	}

	private static final String CLAIMS_NAMESPACE = "https://example.org/claims#";
	private static final String CLAIMS_TIER = CLAIMS_NAMESPACE + "tier";
	private static final String ODRL_SPATIAL = "odrl:spatial";
	private static final String ODRL_PREFIX = "o";
	private static final String USE_RULE = "urn:rule:use";
	private static final String READ_RULE = "urn:rule:read";

	private static ResourceConstraintDetector.Vocabulary vocabulary(
			Consumer<AccessPolicyProperties.ResourceConstraints> configure) {
		AccessPolicyProperties.ResourceConstraints configuration = new AccessPolicyProperties.ResourceConstraints();
		configure.accept(configuration);
		return ResourceConstraintDetector.Vocabulary.of(configuration);
	}

	private static String contextFreeOperand(String operand) {
		return """
				{ "permission": [ { "action": "read",
				  "constraint": { "leftOperand": "%s", "rightOperand": "DE" } } ] }""".formatted(operand);
	}

	private static Stream<Arguments> configuredVocabularies() {
		return Stream.of(
				Arguments.of("a configured operand is subject-side",
						vocabulary(c -> c.setSubjectSideOperands(Set.of(CLAIMS_TIER))), CLAIMS_TIER, true, false),
				Arguments.of("a configured namespace is subject-side",
						vocabulary(c -> c.setSubjectSideNamespaces(Set.of(CLAIMS_NAMESPACE))), CLAIMS_TIER, true,
						false),
				Arguments.of("a removed default operand is resource-side again",
						vocabulary(c -> c.setSubjectSideOperands(Set.of())), ODRL_SPATIAL, false, true),
				Arguments.of("a removed default namespace is resource-side again",
						vocabulary(c -> c.setSubjectSideNamespaces(Set.of())), "vc:country", false, true),
				Arguments.of("a configured prefix expands", vocabulary(c -> {
					c.setPrefixes(Map.of("claims", CLAIMS_NAMESPACE));
					c.setSubjectSideOperands(Set.of(CLAIMS_TIER));
				}), "claims:tier", true, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("configuredVocabularies")
	void readsOperandsWithTheConfiguredVocabulary(String description, ResourceConstraintDetector.Vocabulary configured,
			String operand, boolean byDefault, boolean expected) {
		Map<String, Object> policy = parse(contextFreeOperand(operand));
		assertEquals(byDefault, DETECTOR.constrainsResource(policy));
		assertEquals(expected, new ResourceConstraintDetector(configured).constrainsResource(policy));
	}

	private static Stream<Arguments> unboundActionPrefixes() {
		return Stream.of(
				Arguments.of("odrl:use", "odrl:use"),
				Arguments.of("odrl:read", "odrl:read"),
				Arguments.of("an unbound prefix", "ex:order"));
	}

	@ParameterizedTest(name = "{0} under a prefix table without odrl may be use")
	@MethodSource("unboundActionPrefixes")
	void keepsAnActionWhosePrefixIsUnbound(String description, String actionName) {
		Map<String, Object> policy = parse("""
				{ "permission": [ { "action": "%s", "target": "urn:ngsi-ld:ProductOffering:o" } ] }"""
				.formatted(actionName));
		ResourceConstraintDetector detector = new ResourceConstraintDetector(
				vocabulary(c -> c.setPrefixes(Map.of("claims", CLAIMS_NAMESPACE))));
		assertTrue(detector.constrainsResourceFor(policy, PolicyAction.USE));
	}

	private static String twoRules(String context, String permissionKey, String actionKey, String use, String read) {
		return """
				{ %s"%s": [ { "@id": "%s", "%s": "%s" }, { "@id": "%s", "%s": "%s" } ] }"""
				.formatted(context, permissionKey, USE_RULE, actionKey, use, READ_RULE, actionKey, read);
	}

	private static Stream<Arguments> actionSpellings() {
		String odrl = ResourceConstraintDetector.ODRL_NAMESPACE;
		ResourceConstraintDetector.Vocabulary prefixed = vocabulary(c -> c.setPrefixes(Map.of(ODRL_PREFIX, odrl)));
		String prefix = ODRL_PREFIX + ":";
		List<Arguments> spellings = List.of(
				Arguments.of("compact", twoRules("", "permission", "action", "use", "read"),
						ResourceConstraintDetector.Vocabulary.DEFAULTS, false),
				Arguments.of("configured prefix", twoRules("", prefix + "permission", prefix + "action",
						prefix + "use", prefix + "read"), prefixed, false),
				Arguments.of("expanded", twoRules("", odrl + "permission", odrl + "action", odrl + "use",
						odrl + "read"), ResourceConstraintDetector.Vocabulary.DEFAULTS, false),
				Arguments.of("trusted remote ODRL context",
						twoRules("\"@context\": \"%s\", ".formatted(AccessPolicyProperties.DEFAULT_ODRL_CONTEXT),
								"permission", "action", "odrl:use", "odrl:read"),
						ResourceConstraintDetector.Vocabulary.DEFAULTS, false),
				Arguments.of("untrusted remote context",
						twoRules("\"@context\": \"https://example.org/context.jsonld\", ", "permission", "action",
								"use", "read"), ResourceConstraintDetector.Vocabulary.DEFAULTS, true));
		return spellings.stream().flatMap(spelling -> Stream.of(PolicyAction.USE, PolicyAction.READ)
				.map(action -> Arguments.of(spelling.get()[0] + " at " + action.value(), spelling.get()[1],
						spelling.get()[2], action, spelling.get()[3])));
	}

	// an untrusted context could rename any key, so every rule is kept, for the running detector and the migrator alike
	@ParameterizedTest(name = "{0}")
	@MethodSource("actionSpellings")
	void resolvesTheSameRulesWhateverTheSpelling(String description, String policy,
			ResourceConstraintDetector.Vocabulary vocabulary, PolicyAction action, boolean opaque) {
		List<Object> expected = opaque ? List.of(USE_RULE, READ_RULE)
				: List.of(action == PolicyAction.USE ? USE_RULE : READ_RULE);
		List<Object> ids = ResourceConstraintDetector.applicableRules(parse(policy), action, vocabulary).stream()
				.map(rule -> ((Map<?, ?>) rule.body()).get("@id"))
				.map(Object.class::cast)
				.toList();
		assertEquals(expected, ids);
	}
}
