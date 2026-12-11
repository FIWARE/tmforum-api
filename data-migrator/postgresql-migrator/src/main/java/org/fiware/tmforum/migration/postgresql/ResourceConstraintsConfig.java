package org.fiware.tmforum.migration.postgresql;

import io.micronaut.context.env.PropertiesPropertySourceLoader;
import io.micronaut.context.env.PropertySourceReader;
import io.micronaut.context.env.yaml.YamlPropertySourceLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads {@code --access-policy-config}: the API's configuration file (YAML or properties), of which only the
 * {@code access-policy.resource-constraints.*} keys and {@code access-policy.pdp.matches-action} are kept, so the
 * file cannot switch filtering on.
 */
final class ResourceConstraintsConfig {

	static final String PREFIX = "access-policy.resource-constraints.";
	static final String MATCHES_ACTION_KEY = "access-policy.pdp.matches-action";
	private static final String PROPERTIES_EXTENSION = ".properties";

	private ResourceConstraintsConfig() {
	}

	/** The file's kept keys, flattened as Micronaut binds them. Throws when it cannot be read. */
	static Map<String, Object> read(Path file) throws IOException {
		PropertySourceReader reader = file.getFileName().toString().toLowerCase(Locale.ROOT)
				.endsWith(PROPERTIES_EXTENSION)
				? new PropertiesPropertySourceLoader()
				: new YamlPropertySourceLoader();
		Map<String, Object> constraints = new TreeMap<>();
		try (InputStream input = Files.newInputStream(file)) {
			reader.read(file.toString(), input).forEach((key, value) -> {
				if (key.startsWith(PREFIX) || MATCHES_ACTION_KEY.equals(key)) {
					constraints.put(key, value);
				}
			});
		}
		return constraints;
	}
}
