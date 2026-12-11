package org.fiware.tmforum.migration.postgresql;

import org.fiware.ngsi.api.EntitiesApiClient;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.PolicyBinding;
import org.fiware.tmforum.accesspolicy.ResourceConstraintDetector.Vocabulary;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.mapping.ForbiddenCharacterEscaper;
import org.fiware.tmforum.common.repository.NgsiLdEntityRepository;
import org.fiware.tmforum.common.test.BrokerOnly;
import org.fiware.tmforum.common.test.NgsiLdTestEntityCleaner;
import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Outcome;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationCharacteristic;
import org.fiware.tmforum.product.ProductSpecificationPolicyCarrier;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.postgresql.PostgresEntityRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs {@code migrate-access-policies} against the test cluster's PostgreSQL (every {@code -Dbroker}) and broker
 * ({@link BrokerOnly}). TMForum events come only from the API controllers, which the migrator never starts, so the
 * outbox stays the observable event path.
 */
class MigrateAccessPoliciesIT {

	/** Set by the failsafe configuration from the build's {@code -Dbroker}. */
	private static final String BROKER_PROPERTY = "broker";
	private static final String REPLACE_ON_UPDATE_OFF = "--replace-on-update=false";
	private static final String JDBC_URL = "jdbc:postgresql://localhost:5432/tmforum";
	private static final String DB_CREDENTIAL = "tmforum";
	private static final String DELETE_TYPES = "DELETE FROM tmforum.entity WHERE type = ANY(?)";
	private static final String DELETE_OUTBOX = "DELETE FROM tmforum.event_outbox";
	private static final String COUNT_OUTBOX = "SELECT count(*) FROM tmforum.event_outbox";
	private static final List<String> SEEDED_TYPES = List.of(ProductOffering.TYPE_PRODUCT_OFFERING,
			ProductSpecification.TYPE_PRODUCT_SPECIFICATION);
	private static final URI SCHEMA = URI.create(
			"https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json");
	private static final String ACCESS_POLICY = "accessPolicy";
	private static final String AUTHORIZATION_POLICY = "authorizationPolicy";
	private static final String OTHER_CHARACTERISTIC = "colour";
	private static final String SEEDED_DESCRIPTION = "seeded";
	private static final String CONCURRENT_DESCRIPTION = "changed between the migrator's read and write";
	private static final int PAGE_SIZE = 100;
	private static final Map<String, Object> POLICY = Map.of("@type", "odrl:Set",
			"permission", List.of(Map.of("action", "odrl:read"), Map.of("action", "odrl:use")));

	private MigrationContexts contexts;
	private boolean broker;

	@AfterEach
	void cleanUp() throws SQLException {
		if (broker) {
			deleteBrokerEntities();
		} else {
			clearDatabase();
		}
		if (contexts != null) {
			contexts.close();
		}
		ForbiddenCharacterEscaper.setEnabled(true);
	}

	@Test
	void migratesOnPostgresql() throws SQLException {
		contexts = new MigrationContexts();
		new CommandLine(contexts).parseArgs();
		contexts.addProperties(Map.of(AccessPolicyProperties.ENABLED_PROPERTY, false));
		contexts.startTarget();
		clearDatabase();
		EntityRepository repository = contexts.target().getBean(PostgresEntityRepository.class);

		migrates(repository, new PostgresAccessPolicyStore(contexts.target()));
		assertEquals(0, outboxCount(), "The migration must not write outbox rows.");
	}

	@BrokerOnly
	@Test
	void migratesOnTheBroker() {
		broker = true;
		contexts = new MigrationContexts();
		new CommandLine(contexts).parseArgs(brokerTypeOption(), REPLACE_ON_UPDATE_OFF);
		contexts.addProperties(Map.of(AccessPolicyProperties.ENABLED_PROPERTY, false));
		assertTrue(contexts.brokerWriteModeProblem().isEmpty());
		contexts.startSource();
		deleteBrokerEntities();
		EntityRepository repository = contexts.source().getBean(NgsiLdEntityRepository.class);

		migrates(repository, new BrokerAccessPolicyStore(contexts.source(), EntityTypeRegistry.scan()));
	}

	@Test
	void commandMigratesOnPostgresql() throws SQLException {
		contexts = new MigrationContexts();
		new CommandLine(contexts).parseArgs();
		contexts.startTarget();
		clearDatabase();
		ProductOffering offering = offering();
		contexts.target().getBean(PostgresEntityRepository.class).createDomainEntity(offering).block();
		contexts.close();
		contexts = null;

		assertEquals(CommandLine.ExitCode.OK, new CommandLine(new Application())
				.execute("migrate-access-policies", "--storage", Application.TARGET_POSTGRESQL, "--apply",
						"--schema-location", SCHEMA.toString()));

		contexts = new MigrationContexts();
		new CommandLine(contexts).parseArgs();
		contexts.startTarget();
		ProductOffering migrated = contexts.target().getBean(PostgresEntityRepository.class)
				.get(URI.create(offering.getId().toString()), ProductOffering.class).block();
		assertEquals(List.of(POLICY), policies(new ProductOfferingPolicyCarrier(objectMapper()).carriedPolicies(migrated),
				PolicyBinding.ACCESS_POLICY));
		assertEquals(0, outboxCount(), "The migration must not write outbox rows.");
	}

	private void migrates(EntityRepository repository, AccessPolicyStore store) {
		ProductOffering offering = offering();
		ProductSpecification specification = specification();
		repository.createDomainEntity(offering).block();
		repository.createDomainEntity(specification).block();
		if (!broker) {
			clearOutbox();
		}

		MigrateAccessPoliciesReport dryRun = command(store, false, false).run(List.of());
		assertTrue(dryRun.succeeded(), String.valueOf(dryRun.errors()));
		assertEquals(2, dryRun.entries(Outcome.MIGRATED).size(), String.valueOf(dryRun.entries()));
		assertNull(read(repository, offering).getAtSchemaLocation(), "A dry run must not write.");

		// an API PATCH between the migrator's read and its write must survive
		AccessPolicyStore concurrentlyPatched = new AccessPolicyStore() {
			@Override
			public Page page(String type, Class<?> domainClass, int offset, int limit) {
				return store.page(type, domainClass, offset, limit);
			}

			@Override
			public void update(String id, Object partial, Optional<ListReplacement> replacement) {
				if (id.equals(offering.getId().toString())) {
					ProductOffering patch = new ProductOffering(id);
					patch.setDescription(CONCURRENT_DESCRIPTION);
					repository.updateDomainEntity(id, patch).block();
				}
				store.update(id, partial, replacement);
			}
		};
		MigrateAccessPoliciesReport applied = command(concurrentlyPatched, true, true).run(List.of());
		assertTrue(applied.succeeded(), String.valueOf(applied.errors()));
		assertEquals(2, applied.entries(Outcome.MIGRATED).size(), String.valueOf(applied.entries()));

		ProductOffering migratedOffering = read(repository, offering);
		assertEquals(CONCURRENT_DESCRIPTION, migratedOffering.getDescription(), "A concurrent change must survive.");
		assertEquals(SCHEMA, migratedOffering.getAtSchemaLocation());
		assertEquals(List.of(POLICY), policies(
				new ProductOfferingPolicyCarrier(objectMapper()).carriedPolicies(migratedOffering),
				PolicyBinding.ACCESS_POLICY));
		assertEquals(List.of(POLICY), policies(
				new ProductOfferingPolicyCarrier(objectMapper()).carriedPolicies(migratedOffering),
				PolicyBinding.LEGACY_VISIBILITY), "A term's accessPolicy always stays.");

		ProductSpecification migratedSpecification = read(repository, specification);
		assertEquals(List.of(POLICY), policies(
				new ProductSpecificationPolicyCarrier(objectMapper()).carriedPolicies(migratedSpecification),
				PolicyBinding.ACCESS_POLICY));
		assertEquals(List.of(OTHER_CHARACTERISTIC), migratedSpecification.getProductSpecCharacteristic().stream()
				.map(ProductSpecificationCharacteristic::getName).toList(),
				"--remove-legacy removes the authorizationPolicy characteristic only.");

		MigrateAccessPoliciesReport rerun = command(store, true, true).run(List.of());
		assertTrue(rerun.succeeded(), String.valueOf(rerun.errors()));
		assertEquals(0, rerun.entries(Outcome.MIGRATED).size(), "A second run must change nothing.");
		assertEquals(0, rerun.entries(Outcome.LEGACY_REMOVED).size(), "A second run must change nothing.");
	}

	private MigrateAccessPoliciesCommand command(AccessPolicyStore store, boolean apply, boolean removeLegacy) {
		return new MigrateAccessPoliciesCommand(store, EntityTypeRegistry.scan(), objectMapper(),
				Vocabulary.DEFAULTS, false,
				new MigrateAccessPoliciesCommand.Options(apply, removeLegacy, SCHEMA, PAGE_SIZE));
	}

	private ObjectMapper objectMapper() {
		return (broker ? contexts.source() : contexts.target()).getBean(ObjectMapper.class);
	}

	private static <T> T read(EntityRepository repository, T seeded) {
		@SuppressWarnings("unchecked")
		Class<T> type = (Class<T>) seeded.getClass();
		URI id = URI.create(String.valueOf(seeded instanceof ProductOffering offering
				? offering.getId() : ((ProductSpecification) seeded).getId()));
		return repository.get(id, type).block();
	}

	private static List<Object> policies(List<CarriedPolicy> carried, PolicyBinding binding) {
		return carried.stream().filter(policy -> policy.binding() == binding).map(CarriedPolicy::value).toList();
	}

	private static ProductOffering offering() {
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setName("term");
		term.addAdditionalProperties(ACCESS_POLICY, POLICY);
		ProductOffering offering = new ProductOffering(urn(ProductOffering.TYPE_PRODUCT_OFFERING));
		offering.setName("offering");
		offering.setDescription(SEEDED_DESCRIPTION);
		offering.setProductOfferingTerm(List.of(term));
		return offering;
	}

	private static ProductSpecification specification() {
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setTmfValue(POLICY);
		ProductSpecificationCharacteristic legacy = new ProductSpecificationCharacteristic();
		legacy.setName(AUTHORIZATION_POLICY);
		legacy.setAtValueType(AUTHORIZATION_POLICY);
		legacy.setProductSpecCharacteristicValue(List.of(value));
		ProductSpecificationCharacteristic other = new ProductSpecificationCharacteristic();
		other.setName(OTHER_CHARACTERISTIC);
		ProductSpecification specification = new ProductSpecification(urn(ProductSpecification.TYPE_PRODUCT_SPECIFICATION));
		specification.setName("specification");
		specification.setProductSpecCharacteristic(List.of(legacy, other));
		return specification;
	}

	private void deleteBrokerEntities() {
		NgsiLdTestEntityCleaner cleaner = new NgsiLdTestEntityCleaner(
				contexts.source().getBean(EntitiesApiClient.class), contexts.source().getBean(GeneralProperties.class));
		SEEDED_TYPES.forEach(cleaner::deleteAll);
	}

	private static void clearDatabase() throws SQLException {
		try (Connection connection = connection();
			 PreparedStatement deleteTypes = connection.prepareStatement(DELETE_TYPES)) {
			deleteTypes.setArray(1, connection.createArrayOf("text", SEEDED_TYPES.toArray()));
			deleteTypes.executeUpdate();
		}
		clearOutbox();
	}

	private static void clearOutbox() {
		try (Connection connection = connection(); Statement statement = connection.createStatement()) {
			statement.executeUpdate(DELETE_OUTBOX);
		} catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	private static long outboxCount() throws SQLException {
		try (Connection connection = connection();
			 Statement statement = connection.createStatement();
			 ResultSet result = statement.executeQuery(COUNT_OUTBOX)) {
			result.next();
			return result.getLong(1);
		}
	}

	private static Connection connection() throws SQLException {
		return DriverManager.getConnection(JDBC_URL, DB_CREDENTIAL, DB_CREDENTIAL);
	}

	private static String brokerTypeOption() {
		return "--broker-type=" + System.getProperty(BROKER_PROPERTY, BrokerType.ORION_LD.getEnvironment());
	}

	private static String urn(String type) {
		return String.format("urn:ngsi-ld:%s:%s", type, UUID.randomUUID());
	}
}
