package org.fiware.tmforum.accesspolicy.architecture;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Keeps the DSP vocabulary out of the engine: it may only be named by the configurable {@code DEFAULT_*} constants of
 * {@code AccessPolicyProperties}, so an operator can replace it without a code change.
 */
class DspVocabularyGuardTest {

	private static final Path MAIN_SOURCES = Path.of("src", "main");
	private static final Path PROPERTIES_SOURCE = MAIN_SOURCES.resolve(
			Path.of("java", "org", "fiware", "tmforum", "accesspolicy", "AccessPolicyProperties.java"));
	private static final Pattern DEFAULT_DECLARATION = Pattern.compile("\\bstatic final .*\\bDEFAULT_\\w+\\s*=");
	private static final String DECLARATION_END = ";";

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"dspace", "w3id.org/dspace", "transfer.process"})
	void occursOnlyInTheDefaultConstants(String term) throws IOException {
		Set<Integer> allowedLines = defaultDeclarationLines();
		List<String> strays = new ArrayList<>();
		try (Stream<Path> files = Files.walk(MAIN_SOURCES)) {
			files.filter(Files::isRegularFile).forEach(file -> {
				List<String> lines = readLines(file);
				boolean properties = file.normalize().equals(PROPERTIES_SOURCE.normalize());
				for (int i = 0; i < lines.size(); i++) {
					if (lines.get(i).toLowerCase(Locale.ROOT).contains(term)
							&& !(properties && allowedLines.contains(i))) {
						strays.add("%s:%d: %s".formatted(file, i + 1, lines.get(i).strip()));
					}
				}
			});
		}
		assertEquals(List.of(), strays,
				"'%s' may only occur on the DEFAULT_* constant lines of AccessPolicyProperties.".formatted(term));
	}

	// every line from a DEFAULT_* declaration down to the semicolon ending it, zero-based
	private static Set<Integer> defaultDeclarationLines() {
		List<String> lines = readLines(PROPERTIES_SOURCE);
		Set<Integer> allowed = new HashSet<>();
		boolean inDeclaration = false;
		for (int i = 0; i < lines.size(); i++) {
			inDeclaration = inDeclaration || DEFAULT_DECLARATION.matcher(lines.get(i)).find();
			if (inDeclaration) {
				allowed.add(i);
				inDeclaration = !lines.get(i).strip().endsWith(DECLARATION_END);
			}
		}
		return allowed;
	}

	private static List<String> readLines(Path file) {
		try {
			return Files.readAllLines(file);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
