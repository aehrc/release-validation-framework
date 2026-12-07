package org.ihtsdo.rvf.core.service;

import org.ihtsdo.otf.resourcemanager.ResourceConfiguration;
import org.ihtsdo.rvf.core.service.config.ValidationJobResourceConfig;
import org.ihtsdo.rvf.core.service.config.ValidationRunConfig;
import org.ihtsdo.rvf.core.service.pojo.ValidationStatusReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The catalogue reads reports by walking the JSON token stream and skipping the
 * assertion arrays, so these fixtures carry those arrays. A parser that read
 * them would still pass a test whose fixtures omitted them.
 *
 * <p><b>The store path has to be relative.</b>
 * {@code ResourceConfiguration.Local} strips a leading separator, so setting an
 * absolute path silently yields a relative one - {@code /tmp/x} becomes
 * {@code tmp/x} - which then resolves against the working directory and finds
 * nothing. That is why the deployed configuration says {@code jobs/} rather
 * than {@code /app/jobs}, with the PVC mounted at {@code /app/jobs} and the
 * container's working directory {@code /app}. These tests therefore relativise
 * the temporary directory against the working directory, which is what
 * production does.
 */
class ValidationRunCatalogueTest {

	@TempDir
	Path store;

	private ValidationRunCatalogue catalogue() {
		ValidationJobResourceConfig config = new ValidationJobResourceConfig();
		config.setUseCloud(false);
		config.setLocal(new ResourceConfiguration.Local(relativeStore(store)));
		ValidationRunCatalogue catalogue = new ValidationRunCatalogue();
		ReflectionTestUtils.setField(catalogue, "jobResourceConfig", config);
		return catalogue;
	}


	/** See the class comment: an absolute path here would be silently mangled. */
	private static String relativeStore(Path dir) {
		return Path.of("").toAbsolutePath().relativize(dir).toString();
	}

	private void writeRun(String location, String state, String results) throws IOException {
		writeRun(location, state, results, null);
	}

	private void writeRun(String location, String state, String results, String progress) throws IOException {
		Path rvf = Files.createDirectories(store.resolve(location).resolve("rvf"));
		Files.writeString(rvf.resolve("state.txt"), state);
		if (results != null) {
			Files.writeString(rvf.resolve("results.json"), results);
		}
		if (progress != null) {
			Files.writeString(rvf.resolve("progress.txt"), progress);
		}
	}

	/**
	 * The shape actually written to disk by ValidationReportService: the status
	 * report serialised directly, with NO rvfValidationResult wrapper. Verified
	 * against /app/jobs on the deployed service.
	 */
	private static String storedReport(long runId, String file, int run, int failures) {
		return """
				{
				  "validationConfig": {
				    "testFileName": "%s",
				    "runId": %d,
				    "groupsList": ["file-centric-validation", "amtv4"],
				    "storageLocation": "ignored"
				  },
				  "reportSummary": { "SQL": "Validations executed. Failures count: %d" },
				  "failureMessages": [],
				  "TestResult": {
				    "executionId": %d,
				    "totalTestsRun": %d,
				    "totalFailures": %d,
				    "totalWarnings": 1,
				    "assertionPacks": [
				      {
				        "name": "international",
				        "version": "2026.07.27",
				        "digest": "sha256:abc",
				        "assertions": 360
				      },
				      {
				        "name": "amtv4",
				        "version": "2026.09.2",
				        "digest": "sha256:def",
				        "assertions": 226
				      }
				    ],
				    "assertionsFailed": [
				      { "assertionText": "a", "firstNInstances": [ { "id": "1" }, { "id": "2" } ] }
				    ],
				    "assertionsPassed": [ { "assertionText": "b" }, { "assertionText": "c" } ],
				    "assertionsSkipped": [],
				    "assertionsWarning": [ { "assertionText": "d" } ]
				  },
				  "startTime": "Aug 30, 2026, 8:28:18 PM",
				  "endTime": "Aug 30, 2026, 9:28:05 PM",
				  "totalRF2FilesLoaded": 66,
				  "rf2Files": ["a.txt", "b.txt"]
				}
				""".formatted(file, runId, failures, runId, run, failures);
	}

	private static String legacyReport(long runId, String file, int run, int failures) {
		return storedReport(runId, file, run, failures).replaceFirst(
				"(?s)\\s*\"assertionPacks\"\\s*:\\s*\\[.*?]\\s*,", "");
	}

	/** The shape /result/{runId} returns: the same content, wrapped. */
	private static String httpShapedReport(long runId, String file, int run, int failures) {
		return """
				{ "status": "COMPLETE", "rvfValidationResult": %s }
				""".formatted(storedReport(runId, file, run, failures));
	}

	private static String report(long runId, String file, int run, int failures) {
		return storedReport(runId, file, run, failures);
	}

	@Test
	void readsTheHeadlineFieldsWithoutTheAssertionArrays() throws IOException {
		writeRun("run_a", "COMPLETE", report(1788610878L, "SnomedCT_test1.zip", 62, 1));

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(1, runs.size());
		ValidationRunCatalogue.RunSummary r = runs.get(0);
		assertEquals("run_a", r.storageLocation());
		assertEquals(1788610878L, r.runId());
		assertEquals("COMPLETE", r.state());
		assertEquals("SnomedCT_test1.zip", r.testFileName());
		assertEquals("file-centric-validation, amtv4", r.groups());
		assertEquals(62, r.totalTestsRun());
		assertEquals(1, r.totalFailures());
		assertEquals(1, r.totalWarnings());
		assertEquals("Aug 30, 2026, 8:28:18 PM", r.startTime());
		assertEquals(List.of(
						new ValidationRunCatalogue.AssertionPackSummary("international", "2026.07.27"),
						new ValidationRunCatalogue.AssertionPackSummary("amtv4", "2026.09.2")),
				r.assertionPacks());
	}

	@Test
	void alsoReadsTheWrappedShapeTheEndpointReturns() throws IOException {
		// A report copied out of the API rather than off the store carries an
		// rvfValidationResult wrapper. Both have to work: building this parser
		// against the wrapped shape alone is what made every field null against
		// the real job store while these tests passed.
		writeRun("run_http", "COMPLETE", httpShapedReport(42L, "wrapped.zip", 7, 2));

		ValidationRunCatalogue.RunSummary r = catalogue().list(50).get(0);

		assertEquals(42L, r.runId());
		assertEquals("wrapped.zip", r.testFileName());
		assertEquals(7, r.totalTestsRun());
		assertEquals(2, r.totalFailures());
	}

	@Test
	void namesLegacyReportsAsHavingNoRecordedPackProvenance() throws IOException {
		writeRun("run_legacy", "COMPLETE", legacyReport(43L, "legacy.zip", 7, 0));

		ValidationRunCatalogue.RunSummary r = catalogue().list(50).get(0);

		assertNotNull(r.assertionPacks(), "a completed legacy report is distinct from an in-flight run");
		assertTrue(r.assertionPacks().isEmpty());
	}

	@Test
	void replacesAStaleSidecarThatPredatesPackProvenance() throws IOException {
		writeRun("run_stale", "COMPLETE", report(44L, "packed.zip", 9, 0));
		Path summary = store.resolve("run_stale/rvf/summary.json");
		Files.writeString(summary, """
				{
				  "validationConfig": {"runId": 44, "testFileName": "packed.zip"},
				  "TestResult": {"totalTestsRun": 9, "totalFailures": 0}
				}
				""");

		ValidationRunCatalogue.RunSummary r = catalogue().list(50).get(0);

		assertEquals("international", r.assertionPacks().get(0).name());
		String upgraded = Files.readString(summary);
		assertTrue(upgraded.contains("\"summaryVersion\":3"), upgraded);
		assertTrue(upgraded.contains("\"version\":\"2026.09.2\""), upgraded);
	}

	@Test
	void listsARunThatHasNoReportYet() throws IOException {
		// State is written when the run is queued, long before any report exists.
		// Such a run still has to appear, or the console cannot show that
		// anything is happening.
		writeRun("run_queued", "QUEUED", null);

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(1, runs.size());
		assertEquals("QUEUED", runs.get(0).state());
		assertNull(runs.get(0).runId());
		assertNull(runs.get(0).totalTestsRun());
	}

	@Test
	void carriesWhenTheRunWasSubmittedSoElapsedIsNotGuessedFromTheProgressFile() throws IOException {
		// state.txt is overwritten on every transition, so its timestamp is the
		// last state change: a run half an hour in that wrote progress ten
		// seconds ago looks ten seconds old. submitted.txt is written once, at
		// QUEUED, and is the only thing here that answers "how long".
		writeRun("run_going", "RUNNING", null, "[12] of [409] assertions are completed.");
		Files.writeString(store.resolve("run_going").resolve("rvf").resolve("submitted.txt"),
				"2026-09-10T01:02:03Z");

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(1, runs.size());
		assertEquals("2026-09-10T01:02:03Z", runs.get(0).submitted());
		assertEquals("RUNNING", runs.get(0).state());
	}

	@Test
	void aRunSubmittedBeforeThatFileExistedStillLists() throws IOException {
		// Every run already in the store predates submitted.txt. Absent means
		// absent - not an epoch, and not the state file's age dressed up as one.
		writeRun("run_old", "COMPLETE", report(9L, "old.zip", 3, 0));

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(1, runs.size());
		assertNull(runs.get(0).submitted());
		assertEquals(Long.valueOf(9L), runs.get(0).runId());
	}

	@Test
	void theSecondListingDoesNotReadTheReportAgain() throws IOException {
		// A report is 1.1MB and the store has no caching, so listing 18 runs
		// measured 1,110ms of pure I/O against nctsdevstorage. The first listing
		// writes a sidecar of the dozen numbers a row needs; this proves the
		// second one uses it, by making the report unreadable in between.
		writeRun("run_cached", "COMPLETE", report(77L, "packed.zip", 120, 4));

		List<ValidationRunCatalogue.RunSummary> first = catalogue().list(50);
		assertEquals(Long.valueOf(77L), first.get(0).runId());
		assertTrue(Files.isRegularFile(store.resolve("run_cached").resolve("rvf").resolve("summary.json")),
				"the first listing should have cached the numbers");

		Files.writeString(store.resolve("run_cached").resolve("rvf").resolve("results.json"),
				"{ this is not json");

		List<ValidationRunCatalogue.RunSummary> second = catalogue().list(50);
		assertEquals(1, second.size());
		assertEquals(Long.valueOf(77L), second.get(0).runId());
		assertEquals(Integer.valueOf(120), second.get(0).totalTestsRun());
		assertEquals(Integer.valueOf(4), second.get(0).totalFailures());
		assertEquals("packed.zip", second.get(0).testFileName());
	}

	@Test
	void anUnreadableSidecarFallsBackToTheReport() throws IOException {
		// Truncated by a crash mid-write, or written by an older version. The
		// report is still the source of truth and must win.
		writeRun("run_bad_cache", "COMPLETE", report(88L, "real.zip", 9, 1));
		Path rvf = store.resolve("run_bad_cache").resolve("rvf");
		Files.writeString(rvf.resolve("summary.json"), "{\"validationConfig\": {\"runId\": ");

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(Long.valueOf(88L), runs.get(0).runId());
		assertEquals(Integer.valueOf(9), runs.get(0).totalTestsRun());
	}

	@Test
	void aFinishedRunDoesNotCostAProgressRead() throws IOException {
		// Only the in-flight card shows progress or submission time; the run
		// table shows neither. Reading them for every finished run is two
		// network round trips per row that nothing displays.
		writeRun("run_done", "COMPLETE", report(5L, "done.zip", 3, 0), "[3] of [3] assertions are completed.");
		Files.writeString(store.resolve("run_done").resolve("rvf").resolve("submitted.txt"),
				"2026-09-10T01:00:00Z");

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertNull(runs.get(0).progress(), "a finished run's progress is not read");
		assertNull(runs.get(0).submitted(), "nor its submission time");
		assertEquals(Long.valueOf(5L), runs.get(0).runId());
	}

	@Test
	void aRunInFlightStillCostsThemBecauseTheCardShowsThem() throws IOException {
		writeRun("run_live", "RUNNING", null, "[7] of [409] assertions are completed.");
		Files.writeString(store.resolve("run_live").resolve("rvf").resolve("submitted.txt"),
				"2026-09-10T01:00:00Z");

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals("[7] of [409] assertions are completed.", runs.get(0).progress());
		assertEquals("2026-09-10T01:00:00Z", runs.get(0).submitted());
	}

	@Test
	void ignoresDirectoriesThatAreNotRuns() throws IOException {
		writeRun("real_run", "COMPLETE", report(1L, "x.zip", 1, 0));
		// This is what an uploaded release looks like in the same store.
		Files.createDirectories(store.resolve("files_to_validate"));
		Files.writeString(store.resolve("files_to_validate").resolve("release.zip"), "not json");

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(1, runs.size());
		assertEquals("real_run", runs.get(0).storageLocation());
	}

	@Test
	void newestFirstByStateFileNotByDirectory() throws IOException {
		writeRun("older", "COMPLETE", report(1L, "a.zip", 1, 0));
		writeRun("newer", "COMPLETE", report(2L, "b.zip", 2, 0));
		// A run whose directory is old but which has just finished must sort
		// first, which is why the state file is what gets compared.
		Files.setLastModifiedTime(store.resolve("older/rvf/state.txt"),
				java.nio.file.attribute.FileTime.fromMillis(1_000L));
		Files.setLastModifiedTime(store.resolve("newer/rvf/state.txt"),
				java.nio.file.attribute.FileTime.fromMillis(9_000_000_000L));

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		assertEquals(List.of("newer", "older"), runs.stream().map(ValidationRunCatalogue.RunSummary::storageLocation).toList());
	}

	@Test
	void honoursTheLimit() throws IOException {
		for (int i = 0; i < 5; i++) {
			writeRun("run_" + i, "COMPLETE", report(i, "f.zip", 1, 0));
		}
		assertEquals(2, catalogue().list(2).size());
	}

	@Test
	void survivesAReportThatIsNotValidJson() throws IOException {
		writeRun("broken", "COMPLETE", "{ this is not json");

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(50);

		// The run still appears with its state; one unreadable report must not
		// remove every other run from the list.
		assertEquals(1, runs.size());
		assertEquals("broken", runs.get(0).storageLocation());
		assertEquals("COMPLETE", runs.get(0).state());
		assertNull(runs.get(0).runId());
	}

	@Test
	void emptyWhenTheStoreDoesNotExistYet() {
		ValidationJobResourceConfig config = new ValidationJobResourceConfig();
		config.setUseCloud(false);
		config.setLocal(new ResourceConfiguration.Local(relativeStore(store.resolve("nothing-here"))));
		ValidationRunCatalogue catalogue = new ValidationRunCatalogue();
		ReflectionTestUtils.setField(catalogue, "jobResourceConfig", config);

		assertTrue(catalogue.list(50).isEmpty());
	}

	@Test
	void reportsWhatARunningJobIsDoingNow() throws IOException {
		// RVF appends a line per phase, so the END of the file is the current
		// phase. Taken from a real run: three phases had started.
		writeRun("nightly-16222", "RUNNING", null,
				"RVF assertions validation started\n"
				+ "Drools rules validation started\n"
				+ "MRCM validation started\n");

		ValidationRunCatalogue.RunSummary r = catalogue().list(50).get(0);

		assertEquals("RUNNING", r.state());
		assertEquals("MRCM validation started", r.progress());
		assertNull(r.runId());
	}

	@Test
	void progressIsAbsentRatherThanBlankWhenThereIsNone() throws IOException {
		writeRun("queued", "QUEUED", null);
		assertNull(catalogue().list(50).get(0).progress());
	}

	@Test
	void aRunningJobSortsAheadOfAnOlderFinishedOne() throws IOException {
		// Progress moves while state does not, so the ordering has to consider
		// both - otherwise a long run slides down the list as it works.
		writeRun("finished", "COMPLETE", report(1L, "old.zip", 5, 0));
		writeRun("running", "RUNNING", null, "MRCM validation started\n");
		Files.setLastModifiedTime(store.resolve("finished/rvf/state.txt"),
				java.nio.file.attribute.FileTime.fromMillis(1_000L));
		Files.setLastModifiedTime(store.resolve("running/rvf/state.txt"),
				java.nio.file.attribute.FileTime.fromMillis(2_000L));
		Files.setLastModifiedTime(store.resolve("running/rvf/progress.txt"),
				java.nio.file.attribute.FileTime.fromMillis(9_000_000_000L));

		assertEquals("running", catalogue().list(50).get(0).storageLocation());
	}

	private void writeRunChannel(String location, String runChannel) throws IOException {
		Files.writeString(store.resolve(location).resolve("rvf").resolve("runChannel.txt"), runChannel);
	}

	/** The service that writes a real run's files, pointed at this store. */
	private ValidationReportService reportWriter() {
		ValidationJobResourceConfig config = new ValidationJobResourceConfig();
		config.setUseCloud(false);
		config.setLocal(new ResourceConfiguration.Local(relativeStore(store)));
		ValidationReportService writer = new ValidationReportService();
		ReflectionTestUtils.setField(writer, "jobResourceConfig", config);
		writer.init();
		return writer;
	}

	private static List<String> locations(List<ValidationRunCatalogue.RunSummary> runs) {
		return runs.stream().map(ValidationRunCatalogue.RunSummary::storageLocation).toList();
	}

	@Test
	void aRunInFlightShowsItsRunChannelBeforeItHasAReport() throws IOException {
		writeRun("run_live", "RUNNING", null, "loading");
		writeRunChannel("run_live", "daily");

		ValidationRunCatalogue.RunSummary r = catalogue().list(50).get(0);

		assertEquals("daily", r.runChannel());
	}

	@Test
	void aRunWithoutAChannelListsWithNone() throws IOException {
		// Every run in the store today, and every run from a caller that does
		// not send one. Listed as before, with no channel rather than a guess.
		writeRun("run_plain", "COMPLETE", report(5L, "plain.zip", 3, 0));

		ValidationRunCatalogue.RunSummary r = catalogue().list(50).get(0);

		assertNull(r.runChannel());
		assertEquals(Long.valueOf(5L), r.runId());
	}

	@Test
	void theRunChannelOfAFinishedRunComesFromWhatTheServerWrote() throws Exception {
		// Not a hand-written fixture: the report service writes the files the
		// way a real run does, and the catalogue reads them back. This is what
		// catches the channel being dropped between the request and the report.
		ValidationReportService writer = reportWriter();
		ValidationRunConfig run = new ValidationRunConfig().addRunId(31L).addStorageLocation("run_prod")
				.addRunChannel("prod");

		writer.writeRunChannel(run.getRunChannel(), "run_prod");
		writer.writeState(ValidationReportService.State.QUEUED, "run_prod");
		writer.writeResults(new ValidationStatusReport(run), ValidationReportService.State.COMPLETE, "run_prod");
		// The file is gone, so only the report and its sidecar can answer.
		Files.delete(store.resolve("run_prod").resolve("rvf").resolve("runChannel.txt"));

		ValidationRunCatalogue c = catalogue();
		assertEquals("prod", c.list(50).get(0).runChannel(), "read from the report");
		assertEquals("prod", c.list(50).get(0).runChannel(), "read from the sidecar the first listing wrote");
	}

	@Test
	void aSidecarFromBeforeRunChannelsIsReplacedSoTheRunChannelShows() throws IOException {
		// Version 2 sidecars hold no channel. Trusting one would hide the
		// channel of every run listed before this change, even though each
		// report records it.
		writeRun("run_v2", "COMPLETE", report(45L, "v2.zip", 9, 0)
				.replace("\"runId\": 45,", "\"runId\": 45, \"runChannel\": \"prod\","));
		Files.writeString(store.resolve("run_v2/rvf/summary.json"), """
				{"summaryVersion": 2, "validationConfig": {"runId": 45}, "TestResult": {"assertionPacks": []}}
				""");

		assertEquals("prod", catalogue().list(50).get(0).runChannel());
	}

	@Test
	void filteringByRunChannelHappensBeforeTheLimit() throws IOException {
		// Daily runs outnumber production ones about thirty to one. Filtering
		// after the limit would return no production run at all whenever the
		// newest page held only daily ones.
		writeRun("prod_old", "COMPLETE", report(1L, "p.zip", 1, 0));
		writeRunChannel("prod_old", "prod");
		store.resolve("prod_old/rvf/state.txt").toFile().setLastModified(1_000_000L);
		for (int i = 0; i < 3; i++) {
			writeRun("daily_" + i, "COMPLETE", report(10L + i, "d.zip", 1, 0));
			writeRunChannel("daily_" + i, "daily");
		}

		List<ValidationRunCatalogue.RunSummary> runs = catalogue().list(1, "prod");

		assertEquals(List.of("prod_old"), locations(runs));
	}

	@Test
	void aRunChannelFilterMatchesExactlyAndSkipsRunsWithoutOne() throws IOException {
		writeRun("a", "COMPLETE", report(1L, "a.zip", 1, 0));
		writeRunChannel("a", "prod");
		writeRun("b", "COMPLETE", report(2L, "b.zip", 1, 0));
		writeRunChannel("b", "prod-backtest");
		writeRun("c", "COMPLETE", report(3L, "c.zip", 1, 0));

		assertEquals(List.of("a"), locations(catalogue().list(50, "prod")));
		assertEquals(3, catalogue().list(50, null).size(), "no filter lists every run");
	}

	@Test
	void aRunQueuedIntoAReusedLocationShowsItsOwnRunChannel() throws Exception {
		// The previous run's report and sidecar stay until the new run writes
		// its own report. The row must agree with the filter, which reads the
		// file, rather than show the old run's channel.
		ValidationReportService writer = reportWriter();
		ValidationRunConfig old = new ValidationRunConfig().addRunId(1L).addStorageLocation("reused")
				.addRunChannel("daily");
		writer.writeRunChannel("daily", "reused");
		writer.writeState(ValidationReportService.State.QUEUED, "reused");
		writer.writeResults(new ValidationStatusReport(old), ValidationReportService.State.COMPLETE, "reused");
		ValidationRunCatalogue c = catalogue();
		assertEquals("daily", c.list(50).get(0).runChannel(), "the first listing writes the sidecar");

		writer.writeRunChannel("prod", "reused");
		writer.writeState(ValidationReportService.State.QUEUED, "reused");

		assertEquals("prod", c.list(50).get(0).runChannel());
		assertEquals(List.of("reused"), locations(c.list(50, "prod")));
	}

	@Test
	void aFinishedRunWhoseReportHasNoRunChannelTakesItFromTheFile() throws IOException {
		// A report written by an older worker during a rollout records no
		// channel, though the API wrote the file at submission.
		writeRun("rollout", "COMPLETE", report(7L, "r.zip", 2, 0));
		writeRunChannel("rollout", "daily");
		ValidationRunCatalogue c = catalogue();

		assertEquals("daily", c.list(50).get(0).runChannel());
		Files.delete(store.resolve("rollout/rvf/runChannel.txt"));
		assertEquals("daily", c.list(50).get(0).runChannel(), "kept in the sidecar the first listing wrote");
	}

	@Test
	void aFinishedRunIsListedFromMemoryOnceRead() throws IOException {
		// A finished run cannot change, so a listing that has read it once does
		// not pay a network round trip for it again. Proved by taking away both
		// files it could be read from.
		writeRun("kept", "COMPLETE", report(31L, "kept.zip", 12, 2));
		ValidationRunCatalogue c = catalogue();
		c.list(50);
		Path rvf = store.resolve("kept/rvf");
		Files.delete(rvf.resolve("summary.json"));
		Files.writeString(rvf.resolve("results.json"), "{ this is not json");

		ValidationRunCatalogue.RunSummary again = c.list(50).get(0);

		assertEquals(Long.valueOf(31L), again.runId());
		assertEquals(Integer.valueOf(2), again.totalFailures());
	}

	@Test
	void aLocationThatFinishesAgainIsReadAgain() throws IOException {
		// A re-run into the same location rewrites the state file, and the row
		// must then come from the new report, not from memory.
		writeRun("again", "COMPLETE", report(1L, "first.zip", 5, 0));
		ValidationRunCatalogue c = catalogue();
		assertEquals(Long.valueOf(1L), c.list(50).get(0).runId());

		writeRun("again", "COMPLETE", report(2L, "second.zip", 5, 3));
		Files.delete(store.resolve("again/rvf/summary.json"));
		Files.setLastModifiedTime(store.resolve("again/rvf/state.txt"),
				java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 60_000L));

		ValidationRunCatalogue.RunSummary row = c.list(50).get(0);
		assertEquals(Long.valueOf(2L), row.runId());
		assertEquals(Integer.valueOf(3), row.totalFailures());
	}

	@Test
	void aRunWhoseReportCouldNotBeReadIsTriedAgain() throws IOException {
		// The failure may have been a passing one on a network mount, so it is
		// not remembered.
		writeRun("flaky", "COMPLETE", "{ not yet json");
		ValidationRunCatalogue c = catalogue();
		assertNull(c.list(50).get(0).runId());

		Files.writeString(store.resolve("flaky/rvf/results.json"), report(9L, "f.zip", 4, 1));

		assertEquals(Long.valueOf(9L), c.list(50).get(0).runId());
	}
}
