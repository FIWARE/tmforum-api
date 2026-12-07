package org.fiware.tmforum.common.exception;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import org.fiware.tmforum.accesspolicy.AccessDecision;
import org.fiware.tmforum.accesspolicy.ContractPolicyDeniedException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContractPolicyDeniedExceptionHandlerTest {

	private static final URI OFFERING_ID = URI.create("urn:ngsi-ld:product-offering:42");
	private static final String POLICY_UID = "https://example.org/policy/contract";
	private static final String NO_POLICY_UID = "none";
	private static final String NO_POLICY_PERMITS = "no contract policy permits it";

	private final ContractPolicyDeniedExceptionHandler handler = new ContractPolicyDeniedExceptionHandler(new TmForumExceptionHandler());

	private static Stream<Arguments> denials() {
		return Stream.of(
				Arguments.of(new ContractPolicyDeniedException(OFFERING_ID, POLICY_UID, AccessDecision.Source.POLICY),
						POLICY_UID),
				Arguments.of(new ContractPolicyDeniedException(OFFERING_ID, null, AccessDecision.Source.DEFAULT),
						NO_POLICY_PERMITS),
				Arguments.of(new ContractPolicyDeniedException(OFFERING_ID, null,
						AccessDecision.Source.ENTITY_UNRENDERABLE), NO_POLICY_PERMITS));
	}

	@ParameterizedTest(name = "{1}")
	@MethodSource("denials")
	void answersForbiddenNamingTheOffering(ContractPolicyDeniedException denial, String expectedPart) {
		HttpResponse<ErrorDetails> response = handler.handle(HttpRequest.POST("/productOrder", ""), denial);

		assertEquals(HttpStatus.FORBIDDEN, response.getStatus());
		String message = response.body().message();
		assertTrue(message.contains(OFFERING_ID.toString()), message);
		assertTrue(message.contains(expectedPart), message);
		assertFalse(message.contains(NO_POLICY_UID + " denies"), "A missing uid is never named as a policy: " + message);
	}
}
