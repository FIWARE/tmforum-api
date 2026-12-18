package org.fiware.tmforum.migration.postgresql;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Per-entity outcomes and flags of {@code migrate-access-policies}; it succeeded when no read or write failed.
 * Conflicts, skips and flags are findings for the operator, not failures.
 */
class MigrateAccessPoliciesReport {

	private static final String ROW_FORMAT = "%-28s %-30s %-70s %s%n";
	/** Outcomes after which anyone who can see the entity may order it, or nobody can. */
	static final Set<Outcome> ORDER_FINDINGS = EnumSet.of(Outcome.CONTRACT_POLICY_DROPPED, Outcome.GOVERNS_ORDERS,
			Outcome.UNORDERABLE, Outcome.REFUSED_AT_USE);

	/** What happened to an entity, or what a dry run found about one of its bodies. */
	enum Outcome {
		MIGRATED("migrated"),
		LEGACY_REMOVED("legacy-removed"),
		SKIPPED_EQUAL("skipped-equal"),
		SKIPPED_MANUAL_MERGE("skipped-manual-merge"),
		SKIPPED_CUSTOM_SCHEMA("skipped-custom-schema"),
		SKIPPED_NOT_AN_OBJECT("skipped-not-an-object"),
		CONFLICT("conflict"),
		CONTRACT_POLICY_DROPPED("contract-policy-dropped"),
		GOVERNS_ORDERS("governs-orders"),
		UNORDERABLE("unorderable"),
		REFUSED_AT_USE("refused-at-use"),
		HIDDEN_ON_DEPLOY("hidden-on-deploy"),
		PREVIOUSLY_UNREADABLE("previously-unreadable"),
		PREVIOUSLY_IGNORED_RULES("previously-ignored-rules"),
		PREVIOUSLY_NOT_READ("previously-not-read"),
		NOT_ANALYSED("not-analysed");

		private final String label;

		Outcome(String label) {
			this.label = label;
		}

		String label() {
			return label;
		}
	}

	/** {@code location} is the binding the entry is about, e.g. {@code productOfferingTerm[0].accessPolicy}. */
	record Entry(String type, String id, Outcome outcome, String location, String message) {
	}

	private final List<String> header;
	private final List<Entry> entries = new ArrayList<>();
	private final Map<String, Long> scanned = new TreeMap<>();
	private final List<String> errors = new ArrayList<>();
	private long withoutLegacy;

	MigrateAccessPoliciesReport(List<String> header) {
		this.header = List.copyOf(header);
	}

	void add(Entry entry) {
		entries.add(entry);
	}

	void scanned(String type) {
		scanned.merge(type, 1L, Long::sum);
	}

	void withoutLegacy() {
		withoutLegacy++;
	}

	/** Records a failure that did not stop the run, e.g. of a single entity. */
	void error(String message) {
		errors.add(message);
	}

	boolean succeeded() {
		return errors.isEmpty();
	}

	boolean hasOrderFindings() {
		return entries.stream().anyMatch(entry -> ORDER_FINDINGS.contains(entry.outcome()));
	}

	List<Entry> entries() {
		return List.copyOf(entries);
	}

	List<String> errors() {
		return List.copyOf(errors);
	}

	/** Entries with {@code outcome}, whichever entity they are about. */
	List<Entry> entries(Outcome outcome) {
		return entries.stream().filter(entry -> entry.outcome() == outcome).toList();
	}

	Map<Outcome, Long> counts() {
		Map<Outcome, Long> counts = new EnumMap<>(Outcome.class);
		entries.forEach(entry -> counts.merge(entry.outcome(), 1L, Long::sum));
		return counts;
	}

	void print(PrintWriter out) {
		header.forEach(out::println);
		out.printf(ROW_FORMAT, "outcome", "type", "id", "location: message");
		entries.forEach(entry -> out.printf(ROW_FORMAT, entry.outcome().label(), entry.type(), entry.id(),
				entry.location() + ": " + entry.message()));
		errors.forEach(error -> out.println("ERROR " + error));
		out.println("Summary:");
		scanned.forEach((type, count) -> out.printf("  scanned %s: %d%n", type, count));
		out.printf("  without legacy policy: %d%n", withoutLegacy);
		counts().forEach((outcome, count) -> out.printf("  %s: %d%n", outcome.label(), count));
		if (hasOrderFindings()) {
			out.println("Orders change for the entities flagged contract-policy-dropped, governs-orders, unorderable "
					+ "or refused-at-use: review them before deploying.");
		}
		out.println(succeeded() ? "Access policy migration succeeded." : "Access policy migration FAILED.");
		out.flush();
	}
}
