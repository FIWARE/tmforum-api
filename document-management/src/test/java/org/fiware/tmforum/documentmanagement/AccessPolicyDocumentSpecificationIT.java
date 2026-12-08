package org.fiware.tmforum.documentmanagement;

import io.github.wistefan.mapping.annotations.AttributeGetter;
import io.github.wistefan.mapping.annotations.AttributeSetter;
import io.github.wistefan.mapping.annotations.AttributeType;
import io.github.wistefan.mapping.annotations.MappingEnabled;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.AccessPolicyTestEnvironment;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.documentmanagement.domain.DocumentSpecification;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.CharacteristicSpecification;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ticket 196 end to end on {@code POST} and {@code PATCH /documentSpecification}: both enter the reference check after
 * an async step ({@code offloadAttachments}, the stored-entity read), so this proves the request still reaches
 * {@code PolicyEnforcingReferenceReadRepository}. A service specification the caller may not read, and a product
 * specification, whose carrier is not on this module's classpath, answer exactly like an unknown id. Uses the real
 * S3 attachment service against the IT cluster's MinIO. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.documentmanagement"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = "s3.enabled", value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyDocumentSpecificationIT extends AbstractApiIT implements TestPropertyProvider {

    private static final String DOCUMENT_SPECIFICATION_PATH = "/documentSpecification";
    private static final String POLICY_FIXTURE = "/access-policy/service-specification-access-policy.json";
    // the odrl:uid of POLICY_FIXTURE
    private static final String ACCESS_POLICY_UID = "https://mp-operation.org/policy/service/document-it/access";
    private static final String IDENTITY = "did:web:a.example.org";
    private static final String TOKEN = AccessPolicyTestEnvironment.token(IDENTITY);
    private static final String STUB_DENY_REASON = "stub: denied by the IT";
    private static final String POLICY_CHARACTERISTIC_NAME = "access";

    // ProductSpecification is governed, but product-shared-models (its carrier) is not on this module's classpath
    private static final String PRODUCT_SPECIFICATION_TYPE = "product-specification";
    private static final String ENTITY_TYPES = String.join(",", DocumentSpecification.TYPE_DOCUMENT_SPECIFICATION,
            ServiceSpecification.TYPE_SERVICE_SPECIFICATION, PRODUCT_SPECIFICATION_TYPE);

    private static final String TARGET_NAME = "AP-196 patch target";
    private static final String CREATED_NAME = "AP-196 created";
    private static final String SERVICE_SPECIFICATION_NAME = "AP-196 service specification";
    private static final String PRODUCT_SPECIFICATION_NAME = "AP-196 product specification";
    private static final String RELATIONSHIP_TYPE = "dependency";
    private static final String ATTACHMENT_NAME = "ap-196.txt";
    private static final String ATTACHMENT_MIME_TYPE = "text/plain";
    private static final String ATTACHMENT_CONTENT = Base64.getEncoder()
            .encodeToString("AP-196 attachment".getBytes(StandardCharsets.UTF_8));

    private static final String ID = "id";
    private static final String NAME = "name";
    private static final String REFERRED_TYPE = "@referredType";
    private static final String RELATIONSHIP_TYPE_FIELD = "relationshipType";
    private static final String ENTITY_SPEC_RELATIONSHIP = "entitySpecRelationship";
    private static final String ATTACHMENT = "attachment";
    private static final String MIME_TYPE = "mimeType";
    private static final String CONTENT = "content";
    private static final String MESSAGE = "message";

    // a POST names its random new id in the 400, so the bodies are compared with both ids replaced
    private static final String REFERENCE_PLACEHOLDER = "<reference>";
    private static final String DOCUMENT_SPECIFICATION_PLACEHOLDER = "<document-specification>";
    private static final Pattern DOCUMENT_SPECIFICATION_ID = Pattern.compile(
            Pattern.quote("urn:ngsi-ld:" + DocumentSpecification.TYPE_DOCUMENT_SPECIFICATION + ":") + "[0-9a-fA-F-]+");

    /** The write under test, with or without an inline attachment, so both offloadAttachments paths run. */
    enum Operation {
        POST_WITHOUT_ATTACHMENT(false, false),
        POST_WITH_ATTACHMENT(false, true),
        PATCH_WITHOUT_ATTACHMENT(true, false),
        PATCH_WITH_ATTACHMENT(true, true);

        private final boolean patch;
        private final boolean withAttachment;

        Operation(boolean patch, boolean withAttachment) {
            this.patch = patch;
            this.withAttachment = withAttachment;
        }

        HttpStatus success() {
            return patch ? HttpStatus.OK : HttpStatus.CREATED;
        }
    }

    private AccessPolicyTestEnvironment environment;

    // field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
    @Inject
    @Client("/")
    private HttpClient httpClient;
    @Inject
    private ObjectMapper jsonMapper;
    @Inject
    private CacheManager<Object> cacheManager;
    // the policy decorators pass through outside a request, so the test thread reads and writes unfiltered
    @Inject
    private EntityRepository entityRepository;
    @Inject
    private ReferenceReadRepository referenceReadRepository;

    public AccessPolicyDocumentSpecificationIT() {
        super(null, null, null);
    }

    @Override
    protected String getEntityType() {
        return ENTITY_TYPES;
    }

    @Override
    public Map<String, String> getProperties() {
        environment = AccessPolicyTestEnvironment.start();
        return environment.properties();
    }

    @AfterAll
    public void stopEnvironment() {
        environment.close();
    }

    /** No verdict cached by an earlier test, so every test counts its own PDP calls. */
    @BeforeEach
    public void resetDecisions() {
        cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
        pdp().reset();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Operation.class)
    public void hiddenServiceSpecificationAnswersLikeAnUnknownId(Operation operation) {
        pdp().deny(ACCESS_POLICY_UID, IDENTITY, STUB_DENY_REASON);
        String targetId = createTarget();
        String hiddenId = createServiceSpecification();
        assertStored(hiddenId, ServiceSpecification.TYPE_SERVICE_SPECIFICATION);
        Map<String, JsonNode> before = storedSpecifications();

        HttpResponse<String> hidden = write(operation, targetId, hiddenId,
                ServiceSpecification.TYPE_SERVICE_SPECIFICATION);

        assertEquals(HttpStatus.BAD_REQUEST, hidden.getStatus(), hidden.body());
        assertEquals(before, storedSpecifications(), "A rejected write must not be stored.");
        assertTrue(pdp().requestCount(ACCESS_POLICY_UID, IDENTITY) >= 1,
                "The hidden service specification must be decided for the caller.");
        assertTrue(pdp().forwardedEntityIds(ACCESS_POLICY_UID, IDENTITY).contains(hiddenId),
                "The PDP must see the hidden service specification.");
        assertLikeUnknownId(operation, targetId, hidden, hiddenId, ServiceSpecification.TYPE_SERVICE_SPECIFICATION,
                before);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Operation.class)
    public void permittedServiceSpecificationValidates(Operation operation) {
        pdp().permit(ACCESS_POLICY_UID, IDENTITY);
        String targetId = createTarget();
        String permittedId = createServiceSpecification();

        HttpResponse<String> response = write(operation, targetId, permittedId,
                ServiceSpecification.TYPE_SERVICE_SPECIFICATION);

        assertEquals(operation.success(), response.getStatus(), response.body());
        assertEquals(permittedId, body(response).get(ENTITY_SPEC_RELATIONSHIP).get(0).get(ID).asString(),
                "The permitted relationship must be stored.");
        assertTrue(pdp().requestCount(ACCESS_POLICY_UID, IDENTITY) >= 1,
                "The permitted service specification must be decided for the caller.");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Operation.class)
    public void productSpecificationWithoutCarrierAnswersLikeAnUnknownId(Operation operation) {
        String targetId = createTarget();
        String productSpecificationId = createProductSpecification();
        assertStored(productSpecificationId, PRODUCT_SPECIFICATION_TYPE);
        Map<String, JsonNode> before = storedSpecifications();

        HttpResponse<String> response = write(operation, targetId, productSpecificationId,
                PRODUCT_SPECIFICATION_TYPE);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatus(), response.body());
        assertEquals(before, storedSpecifications(), "A rejected write must not be stored.");
        assertEquals(0, pdp().requestCount(), "A type without a carrier here is dropped without asking the PDP.");
        assertLikeUnknownId(operation, targetId, response, productSpecificationId, PRODUCT_SPECIFICATION_TYPE, before);
    }

    /** Sends the same write naming an unknown id of {@code type} and compares both 400s with the ids replaced. */
    private void assertLikeUnknownId(Operation operation, String targetId, HttpResponse<String> rejected,
            String referenceId, String type, Map<String, JsonNode> before) {
        String unknownId = "urn:ngsi-ld:" + type + ":" + UUID.randomUUID();

        HttpResponse<String> unknown = write(operation, targetId, unknownId, type);

        assertEquals(HttpStatus.BAD_REQUEST, unknown.getStatus(), unknown.body());
        assertEquals(before, storedSpecifications(), "A write naming an unknown id must not be stored.");
        assertTrue(body(unknown).get(MESSAGE).asString().contains(unknownId),
                "The 400 must name the unresolved reference: " + unknown.body());
        assertEquals(normalized(unknown, unknownId), normalized(rejected, referenceId),
                "The reference must answer exactly like an unknown id.");
    }

    /**
     * Posts, or patches {@code targetId}, with one relationship to {@code referenceId}. ReferenceValidationService
     * matches {@code @referredType} against the stored type, so it is the NGSI-LD type, not the TMForum name.
     */
    private HttpResponse<String> write(Operation operation, String targetId, String referenceId, String referredType) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        if (!operation.patch) {
            body.put(NAME, CREATED_NAME);
        }
        body.putArray(ENTITY_SPEC_RELATIONSHIP).addObject()
                .put(ID, referenceId)
                .put(REFERRED_TYPE, referredType)
                .put(RELATIONSHIP_TYPE_FIELD, RELATIONSHIP_TYPE);
        if (operation.withAttachment) {
            body.putArray(ATTACHMENT).addObject()
                    .put(NAME, ATTACHMENT_NAME)
                    .put(MIME_TYPE, ATTACHMENT_MIME_TYPE)
                    .put(CONTENT, ATTACHMENT_CONTENT);
        }
        MutableHttpRequest<String> request = operation.patch
                ? HttpRequest.PATCH(DOCUMENT_SPECIFICATION_PATH + "/" + targetId, body.toString())
                : HttpRequest.POST(DOCUMENT_SPECIFICATION_PATH, body.toString());
        return exchange(request.bearerAuth(TOKEN));
    }

    /** A document specification without attachments, so a rejected patch has no stored S3 object to orphan. */
    private String createTarget() {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put(NAME, TARGET_NAME);
        HttpResponse<String> response = exchange(
                HttpRequest.POST(DOCUMENT_SPECIFICATION_PATH, body.toString()).bearerAuth(TOKEN));
        assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
        return body(response).get(ID).asString();
    }

    /** Stores a service specification carrying the IT's access policy, through the repository. */
    private String createServiceSpecification() {
        CharacteristicValueSpecification value = new CharacteristicValueSpecification();
        value.setIsDefault(true);
        value.setTmfValue(policy());
        CharacteristicSpecification characteristic = new CharacteristicSpecification();
        characteristic.setName(POLICY_CHARACTERISTIC_NAME);
        characteristic.setValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
        characteristic.setCharacteristicValueSpecification(List.of(value));
        ServiceSpecification specification = new ServiceSpecification(UUID.randomUUID().toString());
        specification.setName(SERVICE_SPECIFICATION_NAME);
        specification.setSpecCharacteristic(List.of(characteristic));
        entityRepository.createDomainEntity(specification).block();
        return specification.getId().toString();
    }

    private String createProductSpecification() {
        StoredProductSpecification specification = new StoredProductSpecification(UUID.randomUUID().toString());
        specification.setName(PRODUCT_SPECIFICATION_NAME);
        entityRepository.createDomainEntity(specification).block();
        return specification.getId().toString();
    }

    /** Outside a request the reference port is unfiltered: the target exists, so only the policy can hide it. */
    private void assertStored(String id, String type) {
        List<StoredReference> found = referenceReadRepository.findReferences(List.of(id)).collectList().block();
        assertEquals(List.of(type), found.stream().map(StoredReference::type).toList(),
                "The referenced entity must be stored: " + id);
    }

    /** Every stored document specification by id. */
    private Map<String, JsonNode> storedSpecifications() {
        HttpResponse<String> response = exchange(HttpRequest.GET(DOCUMENT_SPECIFICATION_PATH).bearerAuth(TOKEN));
        assertEquals(HttpStatus.OK, response.getStatus(), response.body());
        Map<String, JsonNode> specifications = new HashMap<>();
        body(response).forEach(specification -> specifications.put(specification.get(ID).asString(), specification));
        return specifications;
    }

    private JsonNode normalized(HttpResponse<String> response, String referenceId) {
        String withoutReference = response.body().replace(referenceId, REFERENCE_PLACEHOLDER);
        return jsonMapper.readTree(DOCUMENT_SPECIFICATION_ID.matcher(withoutReference)
                .replaceAll(DOCUMENT_SPECIFICATION_PLACEHOLDER));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> policy() {
        try (InputStream fixture = AccessPolicyDocumentSpecificationIT.class.getResourceAsStream(POLICY_FIXTURE)) {
            if (fixture == null) {
                throw new IllegalStateException("Missing fixture " + POLICY_FIXTURE);
            }
            return jsonMapper.readValue(fixture, Map.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private HttpResponse<String> exchange(HttpRequest<?> request) {
        try {
            return httpClient.toBlocking().exchange(request, String.class);
        } catch (HttpClientResponseException e) {
            // the error body is only readable through getBody; keep status and body for the assertions
            return HttpResponse.<String>status(e.getStatus()).body(e.getResponse().getBody(String.class).orElse(""));
        }
    }

    private JsonNode body(HttpResponse<String> response) {
        return jsonMapper.readTree(response.body());
    }

    private StubPolicyDecisionPoint pdp() {
        return environment.pdp();
    }

    /**
     * A stored product specification. This module has no {@code ProductSpecification} class, since product-shared-models
     * is not on its classpath; id and type are all a reference check reads.
     */
    @MappingEnabled(entityType = PRODUCT_SPECIFICATION_TYPE)
    public static class StoredProductSpecification extends EntityWithId {

        private String name;

        public StoredProductSpecification(String id) {
            super(PRODUCT_SPECIFICATION_TYPE, id);
        }

        @AttributeGetter(value = AttributeType.PROPERTY, targetName = "name")
        public String getName() {
            return name;
        }

        @AttributeSetter(value = AttributeType.PROPERTY, targetName = "name")
        public void setName(String name) {
            this.name = name;
        }
    }
}
