package org.ihtsdo.rvf.core.service;

import org.ihtsdo.rvf.core.service.util.RF2FileTableMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ExtendWith(SpringExtension.class)
class RF2FileTableMapperTest {
	
	private static final String[] INT_DELTA_FILES = {
			"der2_cRefset_AssociationReferenceDelta_INT_20150131.txt",
			"der2_cRefset_AttributeValueDelta_INT_20150131.txt",
			"der2_Refset_SimpleDelta_INT_20150131.txt",
			"der2_cRefset_LanguageDelta-en_INT_20150131.txt",
			"der2_iisssccRefset_ExtendedMapDelta_INT_20150131.txt",
			"der2_iissscRefset_ComplexMapDelta_INT_20150131.txt",
			"der2_sRefset_SimpleMapDelta_INT_20150131.txt",
			"sct2_Concept_Delta_INT_20150131.txt",
			"sct2_Description_Delta-en_INT_20150131.txt",
			"sct2_Relationship_Delta_INT_20150131.txt",
			"sct2_StatedRelationship_Delta_INT_20150131.txt",
			"sct2_TextDefinition_Delta-en_INT_20150131.txt",
			"xder2_sscccRefset_ExpressionAssociationDelta_INT_20150714.txt",
			"xder2_scccRefset_MapCorrelationOriginDelta_INT_20150714.txt"
			};
	
	private static final String[] SPANISH_DELTA_FILES = {
			"der2_cRefset_AssociationReferenceSpanishExtensionDelta_INT_20141031.txt",
			"der2_cRefset_AttributeValueSpanishExtensionDelta_INT_20141031.txt",
			"der2_cRefset_LanguageSpanishExtensionDelta-es_INT_20141031.txt",
			"der2_Refset_SimpleSpanishExtensionDelta_INT_20141031.txt",
			"sct2_Concept_SpanishExtensionDelta_INT_20141031.txt",
			"sct2_Description_SpanishExtensionDelta-es_INT_20141031.txt",
			"sct2_Relationship_SpanishExtensionDelta_INT_20141031.txt",
			"sct2_StatedRelationship_SpanishExtensionDelta_INT_20141031.txt",
			"sct2_TextDefinition_SpanishExtensionDelta-es_INT_20141031.txt"
	};
	
	
	private static final String[] INT_EXPECTED_DELTA = {
			"associationrefset_d",
			"attributevaluerefset_d",
			"simplerefset_d",
			"langrefset_d",
			"extendedmaprefset_d",
			"complexmaprefset_d",
			"simplemaprefset_d",
			"concept_d",
			"description_d",
			"relationship_d",
			"stated_relationship_d",
			"textdefinition_d",
			"expressionassociationrefset_d",
			"mapcorrelationoriginrefset_d"
		};
	
	private static final String[] EXTENSION_EXPECTED_DELTA = {
			"associationrefset_d",
			"attributevaluerefset_d",
			"langrefset_d",
			"simplerefset_d",
			"concept_d",
			"description_d",
			"relationship_d",
			"stated_relationship_d",
			"textdefinition_d"				
		};

	private static final String [] GPFP_DELTA_FILES = {
		"der2_cRefset_GPFPAssociationReferenceDelta_INT_20141031.txt",
		"der2_cRefset_GPFPAttributeValueDelta_INT_20141031.txt",
		"der2_cRefset_GPFPLanguageDelta-es_INT_20141031.txt",
		"der2_Refset_GPFPSimpleDelta_INT_20141031.txt",
		"sct2_Concept_GPFPDelta_INT_20141031.txt",
		"sct2_Description_GPFPDelta-es_INT_20141031.txt",
		"sct2_Relationship_GPFPDelta_INT_20141031.txt",
		"sct2_StatedRelationship_GPFPDelta_INT_20141031.txt",
		"sct2_TextDefinition_GPFPDelta-en_INT_20141031.txt"
	};

	private static final String[] GPFP_EXPECTED_DELTA = {
		"associationrefset_d",
		"attributevaluerefset_d",
		"langrefset_d",
		"simplerefset_d",
		"concept_d",
		"description_d",
		"relationship_d",
		"stated_relationship_d",
		"textdefinition_d"	
	};
	
	private static final String[] INT_PREVIEW_DELTA_FILES = {
		"xder2_cRefset_AssociationReferenceDelta_INT_20150131.txt",
		"xsct2_Relationship_Delta_INT_20150131.txt",
	};
	
	private static final String[] EXPECTED_INT_PREVIEW_DELTA = {
		"associationrefset_d",
		"relationship_d"
	};
	
	@Test
	void testInternationalDeltaFiles() {
		int i = 0;
		assertEquals(INT_DELTA_FILES.length, INT_EXPECTED_DELTA.length);
		for (final String fileName : INT_DELTA_FILES) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(INT_EXPECTED_DELTA[i++], tableName);
		}
	}
	
	@Test
	void testInternationalSnapshotFiles() {
		testSnapshot(INT_DELTA_FILES, INT_EXPECTED_DELTA);
	}

	
	@Test
	void testInternationalFullFiles() {
		testFull(INT_DELTA_FILES, INT_EXPECTED_DELTA);
	}


	@Test
	void testSpanishDeltaFiles() {

		assertEquals(SPANISH_DELTA_FILES.length, EXTENSION_EXPECTED_DELTA.length);
		int i=0;
		for (final String fileName : SPANISH_DELTA_FILES) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(EXTENSION_EXPECTED_DELTA[i++], tableName);
		}
	}
	
	@org.junit.jupiter.api.Test
	void testSpanishSnapshotFiles() {
		testSnapshot(SPANISH_DELTA_FILES, EXTENSION_EXPECTED_DELTA);
	}
	
	@Test
	void testSpanishFullFiles() {
		testFull(SPANISH_DELTA_FILES, EXTENSION_EXPECTED_DELTA);
	}
	
	@org.junit.jupiter.api.Test
	void testGPFPDeltaFiles() {
		assertEquals(GPFP_DELTA_FILES.length, GPFP_EXPECTED_DELTA.length);
		int i=0;
		for (final String fileName : GPFP_DELTA_FILES) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(GPFP_EXPECTED_DELTA[i++], tableName);
		}
	}
	
	@org.junit.jupiter.api.Test
	void testGPFPSnapshotFiles() {
		testSnapshot(GPFP_DELTA_FILES, GPFP_EXPECTED_DELTA);
	}
	
	@Test
	void testGPFPFullFiles() {
		testFull(GPFP_DELTA_FILES, GPFP_EXPECTED_DELTA);
	}
	
	@Test
	void testDenmarkFiles() {
		String[] dkDeltas = {"sct2_Concept_Delta_DK1000005_20160215.txt"};
		String[] expected ={"concept_d"};
		int i=0;
		for (final String fileName : dkDeltas) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(expected[i++], tableName);
		}
	}
	@Test
	void testTechPreviewFiles() {
		assertEquals(INT_PREVIEW_DELTA_FILES.length, EXPECTED_INT_PREVIEW_DELTA.length);
		int i=0;
		for (final String fileName : INT_PREVIEW_DELTA_FILES) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(EXPECTED_INT_PREVIEW_DELTA[i++], tableName);
		}
	}
	/**
	 * DELIBERATE DIVERGENCE FROM IHTSDO.
	 *
	 * <p>Upstream maps both SimpleMap variants to one table, using the single
	 * pattern {@code der2_.*Refset_.*SimpleMap}, and asserts both yield
	 * {@code simplemaprefset_d}. This fork keeps them separate, because the two
	 * tables are not interchangeable: {@code maptarget} is {@code varchar(32)}
	 * in {@code simplemaprefset_d} and {@code bigint(20)} in
	 * {@code isimplemaprefset_d}.
	 *
	 * <p>Collapsing them routes the integer simple map into the varchar table.
	 * On the AU daily build {@code isimplemaprefset_active} carries 51,791
	 * rows, so this is live content rather than a theoretical case.
	 *
	 * <p>If this test is ever "corrected" back to upstream's expectation, check
	 * first whether the two tables still differ. If they have been unified,
	 * upstream is right and the mapper should follow.
	 */
	@Test
	void testSimpleMapFilenames() {
		assertEquals("isimplemaprefset_d",
				RF2FileTableMapper.getLegacyTableName("der2_iRefset_SimpleMapDelta_INT_20150131.txt"));
		assertEquals("simplemaprefset_d",
				RF2FileTableMapper.getLegacyTableName("der2_sRefset_SimpleMapDelta_INT_20150131.txt"));
	}

	private void testSnapshot(final String[] deltaFiles, final String[] expectedDeltaResults) {
		final String[] snapshotFiles = new String[deltaFiles.length];
		for (int i=0; i < snapshotFiles.length; i++) {
			snapshotFiles[i] = deltaFiles[i].replace("Delta", "Snapshot");
		}
		final String[] expected = new String[expectedDeltaResults.length];
		for (int i=0;i<expected.length;i++) {
			expected[i] = expectedDeltaResults[i].replace("_d", "_s");
		}
		int i = 0;
		assertEquals(snapshotFiles.length, expected.length);
		for (final String fileName : snapshotFiles) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(expected[i++], tableName);
		}
	}
	
	private void testFull(final String[] deltaFiles, final String[] expectedDeltaResults) {
		final String[] snapshotFiles = new String[deltaFiles.length];
		for (int i=0; i < snapshotFiles.length; i++) {
			snapshotFiles[i] = deltaFiles[i].replace("Delta", "Full");
		}
		final String[] expected = new String[expectedDeltaResults.length];
		for (int i=0;i<expected.length;i++) {
			expected[i] = expectedDeltaResults[i].replace("_d", "_f");
		}
		int i = 0;
		assertEquals(snapshotFiles.length, expected.length);
		for (final String fileName : snapshotFiles) {
			final String tableName = RF2FileTableMapper.getLegacyTableName(fileName);
			assertEquals(expected[i++], tableName);
		}
	}

	/**
	 * SNOMED International plans to add an optional Edition/Extension/Derivative scope tag after the
	 * content type of every RF2 file name from the July 2027 International Edition. Its briefing note
	 * also shows the tag inside the content subtype for some refsets. A name that maps to no table is
	 * never loaded, and the assertions then run against an empty table. The table names are the contract
	 * with the assertion SQL.
	 */
	@ParameterizedTest(name = "{0}")
	@CsvSource({
		"sct2_ConceptEdition_Snapshot_INT_20270701.txt, concept_s",
		"xsct2_ConceptEdition_Snapshot_INT_20270701.txt, concept_s",
		"sct2_ConceptExtension_Delta_NZ1000210_20271001.txt, concept_d",
		"sct2_ConceptEdition_Delta20270101-20270701_INT_20270701.txt, concept_d",
		"sct2_DescriptionEdition_Full-en_INT_20270701.txt, description_f",
		"sct2_TextDefinitionEdition_Snapshot-en_INT_20270701.txt, textdefinition_s",
		"sct2_RelationshipEdition_Snapshot_INT_20270701.txt, relationship_s",
		"sct2_StatedRelationshipEdition_Snapshot_INT_20270701.txt, stated_relationship_s",
		"sct2_RelationshipConcreteValuesEdition_Snapshot_INT_20270701.txt, relationship_concrete_values_s",
		"sct2_IdentifierExtension_Snapshot_AU1000036_20270731.txt, identifier_s",
		"sct2_sRefsetEdition_OWLExpressionSnapshot_INT_20270701.txt, owlexpressionrefset_s",
		"der2_cRefsetExtension_LanguageSnapshot-en-au_AU1000036_20270731.txt, langrefset_s",
		"der2_cRefsetEdition_AssociationSnapshot_INT_20270701.txt, associationrefset_s",
		"der2_cRefsetEdition_AttributeValueSnapshot_INT_20270701.txt, attributevaluerefset_s",
		"der2_RefsetDerivative_GPFPSimpleSnapshot_INT_20270331.txt, simplerefset_s",
		"der2_sRefsetEdition_SimpleMapSnapshot_INT_20270701.txt, simplemaprefset_s",
		"der2_iRefsetExtension_SimpleMapSnapshot_AU1000036_20270731.txt, isimplemaprefset_s",
		"der2_iissscRefsetEdition_ComplexMapSnapshot_INT_20270701.txt, complexmaprefset_s",
		"der2_iisssccRefsetEdition_ExtendedMapSnapshot_INT_20270701.txt, extendedmaprefset_s",
		"der2_ssRefsetExtension_ModuleDependencyFull_KR1000267_20270615.txt, moduledependencyrefset_f",
		"der2_cciRefsetExtension_RefsetDescriptorFull_KR1000267_20270615.txt, refsetdescriptor_f",
		"der2_ciRefsetExtension_DescriptionTypeFull_KR1000267_20270615.txt, descriptiontyperefset_f",
		"der2_cissccRefsetEdition_MRCMAttributeDomainSnapshot_INT_20270701.txt, mrcmattributedomainrefset_s",
		"der2_cRefsetEdition_MRCMModuleScopeSnapshot_INT_20270701.txt, mrcmmodulescoperefset_s",
		"der2_ssccRefsetEdition_MRCMAttributeRangeSnapshot_INT_20270701.txt, mrcmattributerangerefset_s",
		"der2_sssssssRefsetEdition_MRCMDomainSnapshot_INT_20270701.txt, mrcmdomainrefset_s",
		"der2_cRefsetExtension_PreferredTermSnapshot_AU1000036_20270731.txt, crefset_s",
		"der2_cRefset_LanguageExtensionSnapshot-en-gb_XX1000000_20270101.txt, langrefset_s",
		"der2_Refset_NCPTSimpleEditionSnapshot_INT_20270101.txt, simplerefset_s",
	})
	void aFileNamedWithTheScopeTagMapsToItsTable(String fileName, String expectedTable) {
		assertEquals(expectedTable, RF2FileTableMapper.getLegacyTableName(fileName));
	}
}
