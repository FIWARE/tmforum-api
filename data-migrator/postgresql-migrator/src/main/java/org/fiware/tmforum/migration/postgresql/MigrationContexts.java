package org.fiware.tmforum.migration.postgresql;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.ApplicationContextBuilder;
import io.micronaut.context.env.Environment;
import org.fiware.tmforum.common.CommonConstants;
import org.fiware.tmforum.common.mapping.ForbiddenCharacterEscaper;
import picocli.CommandLine.Option;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * The broker-backed source and the PostgreSQL target {@link ApplicationContext}, configured from the CLI options.
 * Both contexts get the same {@code general.escape-forbidden-characters}, since every creation of
 * {@code GeneralProperties}, in either context, rewrites the JVM-wide {@link ForbiddenCharacterEscaper} flag.
 */
public class MigrationContexts implements AutoCloseable {

	static final String IN_MEMORY_ENVIRONMENT = "in-memory";

	static final String NGSI_URL_PROPERTY = "micronaut.http.services.ngsi.url";
	static final String TENANT_PROPERTY = "general.tenant";
	static final String ESCAPE_PROPERTY = "general.escape-forbidden-characters";
	// set from --replace-on-update, not left to all-in-one's yaml (true for Scorpio), which the root pom keeps off
	// for the cluster's Scorpio 5.0.3
	static final String REPLACE_ON_UPDATE_PROPERTY = "general.replace-on-update";
	static final String SERIALIZATION_INCLUSION_PROPERTY = "jackson.serialization-inclusion";
	// Micronaut's NON_EMPTY default would drop empty values and lists of migrated entities
	static final String SERIALIZATION_INCLUSION = "non_null";
	static final String WRITE_DATES_AS_TIMESTAMPS_PROPERTY = "jackson.date-time-features.write-dates-as-timestamps";
	static final String STRICT_RELATIONSHIPS_PROPERTY = "mapping.strictRelationships";
	// all-in-one's application.yaml leaves it to an env var without a default
	static final String API_EXTENSION_PROPERTY = "apiExtension.enabled";
	static final String OUTBOX_ENABLED_PROPERTY = "tmforum.outbox.enabled";
	static final String R2DBC_URL_PROPERTY = "r2dbc.datasources.default.url";
	static final String R2DBC_USER_PROPERTY = "r2dbc.datasources.default.username";
	static final String R2DBC_PASSWORD_PROPERTY = "r2dbc.datasources.default.password";
	static final String FLYWAY_ENABLED_PROPERTY = "flyway.datasources.default.enabled";
	static final String FLYWAY_URL_PROPERTY = "flyway.datasources.default.url";
	static final String FLYWAY_USER_PROPERTY = "flyway.datasources.default.user";
	static final String FLYWAY_PASSWORD_PROPERTY = "flyway.datasources.default.password";
	private static final String R2DBC_URL_TEMPLATE = "r2dbc:pool:postgresql://%s:%d/%s";
	private static final String JDBC_URL_TEMPLATE = "jdbc:postgresql://%s:%d/%s";

	@Option(names = "--broker-url", description = "Base URL of the source NGSI-LD broker.",
			defaultValue = "http://localhost:1026")
	String brokerUrl;

	@Option(names = "--broker-type", description = "Source broker: ${COMPLETION-CANDIDATES}.",
			defaultValue = "orion-ld", converter = BrokerType.Converter.class, completionCandidates = BrokerType.Names.class)
	BrokerType brokerType;

	@Option(names = "--tenant", description = "NGSI-LD tenant of the source broker; none by default.")
	String tenant;

	@Option(names = "--source-escaped", arity = "1", defaultValue = "true",
			description = "Whether the broker data was written with general.escape-forbidden-characters=true.")
	boolean sourceEscaped;

	// null when not given; only the broker backfill writes to the broker, and it needs the value on Scorpio
	@Option(names = "--replace-on-update", arity = "1",
			description = "general.replace-on-update of the source broker's deployment: true for Scorpio >= 6.0.0, "
					+ "false for Scorpio < 6.0.0 and Orion-LD. Required by backfill-references --target broker on "
					+ "Scorpio; false by default otherwise.")
	Boolean replaceOnUpdate;

	@Option(names = "--pg-host", defaultValue = "${env:POSTGRES_HOST:-localhost}")
	String pgHost;

	@Option(names = "--pg-port", defaultValue = "${env:POSTGRES_PORT:-5432}")
	int pgPort;

	@Option(names = "--pg-db", defaultValue = "${env:POSTGRES_DB:-tmforum}")
	String pgDb;

	@Option(names = "--pg-user", defaultValue = "${env:POSTGRES_USER:-tmforum}")
	String pgUser;

	@Option(names = "--pg-password", defaultValue = "${env:POSTGRES_PASSWORD:-tmforum}")
	String pgPassword;

	// Micronaut prepends these to every context's environments, deduceEnvironment(false) notwithstanding
	UnaryOperator<String> environmentVariables = System::getenv;

	private final Map<String, Object> commandProperties = new HashMap<>();
	private ApplicationContext source;
	private ApplicationContext target;

	/**
	 * Adds properties a single command sets in whichever context it starts; call it before starting one.
	 */
	public void addProperties(Map<String, Object> properties) {
		commandProperties.putAll(properties);
	}

	/**
	 * Starts both contexts; the target runs the Flyway migrations, so it needs the database.
	 * Fails when {@code micronaut.environments} or {@code MICRONAUT_ENVIRONMENTS} is set, as that would leak into
	 * both contexts.
	 */
	public void start() {
		start(Map.of());
	}

	// targetOverrides lets tests start the target without a database
	void start(Map<String, Object> targetOverrides) {
		startSource();
		startTargetContext(targetOverrides);
	}

	/**
	 * Starts the target context only, for commands that work on PostgreSQL alone; {@link #source()} stays unavailable.
	 */
	public void startTarget() {
		startTarget(Map.of());
	}

	// targetOverrides lets tests start the target without a database
	void startTarget(Map<String, Object> targetOverrides) {
		rejectInheritedEnvironments();
		startTargetContext(targetOverrides);
	}

	/**
	 * Starts the source context only, for commands that work on the broker alone; {@link #target()} stays unavailable.
	 */
	public void startSource() {
		rejectInheritedEnvironments();
		source = builder(sourceEnvironments(), sourceProperties()).start();
	}

	private void startTargetContext(Map<String, Object> targetOverrides) {
		Map<String, Object> targetProperties = new HashMap<>(targetProperties());
		targetProperties.putAll(targetOverrides);
		target = builder(targetEnvironments(), targetProperties).start();
	}

	/**
	 * The started source context. Throws {@link IllegalStateException} before {@link #start()} or {@link #startSource()}.
	 */
	public ApplicationContext source() {
		return requireStarted(source);
	}

	/**
	 * The started target context. Throws {@link IllegalStateException} before {@link #start()}.
	 */
	public ApplicationContext target() {
		return requireStarted(target);
	}

	/**
	 * Fails when the escaper flag no longer matches {@code --source-escaped}, i.e. data was read with the wrong
	 * decoding. Every command that maps broker data calls it when it finishes.
	 */
	public void verifyEscaperFlag() {
		if (ForbiddenCharacterEscaper.isEnabled() != sourceEscaped) {
			throw new IllegalStateException(String.format(
					"The forbidden-character escaper is %s, but --source-escaped is %s; the run is not trustworthy.",
					ForbiddenCharacterEscaper.isEnabled(), sourceEscaped));
		}
	}

	/**
	 * Why the broker writes of the backfill cannot run, if so: Scorpio appends replace array attributes only below
	 * 6.0.0, so its mode must be given; Orion-LD rejects the NGSI-LD Null that {@code replaceOnUpdate} sends.
	 */
	public Optional<String> brokerWriteModeProblem() {
		if (brokerType == BrokerType.SCORPIO && replaceOnUpdate == null) {
			return Optional.of("Set --replace-on-update for Scorpio: true for Scorpio >= 6.0.0 (appending keeps the "
					+ "stored instances), false below it.");
		}
		if (brokerType == BrokerType.ORION_LD && Boolean.TRUE.equals(replaceOnUpdate)) {
			return Optional.of("--replace-on-update=true is not supported on Orion-LD, which rejects the NGSI-LD Null "
					+ "that removes a stored instance.");
		}
		return Optional.empty();
	}

	@Override
	public void close() {
		closeQuietly(target);
		closeQuietly(source);
		target = null;
		source = null;
	}

	List<String> sourceEnvironments() {
		return List.of(brokerType.getEnvironment(), IN_MEMORY_ENVIRONMENT);
	}

	List<String> targetEnvironments() {
		return List.of(IN_MEMORY_ENVIRONMENT, CommonConstants.POSTGRESQL_ENVIRONMENT);
	}

	Map<String, Object> sourceProperties() {
		Map<String, Object> properties = sharedProperties();
		properties.put(NGSI_URL_PROPERTY, brokerUrl);
		properties.put(REPLACE_ON_UPDATE_PROPERTY, Boolean.TRUE.equals(replaceOnUpdate));
		if (tenant != null) {
			properties.put(TENANT_PROPERTY, tenant);
		}
		return properties;
	}

	Map<String, Object> targetProperties() {
		Map<String, Object> properties = sharedProperties();
		// a bulk import must not notify the hubs, see PostgresEntityRepository#importDomainEntity
		properties.put(OUTBOX_ENABLED_PROPERTY, false);
		properties.put(R2DBC_URL_PROPERTY, String.format(R2DBC_URL_TEMPLATE, pgHost, pgPort, pgDb));
		properties.put(R2DBC_USER_PROPERTY, pgUser);
		properties.put(R2DBC_PASSWORD_PROPERTY, pgPassword);
		properties.put(FLYWAY_ENABLED_PROPERTY, true);
		properties.put(FLYWAY_URL_PROPERTY, String.format(JDBC_URL_TEMPLATE, pgHost, pgPort, pgDb));
		properties.put(FLYWAY_USER_PROPERTY, pgUser);
		properties.put(FLYWAY_PASSWORD_PROPERTY, pgPassword);
		return properties;
	}

	private Map<String, Object> sharedProperties() {
		Map<String, Object> properties = new HashMap<>();
		properties.put(SERIALIZATION_INCLUSION_PROPERTY, SERIALIZATION_INCLUSION);
		properties.put(WRITE_DATES_AS_TIMESTAMPS_PROPERTY, false);
		properties.put(STRICT_RELATIONSHIPS_PROPERTY, false);
		properties.put(API_EXTENSION_PROPERTY, false);
		properties.put(ESCAPE_PROPERTY, sourceEscaped);
		properties.putAll(commandProperties);
		return properties;
	}

	private void rejectInheritedEnvironments() {
		String property = System.getProperty(Environment.ENVIRONMENTS_PROPERTY);
		String variable = environmentVariables.apply(Environment.ENVIRONMENTS_ENV);
		if (isSet(property) || isSet(variable)) {
			throw new IllegalStateException(String.format(
					"Unset %s (\"%s\") and %s (\"%s\"): the migrator sets the environments of its broker and "
							+ "PostgreSQL contexts itself.",
					Environment.ENVIRONMENTS_PROPERTY, property, Environment.ENVIRONMENTS_ENV, variable));
		}
	}

	private static boolean isSet(String value) {
		return value != null && !value.isBlank();
	}

	// no deduction, so a cloud or test environment cannot pull in other configuration; micronaut.environments is
	// covered by neither switch and is rejected in start. Micronaut still adds k8s/cloud whenever
	// KUBERNETES_SERVICE_HOST is set, which is harmless: no configuration or bean here targets them.
	private static ApplicationContextBuilder builder(List<String> environments, Map<String, Object> properties) {
		return ApplicationContext.builder()
				.deduceEnvironment(false)
				.deduceCloudEnvironment(false)
				.environments(environments.toArray(String[]::new))
				.properties(properties);
	}

	private static ApplicationContext requireStarted(ApplicationContext context) {
		if (context == null) {
			throw new IllegalStateException("The migration contexts are not started.");
		}
		return context;
	}

	private static void closeQuietly(ApplicationContext context) {
		if (context != null && context.isRunning()) {
			context.close();
		}
	}
}
