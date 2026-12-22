package org.fiware.tmforum.productcatalog.storage;

import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepository;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.accesspolicy.Subject;
import org.fiware.tmforum.common.configuration.NgsiLdBrokerProperties;
import org.fiware.tmforum.common.exception.QueryException;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.StorageException;
import org.fiware.tmforum.storage.contract.AbstractEntityRepositoryContractTest;
import org.fiware.tmforum.storage.contract.EntityFixture;
import org.fiware.tmforum.storage.contract.KnownDeviation;
import org.fiware.tmforum.storage.contract.QueryFixture;
import org.fiware.tmforum.storage.contract.ReferenceFixture;
import org.fiware.tmforum.storage.contract.UpdateFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the entity port contract through the injected repository with access policies off (the adapter) and on (the
 * policy decorator over a permit-all stub PDP), on every storage. Every call is made inside a request, and both
 * fixture types are governed ({@code Catalog} and the policy-carrying offering reference), so with policies on every
 * contract case goes through the decorator, lists through its page refill.
 */
@ParameterizedClass(name = "access-policy.enabled={0}")
@ValueSource(booleans = {false, true})
public class PolicyEnforcingEntityRepositoryContractIT extends AbstractEntityRepositoryContractTest<Catalog, Category> {

	private static final String PACKAGE = "org.fiware.tmforum.productcatalog";
	// only syntactically checked: the subject is set on the request, so no token is ever validated
	private static final String JWKS_URI = "https://jwks.contract-it.example.org/jwks";
	private static final String ISSUER = "https://issuer.contract-it.example.org";
	private static final String IDENTITY = "did:web:contract-it.example.org";
	private static final String TOKEN = "contract-it-token";
	private static final String FRESH_SUFFIX_SEPARATOR = "-";
	private static final Instant EXPIRES_AT = Instant.parse("2100-01-01T00:00:00Z");
	private static final Subject SUBJECT = Subject.of(IDENTITY, Map.of(), EXPIRES_AT, TOKEN);
	private static final Duration TIMEOUT = Duration.ofMinutes(1);
	private static final String OFFERING_ID_PREFIX = "urn:ngsi-ld:product-offering:";
	private static final int FIRST_OFFSET = 0;
	// one past the single entity the ids select
	private static final int OFFSET_PAST_LAST_MATCH = 1;
	private static final int LIST_LIMIT = 10;

	private static ApplicationContext context;
	private static StubPolicyDecisionPoint pdp;

	@Parameter
	boolean enabled;

	@BeforeParameterizedClassInvocation
	static void start(boolean enabled) {
		// started in both runs, so the off run can assert that it is never called
		pdp = StubPolicyDecisionPoint.start().defaultAnswer(true);
		// micronaut.environments (cache, storage) comes from the failsafe argLine, as for every @MicronautTest
		context = new FirstMatchConfigContextBuilder()
				.packages(PACKAGE)
				.properties(properties(enabled, pdp.url()))
				.start();
	}

	@AfterParameterizedClassInvocation
	static void stop() {
		context.close();
		pdp.close();
	}

	@Override
	protected EntityRepository repository() {
		return new InRequestEntityRepository(context.getBean(EntityRepository.class), SUBJECT);
	}

	@Override
	protected Set<KnownDeviation> knownDeviations() {
		return StorageContractDeviations.of(context.getEnvironment().getActiveNames(),
				context.getBean(NgsiLdBrokerProperties.class).isReplaceOnUpdate());
	}

	@Override
	protected boolean isClientQueryError(Throwable failure) {
		return failure instanceof QueryException;
	}

	@Override
	protected UpdateFixture<Catalog> fixture() {
		return new CatalogFixture();
	}

	@Override
	protected EntityFixture<Category> otherFixture() {
		return new CategoryFixture();
	}

	@Override
	protected List<QueryFixture<?>> queryFixtures() {
		return List.of(new ProductOfferingPriceQueryFixture(), new SubscriptionQueryFixture());
	}

	@Override
	protected Optional<ReferenceFixture<?>> referenceFixture() {
		return Optional.of(offerings());
	}

	// without it, a wiring regression would pass every case as a transparent run
	@Test
	public void repositoryUnderTestMatchesTheFlag() {
		EntityRepository injected = context.getBean(EntityRepository.class);
		EntityRepository adapter = context.getBean(EntityRepository.class,
				Qualifiers.byStereotype(StorageAdapter.class));
		if (enabled) {
			PolicyEnforcingEntityRepository decorator = assertInstanceOf(PolicyEnforcingEntityRepository.class,
					injected, "With the feature on, the decorator must be the injected repository.");
			assertSame(adapter, decorator.getDelegate(), "The decorator must delegate to the adapter.");
		} else {
			assertSame(adapter, injected, "With the feature off, the adapter must be the injected repository.");
		}
	}

	@Test
	public void getOfAPolicyCarryingOfferingConsultsThePdpOnlyWhenEnabled() {
		PolicyCarryingOfferingReferenceFixture offerings = offerings();
		URI id = offerings.newId();
		repository().createDomainEntity(offerings.newEntity(id)).block(TIMEOUT);
		try {
			// the UC-1 decision is cached per subject, not per entity: a shared subject may hit an earlier case's entry
			String suffix = FRESH_SUFFIX_SEPARATOR + UUID.randomUUID();
			Subject freshSubject = Subject.of(IDENTITY + suffix, Map.of(), EXPIRES_AT, TOKEN + suffix);
			EntityRepository reader = new InRequestEntityRepository(context.getBean(EntityRepository.class),
					freshSubject);
			int callsBefore = pdp.requestCount();

			ProductOffering read = reader.get(id, ProductOffering.class).block(TIMEOUT);

			assertNotNull(read, "The permit-all PDP must admit the offering.");
			assertEquals(id, read.getId());
			int calls = pdp.requestCount() - callsBefore;
			if (enabled) {
				assertTrue(calls > 0, "With the feature on, reading a policy-carrying offering must consult the PDP.");
			} else {
				assertEquals(0, calls, "With the feature off, the PDP must never be consulted.");
			}
		} finally {
			delete(id);
		}
	}

	// the rule a refilling list filter (AP-12) is most likely to break: a page is always emitted, an empty one too
	@ParameterizedTest
	@MethodSource("emptyPageCases")
	public void listOfTheGovernedTypeEmitsAnEmptyPage(ListCall listCall, EmptyResult emptyResult) {
		URI stored = null;
		try {
			URI selected;
			int offset;
			if (emptyResult == EmptyResult.OFFSET_PAST_LAST_MATCH) {
				PolicyCarryingOfferingReferenceFixture offerings = offerings();
				stored = offerings.newId();
				repository().createDomainEntity(offerings.newEntity(stored)).block(TIMEOUT);
				selected = stored;
				offset = OFFSET_PAST_LAST_MATCH;
			} else {
				selected = URI.create(OFFERING_ID_PREFIX + UUID.randomUUID());
				offset = FIRST_OFFSET;
			}

			PagedResult<ProductOffering> page = listCall.list(repository(), offset, selected.toString())
					.block(TIMEOUT);

			assertNotNull(page, "A page is always emitted, an empty one included.");
			assertTrue(page.items().isEmpty(), "The page must be empty, but held " + page.items());
		} finally {
			if (stored != null) {
				delete(stored);
			}
		}
	}

	static Stream<Arguments> emptyPageCases() {
		return Arrays.stream(ListCall.values())
				.flatMap(call -> Arrays.stream(EmptyResult.values()).map(result -> Arguments.of(call, result)));
	}

	enum EmptyResult {OFFSET_PAST_LAST_MATCH, NO_MATCH}

	enum ListCall {
		BY_CLASS {
			@Override
			Mono<PagedResult<ProductOffering>> list(EntityRepository repository, int offset, String ids) {
				return repository.findEntities(offset, LIST_LIMIT, ProductOffering.class, null, ids,
						ProductOffering.TYPE_PRODUCT_OFFERING);
			}
		},
		POLYMORPHIC {
			@Override
			Mono<PagedResult<ProductOffering>> list(EntityRepository repository, int offset, String ids) {
				return repository.findEntitiesPolymorphic(offset, LIST_LIMIT, ProductOffering.TYPE_PRODUCT_OFFERING,
						null, ids, type -> ProductOffering.class);
			}
		};

		abstract Mono<PagedResult<ProductOffering>> list(EntityRepository repository, int offset, String ids);
	}

	private PolicyCarryingOfferingReferenceFixture offerings() {
		return new PolicyCarryingOfferingReferenceFixture(context.getBean(ObjectMapper.class));
	}

	private void delete(URI id) {
		repository().deleteDomainEntity(id)
				.onErrorResume(StorageException.class, e -> Mono.empty())
				.block(TIMEOUT);
	}

	private static Map<String, Object> properties(boolean enabled, String pdpUrl) {
		Map<String, Object> properties = new HashMap<>();
		properties.put(AccessPolicyProperties.ENABLED_PROPERTY, String.valueOf(enabled));
		if (enabled) {
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", JWKS_URI);
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.issuer", ISSUER);
			properties.put(AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api");
			properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", pdpUrl);
		}
		return properties;
	}
}
