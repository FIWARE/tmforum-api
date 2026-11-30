package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.json.JsonMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests that every factory keeps its source, that fail-open flips only the decisions that take it, and that a decision
 * survives the JSON round trip a cache needs.
 */
class AccessDecisionTest {

	private static final String POLICY_UID = "urn:uuid:7e4c2f1a-0b8d-4c3e-9f6a-1d2b3c4d5e6f";
	private static final String FAILURE_REASON = "PDP did not answer within PT2S";
	private static final String UNREADABLE_REASON = "accessPolicy: the policy has no odrl:uid";
	private static final String POLICY_REASON = "Constraint not satisfied";
	private static final String UNRENDERABLE_REASON = "no policy resource view for Offering";

	private static ApplicationContext context;
	private static JsonMapper jsonMapper;

	@BeforeAll
	static void startContext() {
		context = ApplicationContext.run(ValidationRequestSerializationTest.DEPLOYED_JACKSON_CONFIGURATION);
		jsonMapper = context.getBean(JsonMapper.class);
	}

	@AfterAll
	static void stopContext() {
		context.close();
	}

	private static Stream<Arguments> factories() {
		return Stream.of(
				Arguments.of(AccessDecision.policy(true, null, POLICY_UID), AccessDecision.Source.POLICY, true, POLICY_UID),
				Arguments.of(AccessDecision.policy(false, POLICY_REASON, POLICY_UID), AccessDecision.Source.POLICY, false,
						POLICY_UID),
				Arguments.of(AccessDecision.failure(POLICY_UID, FAILURE_REASON, true), AccessDecision.Source.PDP_FAILURE,
						true, POLICY_UID),
				Arguments.of(AccessDecision.failure(POLICY_UID, FAILURE_REASON, false), AccessDecision.Source.PDP_FAILURE,
						false, POLICY_UID),
				Arguments.of(AccessDecision.unreadable(POLICY_UID, UNREADABLE_REASON, true),
						AccessDecision.Source.UNREADABLE_POLICY, true, POLICY_UID),
				Arguments.of(AccessDecision.unreadable(POLICY_UID, UNREADABLE_REASON, false),
						AccessDecision.Source.UNREADABLE_POLICY, false, POLICY_UID),
				// these two take no fail-open: PolicyEnforcingEntityRepositoryTest checks fail-open leaves them alone
				Arguments.of(AccessDecision.entityUnrenderable(UNRENDERABLE_REASON),
						AccessDecision.Source.ENTITY_UNRENDERABLE, false, null),
				Arguments.of(AccessDecision.defaultDecision(true), AccessDecision.Source.DEFAULT, true, null),
				Arguments.of(AccessDecision.defaultDecision(false), AccessDecision.Source.DEFAULT, false, null));
	}

	@ParameterizedTest(name = "{1} permitted={2}")
	@MethodSource("factories")
	void factoryKeepsItsSource(AccessDecision decision, AccessDecision.Source source, boolean permitted,
			String policyUid) {
		assertEquals(source, decision.source());
		assertEquals(permitted, decision.permitted());
		assertEquals(policyUid, decision.policyUid());
	}

	private static Stream<Arguments> decisions() {
		return Stream.of(
				Arguments.of(AccessDecision.policy(true, null, POLICY_UID)),
				Arguments.of(AccessDecision.policy(false, POLICY_REASON, POLICY_UID)),
				Arguments.of(AccessDecision.failure(POLICY_UID, FAILURE_REASON, true)),
				Arguments.of(AccessDecision.failure(null, FAILURE_REASON, false)),
				Arguments.of(AccessDecision.unreadable(null, UNREADABLE_REASON, true)),
				Arguments.of(AccessDecision.entityUnrenderable(UNRENDERABLE_REASON)),
				Arguments.of(AccessDecision.defaultDecision(false)));
	}

	@ParameterizedTest
	@MethodSource("decisions")
	void roundTripsThroughJson(AccessDecision decision) throws IOException {
		assertEquals(decision, jsonMapper.readValue(jsonMapper.writeValueAsBytes(decision), AccessDecision.class));
	}
}
