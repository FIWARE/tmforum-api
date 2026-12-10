package org.fiware.tmforum.common.accesspolicy;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the shipped {@code tmf-access-policy.json} extension schema and its copy served to the ITs from drifting.
 */
class AccessPolicySchemaTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final String SCHEMA_FILE_NAME = "tmf-access-policy.json";
	private static final Path SCHEMA_FILE = Path.of("extension-schemas", SCHEMA_FILE_NAME);
	private static final Path SCHEMA_PROVIDER_MANIFEST = Path.of("k3s", "schema-provider", "static-fileserver.yaml");
	private static final String CONFIG_MAP_KIND = "ConfigMap";
	private static final String ACCESS_POLICY = "accessPolicy";

	private static JsonNode repoSchema;
	private static String repoSchemaText;
	private static String servedSchemaText;

	@BeforeAll
	static void loadSchemas() throws IOException {
		Path repoRoot = findRepoRoot();
		repoSchemaText = Files.readString(repoRoot.resolve(SCHEMA_FILE));
		repoSchema = OBJECT_MAPPER.readTree(repoSchemaText);
		servedSchemaText = readConfigMapEntry(repoRoot.resolve(SCHEMA_PROVIDER_MANIFEST));
	}

	@Test
	void configMapServesTheRepoSchema() {
		assertEquals(repoSchema, OBJECT_MAPPER.readTree(servedSchemaText),
				"The schema-provider ConfigMap entry must equal " + SCHEMA_FILE);
	}

	@Test
	void accessPolicyIsAnOptionalObject() {
		assertFalse(repoSchema.has("required"), "accessPolicy must stay optional.");
		assertEquals("object", repoSchema.path("properties").path(ACCESS_POLICY).path("type").asString());
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', value = {
			"an access policy              | {\"accessPolicy\":{}}                                  | true",
			"an ODRL access policy         | {\"accessPolicy\":{\"odrl:uid\":\"urn:policy:1\"}}      | true",
			"no access policy              | {}                                                     | true",
			"extra keys                    | {\"accessPolicy\":{},\"relatedParty\":[]}               | true",
			"a non-object access policy    | {\"accessPolicy\":\"urn:policy:1\"}                    | false",
			"an array as access policy     | {\"accessPolicy\":[]}                                  | false"
	})
	void validatesEntities(String description, String entity, boolean expectedValid) {
		Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
				.getSchema(repoSchemaText, InputFormat.JSON);
		List<Error> errors = schema.validate(entity, InputFormat.JSON);
		assertEquals(expectedValid, errors.isEmpty(), () -> description + " gave " + errors);
	}

	/** Surefire runs in the module directory, an IDE may run in the repository root. */
	private static Path findRepoRoot() {
		for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
			if (Files.isRegularFile(dir.resolve(SCHEMA_FILE))) {
				return dir;
			}
		}
		throw new IllegalStateException("No parent directory contains " + SCHEMA_FILE);
	}

	@SuppressWarnings("unchecked")
	private static String readConfigMapEntry(Path manifest) throws IOException {
		try (Reader reader = Files.newBufferedReader(manifest)) {
			Map<String, Object> configMap = StreamSupport.stream(new Yaml().loadAll(reader).spliterator(), false)
					.map(document -> (Map<String, Object>) document)
					.filter(document -> document != null && CONFIG_MAP_KIND.equals(document.get("kind")))
					.findFirst()
					.orElseThrow(() -> new IllegalStateException("No ConfigMap in " + manifest));
			Object entry = ((Map<String, Object>) configMap.get("data")).get(SCHEMA_FILE_NAME);
			assertNotNull(entry, "The schema-provider ConfigMap has no key " + SCHEMA_FILE_NAME);
			assertTrue(entry instanceof String, SCHEMA_FILE_NAME + " must be a string in the ConfigMap");
			return (String) entry;
		}
	}
}
