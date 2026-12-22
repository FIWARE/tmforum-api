package org.fiware.tmforum.party;

import io.github.wistefan.mapping.JavaObjectMapper;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.test.annotation.MockBean;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import org.fiware.ngsi.api.EntitiesApiClient;
import org.fiware.ngsi.model.EntityVO;
import org.fiware.tmforum.common.exception.ErrorDetails;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.party.domain.organization.Organization;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins the error responses of the organization delete when the broker fails the removal after the gated read.
 */
@MicronautTest(packages = {"org.fiware.tmforum.party"}, environments = "in-memory",
		contextBuilder = FirstMatchConfigContextBuilder.class)
class OrganizationApiControllerTest {

	private static final String ORGANIZATION_PATH = "/organization/";

	@Inject
	@Client("/")
	HttpClient httpClient;
	@Inject
	EntitiesApiClient entitiesApiClient;
	@Inject
	JavaObjectMapper javaObjectMapper;

	@MockBean(EntitiesApiClient.class)
	EntitiesApiClient entitiesApiClient() {
		return mock(EntitiesApiClient.class);
	}

	/**
	 * The organization delete used to hand-roll its id check and accepted any NGSI-LD id, so it deleted another
	 * endpoint's entity and answered 204 while GET and PATCH on the same URL answered 404.
	 */
	@ParameterizedTest
	@ValueSource(strings = {"urn:ngsi-ld:category:1", "urn:ngsi-ld:individual:1", "not-an-id"})
	void deleteOfAnIdOfAnotherTypeIsNotFound(String id) {
		HttpClientResponseException exception = assertThrows(HttpClientResponseException.class,
				() -> httpClient.toBlocking().exchange(HttpRequest.DELETE(ORGANIZATION_PATH + id),
						Argument.of(String.class), Argument.of(ErrorDetails.class)));

		assertEquals(HttpStatus.NOT_FOUND, exception.getStatus(), "Unexpected status.");
		verify(entitiesApiClient, never()).removeEntityById(any(), any(), any());
	}

	@ParameterizedTest(name = "{0} -> {1}")
	@CsvSource({
			"NOT_FOUND, NOT_FOUND, The requested entity doesn't exist.",
			"INTERNAL_SERVER_ERROR, INTERNAL_SERVER_ERROR, An unexpected error happened."})
	void deleteFails(HttpStatus brokerStatus, HttpStatus expectedStatus, String expectedMessage) {
		String id = "urn:ngsi-ld:" + Organization.TYPE_ORGANIZATION + ":" + UUID.randomUUID();
		EntityVO stored = javaObjectMapper.toEntityVO(new Organization(id));
		when(entitiesApiClient.retrieveEntityById(any(), any(), any(), any(), any(), any()))
				.thenReturn(Mono.just(HttpResponse.ok(stored)));
		when(entitiesApiClient.removeEntityById(any(), any(), any())).thenReturn(Mono.error(
				new HttpClientResponseException(brokerStatus.getReason(), HttpResponse.status(brokerStatus))));

		HttpClientResponseException exception = assertThrows(HttpClientResponseException.class,
				() -> httpClient.toBlocking().exchange(HttpRequest.DELETE(ORGANIZATION_PATH + id),
						Argument.of(String.class), Argument.of(ErrorDetails.class)));

		ErrorDetails details = exception.getResponse().getBody(ErrorDetails.class).orElseThrow();
		assertEquals(expectedStatus, exception.getStatus(), "Unexpected status.");
		assertEquals(expectedStatus.toString(), details.code(), "Unexpected error code.");
		assertEquals(expectedMessage, details.message(), "Unexpected error message.");
	}
}
