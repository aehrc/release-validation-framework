package org.ihtsdo.rvf.core.service;

import org.ihtsdo.otf.resourcemanager.ManualResourceConfiguration;
import org.ihtsdo.otf.resourcemanager.ResourceConfiguration;
import org.ihtsdo.otf.resourcemanager.ResourceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Keeping a release, and reporting it under the name a validation can ask for.
 *
 * <p>The name is the contract, and it is the easy thing to get wrong.
 * {@code ReleaseAcquisitionService} resolves {@code previousRelease} by reading
 * that exact string as a filename from release storage, so a catalogue that
 * reported anything else - a version, a schema-style name, a path - would list
 * releases that cannot then be requested. Every test here is about that
 * round trip.
 */
class StoredReleaseCatalogueTest {

	/*
	 * A RELATIVE directory, and not @TempDir, for a reason worth stating.
	 * ResourceConfiguration.normalisePath() strips a leading '/', so an absolute
	 * store path silently becomes relative to the process working directory: an
	 * earlier version of this test passed an absolute @TempDir and its files
	 * landed under ./data/work/tmp/junit-*, inside the repository. Production has
	 * the same semantics, so the test uses them too.
	 */
	private final Path root = Path.of("target", "release-store-test-" + System.nanoTime());

	@AfterEach
	void cleanUp() throws IOException {
		if (Files.isDirectory(root)) {
			try (var paths = Files.walk(root)) {
				paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
					try {
						Files.delete(p);
					} catch (IOException ignored) {
						// best effort under target/
					}
				});
			}
		}
	}

	private StoredReleaseCatalogue catalogue() {
		return catalogue(true);
	}

	private StoredReleaseCatalogue catalogue(boolean backfillEnabled) {
		ResourceConfiguration config = new ManualResourceConfiguration(false, false,
				new ResourceConfiguration.Local(root.toString() + "/"), null);
		return new StoredReleaseCatalogue(new ResourceManager(config, new DefaultResourceLoader()), Runnable::run,
				backfillEnabled);
	}

	private static final byte[] ORIGINAL = "PK\u0003\u0004 rf2".getBytes();

	private MockMultipartFile release(String filename) {
		return new MockMultipartFile("file", filename, "application/zip", ORIGINAL);
	}

	@Test
	void aKeptReleaseIsReportedUnderTheNameAValidationWillAskFor() throws Exception {
		StoredReleaseCatalogue catalogue = catalogue();

		String name = catalogue.store(release("SnomedCT_AU_20260731.zip"), "au", "20260731", null);

		assertEquals("SnomedCT_AU_20260731.zip", name,
				"the returned name is what the caller passes back as previousRelease");
		assertTrue(catalogue.names().contains(name));
		assertTrue(catalogue.contains(name));
		assertTrue(Files.exists(root.resolve("SnomedCT_AU_20260731.zip")));
	}

	@Test
	void productAndVersionDoNotRenameTheStoredPackage() throws Exception {
		// They are MySQL's schema-naming convention. Honouring them here would
		// produce a name release storage cannot resolve.
		String name = catalogue().store(release("SnomedCT_AU_20260731.zip"), "au", "20260731", null);

		assertEquals("SnomedCT_AU_20260731.zip", name);
		assertFalse(name.startsWith("rvf_"), "rvf_{product}_{version} is a schema name, not a filename");
	}

	@Test
	void severalKeptReleasesAreListedSortedAndChronological() throws Exception {
		StoredReleaseCatalogue catalogue = catalogue();
		catalogue.store(release("SnomedCT_AU_20260731.zip"), "au", "20260731", null);
		catalogue.store(release("SnomedCT_AU_20260630.zip"), "au", "20260630", null);
		catalogue.store(release("SnomedCT_INT_20260801.zip"), "int", "20260801", null);

		assertEquals(3, catalogue.names().size());
		assertEquals("SnomedCT_AU_20260630.zip", catalogue.names().iterator().next(),
				"sorted, and release names sort chronologically within a product by construction");
	}

	@Test
	void onlyZipPackagesAreOffered() throws Exception {
		StoredReleaseCatalogue catalogue = catalogue();
		catalogue.store(release("SnomedCT_AU_20260731.zip"), "au", "20260731", null);
		Files.writeString(root.resolve("notes.txt"), "left here by a human");
		Files.writeString(root.resolve("manifest.xml"), "<manifest/>");

		assertEquals(Set.of("SnomedCT_AU_20260731.zip"), catalogue.names(),
				"a release is an RF2 package; anything else in the directory is not one");
	}

	@Test
	void anUnknownNameIsAbsentRatherThanAnError() {
		StoredReleaseCatalogue catalogue = catalogue();

		assertFalse(catalogue.contains("SnomedCT_AU_19990101.zip"));
		assertFalse(catalogue.contains(null), "a null previousRelease is simply not available");
		assertFalse(catalogue.contains("  "));
	}

	@Test
	void anEmptyStoreIsNoReleasesNotAFailure() {
		assertEquals(Set.of(), catalogue().names(),
				"a fresh deployment keeps nothing yet and should say so plainly");
	}

	@Test
	void theStoreDirectoryIsRelativeToTheWorkingDirectory() throws Exception {
		// Pins the normalisePath() behaviour that made an absolute path silently
		// wrong. If this ever starts resolving absolutely, deployments that mount
		// a share and configure it with a leading slash change meaning.
		catalogue().store(release("SnomedCT_AU_20260731.zip"), "au", "20260731", null);

		assertTrue(Files.exists(Path.of("").toAbsolutePath().resolve(root)
						.resolve("SnomedCT_AU_20260731.zip")),
				"the configured path resolves against the process working directory");
	}

	@Test
	void aPackageWithNoFilenameIsRefusedWithTheReason() {
		MockMultipartFile nameless = new MockMultipartFile("file", "", "application/zip", "PK".getBytes());

		IOException e = assertThrows(IOException.class,
				() -> catalogue().store(nameless, "au", "20260731", null));
		assertTrue(e.getMessage().contains("filename"),
				"the filename IS the name a validation asks for, so its absence is the whole problem");
	}

	/*
	 * The two tests below cover packages that did not arrive through store():
	 * the four already in production, and any copied into the mount by hand.
	 * The controller test covers packages kept through the API. Hashing runs in
	 * line here (catalogue() passes Runnable::run), so by the second describe()
	 * the package has been hashed, whether the first describe() hashed it or
	 * queued it.
	 */

	@Test
	void aPackageCopiedInByHandGetsItsChecksumButNoOrigin() throws Exception {
		byte[] bytes = "PK\u0003\u0004 copied by hand".getBytes();
		Files.createDirectories(root);
		Files.write(root.resolve("SnomedCT_AU_20260831.zip"), bytes);
		StoredReleaseCatalogue catalogue = catalogue();

		catalogue.describe();
		KeptRelease hashed = catalogue.describe().get(0);

		assertEquals(sha256(bytes), hashed.sha256());
		assertEquals(Long.valueOf(bytes.length), hashed.sizeBytes());
		assertNull(hashed.keptBy(), "nobody kept it through the API, and nobody is guessed");
		assertNull(hashed.keptAt());
	}

	@Test
	void aPackageReplacedByHandIsNotReportedWithTheOldChecksum() throws Exception {
		StoredReleaseCatalogue catalogue = catalogue();
		catalogue.store(release("SnomedCT_AU_20260831.zip"), "au", "20260831", "pipeline");
		Path stored = root.resolve("SnomedCT_AU_20260831.zip");
		byte[] replacement = "PK\u0003\u0004 different bytes".getBytes();
		Files.write(stored, replacement);
		// A later time than the record holds, as any rewrite would leave. Set
		// explicitly so the test does not depend on the clock moving between writes.
		Files.setLastModifiedTime(stored,
				FileTime.fromMillis(Files.getLastModifiedTime(stored).toMillis() + 5_000));

		KeptRelease stale = catalogue.describe().get(0);
		assertNotEquals(sha256(ORIGINAL), stale.sha256(),
				"the recorded checksum is of bytes that are no longer there");
		assertNull(stale.keptBy(), "nor did 'pipeline' keep these bytes");

		KeptRelease rehashed = catalogue.describe().get(0);
		assertEquals(sha256(replacement), rehashed.sha256());
		assertNull(rehashed.keptBy());
	}

	@Test
	void aWorkerWithBackfillOffNeverHashesThePackages() throws Exception {
		// Workers share the store but serve validations, not listings. One
		// started for a validation must not first read every unrecorded package.
		Files.createDirectories(root);
		Files.write(root.resolve("SnomedCT_AU_20260831.zip"), "PK\u0003\u0004 copied by hand".getBytes());
		StoredReleaseCatalogue worker = catalogue(false);

		worker.hashUnrecordedPackagesAtStartup();
		worker.describe();

		assertNull(worker.describe().get(0).sha256());
		assertFalse(Files.exists(root.resolve("SnomedCT_AU_20260831.zip" + StoredReleaseCatalogue.RECORD_SUFFIX)),
				"no record is written, so the API still hashes it");
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}
}
