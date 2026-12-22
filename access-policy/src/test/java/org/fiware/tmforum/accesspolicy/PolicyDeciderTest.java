package org.fiware.tmforum.accesspolicy;

import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Two different bodies on one entity: both must permit, and the first denial spares the second PDP call. */
class PolicyDeciderTest {

	private static final String FIRST = "first";
	private static final String SECOND = "second";
	private static final Map<String, Object> FIRST_BODY = Map.of("odrl:uid", FIRST);
	private static final Map<String, Object> SECOND_BODY = Map.of("odrl:uid", SECOND);
	private static final Subject SUBJECT = Subject.of("did:web:consumer", Map.of(), TestTokens.EXPIRY,
			TestTokens.UNVALIDATED_TOKEN);
	private static final ValidationRequest.Resource RESOURCE = new ValidationRequest.Resource("ProductOffering",
			"urn:ngsi-ld:product-offering:1", Map.of());
	private static final String REASON = "test";

	private final DecisionCache decisionCache = mock(DecisionCache.class);
	private final AccessPolicyProperties properties = new AccessPolicyProperties();
	private final PolicyDecider decider = new PolicyDecider(decisionCache, properties);

	private static Stream<Arguments> defaultDecisions() {
		return Stream.of(
				Arguments.of(Decision.ALLOW, null, PolicyAction.READ, true),
				Arguments.of(Decision.ALLOW, null, PolicyAction.USE, true),
				Arguments.of(Decision.ALLOW, Decision.DENY, PolicyAction.READ, true),
				Arguments.of(Decision.ALLOW, Decision.DENY, PolicyAction.USE, false),
				Arguments.of(Decision.DENY, Decision.ALLOW, PolicyAction.READ, false),
				Arguments.of(Decision.DENY, Decision.ALLOW, PolicyAction.USE, true));
	}

	@ParameterizedTest(name = "default {0}, use default {1}, at {2} -> permitted {3}")
	@MethodSource("defaultDecisions")
	void anUngovernedEntityGetsTheDefaultOfItsAction(Decision defaultDecision, Decision useDefault,
			PolicyAction action, boolean expected) {
		properties.setDefaultDecision(defaultDecision);
		properties.setDefaultDecisionUse(useDefault);

		StepVerifier.create(decider.decide(new ResolvedPolicies(Map.of(), List.of()), action, () -> RESOURCE, SUBJECT))
				.assertNext(decision -> assertEquals(expected, decision.permitted()))
				.verifyComplete();
	}

	private static Stream<Arguments> twoBodies() {
		return Stream.of(
				Arguments.of(true, true, true),
				Arguments.of(true, false, false),
				Arguments.of(false, true, false),
				Arguments.of(false, false, false));
	}

	@ParameterizedTest(name = "first {0}, second {1} -> permitted {2}")
	@MethodSource("twoBodies")
	void everyBodyMustPermit(boolean firstPermits, boolean secondPermits, boolean expected) {
		stub(FIRST, FIRST_BODY, firstPermits);
		stub(SECOND, SECOND_BODY, secondPermits);

		StepVerifier.create(decider.decide(twoPolicies(), PolicyAction.USE, () -> RESOURCE, SUBJECT))
				.assertNext(decision -> assertEquals(expected, decision.permitted()))
				.verifyComplete();
	}

	@Test
	void aDenialOnTheFirstBodySparesTheSecondCall() {
		stub(FIRST, FIRST_BODY, false);
		stub(SECOND, SECOND_BODY, true);

		StepVerifier.create(decider.decide(twoPolicies(), PolicyAction.READ, () -> RESOURCE, SUBJECT))
				.assertNext(decision -> assertEquals(FIRST, decision.policyUid()))
				.verifyComplete();
		verify(decisionCache, never()).decide(eq(SECOND), any(), any(), any(), any());
	}

	private void stub(String label, Map<String, Object> body, boolean permitted) {
		when(decisionCache.decide(eq(label), eq(body), any(), any(), any()))
				.thenReturn(Mono.just(AccessDecision.policy(permitted, REASON, label)));
	}

	private static ResolvedPolicies twoPolicies() {
		Map<String, ResolvedPolicy> policies = new LinkedHashMap<>();
		policies.putAll(ResolvedPolicyFixtures.one(FIRST, FIRST_BODY));
		policies.putAll(ResolvedPolicyFixtures.one(SECOND, SECOND_BODY));
		return new ResolvedPolicies(policies, List.of());
	}
}
