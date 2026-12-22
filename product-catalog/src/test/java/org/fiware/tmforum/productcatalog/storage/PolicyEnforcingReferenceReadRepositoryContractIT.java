package org.fiware.tmforum.productcatalog.storage;

import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingReferenceReadRepository;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.accesspolicy.Subject;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.EntityWriteRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.contract.AbstractReferenceReadRepositoryContractTest;
import org.fiware.tmforum.storage.contract.EntityFixture;
import org.fiware.tmforum.storage.contract.UnversionedFixture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the reference port contract through the policy decorator, on every storage. Outside a request the decorator
 * passes through, so every call is made inside one, and the catalogs carry an access policy the stub PDP permits:
 * each stored reference the contract expects has to survive a real permit decision.
 */
public class PolicyEnforcingReferenceReadRepositoryContractIT
		extends AbstractReferenceReadRepositoryContractTest<Catalog> {

	private static final String PACKAGE = "org.fiware.tmforum.productcatalog";
	// only syntactically checked: the subject is set on the request, so no token is ever validated
	private static final String JWKS_URI = "https://jwks.contract-it.example.org/jwks";
	private static final String ISSUER = "https://issuer.contract-it.example.org";
	private static final String IDENTITY = "did:web:reference-contract-it.example.org";
	private static final String TOKEN = "reference-contract-it-token";
	private static final Instant EXPIRES_AT = Instant.parse("2100-01-01T00:00:00Z");
	private static final Subject SUBJECT = Subject.of(IDENTITY, Map.of(), EXPIRES_AT, TOKEN);

	private static ApplicationContext context;
	private static StubPolicyDecisionPoint pdp;

	@BeforeAll
	static void start() {
		// no default permit: only the fixture's policy for this subject is admitted
		pdp = StubPolicyDecisionPoint.start().permit(PolicyCarryingCatalogFixture.ACCESS_POLICY_UID, IDENTITY);
		// micronaut.environments (cache, storage) comes from the failsafe argLine, as for every @MicronautTest
		context = new FirstMatchConfigContextBuilder()
				.packages(PACKAGE)
				.properties(Map.of(
						AccessPolicyProperties.ENABLED_PROPERTY, "true",
						AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", JWKS_URI,
						AccessPolicyProperties.PREFIX + ".jwt.issuer", ISSUER,
						AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api",
						AccessPolicyProperties.PREFIX + ".pdp.url", pdp.url()))
				.start();
	}

	// a regression to pass-through, or to a policy-less fixture, would satisfy every case without a decision
	@AfterAll
	static void decisionsWereMadeAndStop() {
		try {
			assertTrue(pdp.requestCount(PolicyCarryingCatalogFixture.ACCESS_POLICY_UID, IDENTITY) >= 1,
					"The contract must have run through real permit decisions.");
		} finally {
			context.close();
			pdp.close();
		}
	}

	@Override
	protected ReferenceReadRepository repository() {
		return new InRequestReferenceReadRepository(context.getBean(ReferenceReadRepository.class), SUBJECT);
	}

	// the unfiltered adapter, so creating and deleting fixtures never depends on a decision
	@Override
	protected EntityWriteRepository writeRepository() {
		return context.getBean(EntityRepository.class, Qualifiers.byStereotype(StorageAdapter.class));
	}

	@Override
	protected EntityFixture<Catalog> fixture() {
		return new PolicyCarryingCatalogFixture(context.getBean(ObjectMapper.class));
	}

	@Override
	protected Optional<UnversionedFixture<?>> unversionedFixture() {
		return Optional.of(new ProductFixture());
	}

	// without it, a wiring regression would pass every case against the bare adapter
	@Test
	void repositoryUnderTestIsTheDecoratorOverTheAdapter() {
		PolicyEnforcingReferenceReadRepository decorator = assertInstanceOf(
				PolicyEnforcingReferenceReadRepository.class, context.getBean(ReferenceReadRepository.class),
				"With the feature on, the decorator must be the injected reference repository.");
		assertSame(context.getBean(ReferenceReadRepository.class, Qualifiers.byStereotype(StorageAdapter.class)),
				decorator.getDelegate(), "The decorator must delegate to the adapter.");
	}
}
