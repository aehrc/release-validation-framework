package org.ihtsdo.rvf.core.service.duck;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whether a package ships Delta and Full files decides which tables the run derives and which assertions
 * it runs. SNOMED International plans to add an optional Edition/Extension/Derivative scope tag to RF2
 * file names from the July 2027 International Edition, and an optional From-To range after "Delta".
 * Current names are covered by DuckDbValidationServiceTest's run tests.
 */
class DuckShippedFileNamingTest {

	@Test
	void aPackageWithScopeTaggedNamesShipsDeltaAndFull(@TempDir Path release) throws Exception {
		touch(release, "Delta/Terminology/sct2_ConceptEdition_Delta_INT_20270701.txt");
		touch(release, "Full/Terminology/sct2_ConceptEdition_Full_INT_20270701.txt");

		assertEquals(new DuckDbValidationService.Shipped(true, true), DuckDbValidationService.Shipped.in(release));
	}

	@Test
	void aDeltaWithAFromToRangeIsStillADelta(@TempDir Path release) throws Exception {
		touch(release, "Delta/Terminology/sct2_ConceptExtension_Delta20270101-20270701_NZ1000210_20270701.txt");

		assertEquals(new DuckDbValidationService.Shipped(true, false), DuckDbValidationService.Shipped.in(release));
	}

	@Test
	void aSnapshotOnlyPackageShipsNeither(@TempDir Path release) throws Exception {
		touch(release, "Snapshot/Terminology/sct2_ConceptEdition_Snapshot_INT_20270701.txt");

		assertEquals(new DuckDbValidationService.Shipped(false, false), DuckDbValidationService.Shipped.in(release));
	}

	private static void touch(Path root, String relative) throws Exception {
		final Path p = root.resolve(relative);
		Files.createDirectories(p.getParent());
		Files.writeString(p, "id\teffectiveTime\tactive\tmoduleId\tdefinitionStatusId\n");
	}
}
