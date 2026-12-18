package org.fiware.tmforum.migration.postgresql;

import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Entry;
import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import picocli.CommandLine.ExitCode;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApplicationTest {

	private static final String IMPORT_FAILED = "Import FAILED.";
	private static final String BACKFILL_SUCCEEDED = "Reference backfill succeeded.";
	private static final String BACKFILL_FAILED = "Reference backfill FAILED.";

	private final StringWriter out = new StringWriter();
	private final AtomicInteger backfillRuns = new AtomicInteger();

	@ParameterizedTest(name = "import succeeded={0}, dry run={1}, backfill succeeded={2}")
	@CsvSource({
			"true,  false, true,  1, true,  " + BACKFILL_SUCCEEDED,
			"true,  false, false, 1, false, " + BACKFILL_FAILED,
			"false, false, true,  0, false, " + Application.BACKFILL_SKIPPED_FAILED_IMPORT,
			"true,  true,  true,  0, true,  " + Application.BACKFILL_SKIPPED_DRY_RUN,
			"false, true,  true,  0, false, " + Application.BACKFILL_SKIPPED_FAILED_IMPORT})
	void runsTheBackfillOnlyAfterASuccessfulImport(boolean importSucceeded, boolean dryRun, boolean backfillSucceeded,
			int expectedBackfillRuns, boolean expectedSuccess, String expectedOutput) {
		int exitCode = Application.importThenBackfill(importReport(importSucceeded, dryRun),
				backfill(backfillSucceeded), dryRun, new PrintWriter(out));

		assertEquals(expectedBackfillRuns, backfillRuns.get(), out.toString());
		assertEquals(exitCode(expectedSuccess), exitCode, out.toString());
		assertTrue(out.toString().contains(expectedOutput), out.toString());
	}

	@ParameterizedTest(name = "import succeeded={0}")
	@ValueSource(booleans = {true, false})
	void runsNoBackfillWithoutTheFlag(boolean importSucceeded) {
		int exitCode = Application.importThenBackfill(importReport(importSucceeded, false), null, false,
				new PrintWriter(out));

		assertEquals(exitCode(importSucceeded), exitCode, out.toString());
		assertFalse(out.toString().contains("Reference backfill"), out.toString());
	}

	@Test
	void printsBothReportsInOrder() {
		Application.importThenBackfill(importReport(true, false), backfill(true), false, new PrintWriter(out));

		String printed = out.toString();
		assertTrue(printed.indexOf("Import succeeded.") < printed.indexOf(BACKFILL_SUCCEEDED), printed);
		assertFalse(printed.contains(IMPORT_FAILED), printed);
	}

	// rejected before any context starts, so no broker or database is needed
	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', value = {
			"no confirmation          | cleanup-subscriptions                                                   | "
					+ Application.CONFIRMATION_MISSING,
			"orphans without endpoint | cleanup-subscriptions --dry-run --include-orphans                       | "
					+ "--include-orphans needs at least one --callback-endpoint.",
			"non-positive page size   | cleanup-subscriptions " + Application.CONFIRM_CUTOVER_FINAL + " --page-size=0 | "
					+ "--page-size must be positive."})
	void cleanupSubscriptionsRejectsAnUnsafeInvocation(String description, String args, String expectedError) {
		StringWriter err = new StringWriter();

		int exitCode = new CommandLine(new Application()).setOut(new PrintWriter(out)).setErr(new PrintWriter(err))
				.execute(args.split(" "));

		assertEquals(ExitCode.USAGE, exitCode, description);
		assertTrue(err.toString().contains(expectedError), err.toString());
	}

	@ParameterizedTest(name = "{0}, succeeded={1}, apply={2}")
	@CsvSource({
			"MIGRATED,                true,  false, " + ExitCode.OK,
			"HIDDEN_ON_DEPLOY,        true,  false, " + ExitCode.OK,
			"CONTRACT_POLICY_DROPPED, true,  false, " + Application.ORDER_FINDINGS_EXIT_CODE,
			"GOVERNS_ORDERS,          true,  false, " + Application.ORDER_FINDINGS_EXIT_CODE,
			"UNORDERABLE,             true,  false, " + Application.ORDER_FINDINGS_EXIT_CODE,
			"GOVERNS_ORDERS,          true,  true,  " + ExitCode.OK,
			"GOVERNS_ORDERS,          false, false, " + ExitCode.SOFTWARE})
	void aDryRunWithOrderFindingsExitsWithItsOwnCode(Outcome outcome, boolean succeeded, boolean apply,
			int expectedExitCode) {
		MigrateAccessPoliciesReport report = new MigrateAccessPoliciesReport(List.of());
		report.add(new Entry("ProductOffering", "urn:ngsi-ld:product-offering:1", outcome, "accessPolicy", "test"));
		if (!succeeded) {
			report.error("broken");
		}

		assertEquals(expectedExitCode, Application.accessPolicyExitCode(report, apply));
	}

	// rejected before any context starts, so no broker or database is needed
	@Test
	void migrateAccessPoliciesRequiresASchemaLocation() {
		StringWriter err = new StringWriter();

		int exitCode = new CommandLine(new Application()).setOut(new PrintWriter(out)).setErr(new PrintWriter(err))
				.execute("migrate-access-policies", "--storage", Application.TARGET_POSTGRESQL);

		assertEquals(ExitCode.USAGE, exitCode);
		assertTrue(err.toString().contains("--schema-location"), err.toString());
	}

	private static int exitCode(boolean success) {
		return success ? ExitCode.OK : ExitCode.SOFTWARE;
	}

	private static ImportReport importReport(boolean succeeded, boolean dryRun) {
		ImportReport report = new ImportReport(dryRun);
		if (!succeeded) {
			report.abort();
		}
		return report;
	}

	private Supplier<ReferenceBackfillReport> backfill(boolean succeeded) {
		return () -> {
			backfillRuns.incrementAndGet();
			ReferenceBackfillReport report = new ReferenceBackfillReport(false);
			if (!succeeded) {
				report.fail(new IllegalStateException("broken"));
			}
			return report;
		};
	}
}
