package org.ihtsdo.rvf.core.service.structure.validation;

import org.ihtsdo.rvf.core.service.structure.listing.ColumnType;
import org.ihtsdo.rvf.core.service.structure.resource.ResourceProvider;
import org.ihtsdo.rvf.core.service.util.RF2FileTableMapper;
import org.ihtsdo.snomed.util.rf2.schema.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

public class ColumnPatternTester {

	private static final Pattern UUID_PATTERN = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
	private static final Pattern DATE_PATTERN = Pattern.compile("^\\d{8}$");
	private static final Pattern BOOLEAN_PATTERN = Pattern.compile("[0-1]");
	private static final Pattern SCTID_PATTERN = Pattern.compile("^\\d{6,18}$");
	private static final Pattern INTEGER_PATTERN = Pattern.compile("\\d+");
	private static final Pattern BLANK = Pattern.compile("^$");
	private static final Pattern NOT_BLANK = Pattern.compile("^(?=\\s*\\S).*$");
	private static final String FILE_NAME_TEST_TYPE = "FileNameTest";
	private static final String COLUMN_COUNT_TEST_TYPE = "ColumnCountTest";
	private static final String ROW_SPACE_TEST_TYPE = "RowSpaceTest";
	private static final String EMPTY_ROW_TEST = "BlankRowTest";
	private static final String COLUMN_HEADING_TEST = "ColumnHeadingTest";
	private static final String COLUMN_VALUE_TEST_TYPE = "ColumnValuesTest";
	private static final String COLUMN_DATE_TEST_TYPE = "ColumnDateTest";
	private static final String COLUMN_BOOLEAN_TEST_TYPE = "ColumnBooleanTest";
	private static final String SCTID_PARTITION_TEST_TYPE = "SctIdPartitionTest";
	public static final String COMPLIANT_FILENAME = "RF2 Compliant filename";

	/**
	 * Lines per unit of parallel work. Large enough that the per-batch overhead
	 * disappears against the per-line work, small enough that a file yields many
	 * batches: the largest file of a real edition is 4.17M lines, so 2,000 gives
	 * about 2,000 batches to spread over the cores.
	 */
	private static final int LINE_BATCH_SIZE = 2_000;

	/**
	 * A hand-written equivalent of one of the patterns above, or null when there
	 * is none and the regex engine must be used.
	 *
	 * <p>Why this exists: on the 1,039MB relationship file of a real edition
	 * (92,283,780 fields) the per-field work costs 11.33s, and reading plus
	 * splitting the same file costs 3.37s. **The regex engine is the entire
	 * difference** - the same checks written as character loops cost 3.80s, so
	 * 2.98x. {@code split("\t", -1)} is not the problem and is left alone.
	 *
	 * <p>Each of these must accept EXACTLY the strings its pattern accepts.
	 * {@code ColumnPatternFastPathTest} asserts that against the patterns
	 * themselves over adversarial and random input, so a mistake here fails the
	 * build rather than silently changing what RVF reports.
	 */
	private interface FastPath {
		boolean matches(String value);
	}

	/**
	 * The fast path for a pattern, or null.
	 *
	 * <p>Keyed on the pattern instance rather than its text: these are the only
	 * seven patterns in this class, and identity keeps the mapping unambiguous if
	 * a future pattern happens to share text with a different flag set.
	 */
	private static FastPath fastPathFor(final Pattern pattern) {
		if (pattern == SCTID_PATTERN) {
			// ^\d{6,18}$
			return v -> v.length() >= 6 && v.length() <= 18 && asciiDigits(v);
		}
		if (pattern == DATE_PATTERN) {
			// ^\d{8}$
			return v -> v.length() == 8 && asciiDigits(v);
		}
		if (pattern == INTEGER_PATTERN) {
			// \d+ under matches(), so one or more digits and nothing else
			return v -> !v.isEmpty() && asciiDigits(v);
		}
		if (pattern == BOOLEAN_PATTERN) {
			// [0-1] under matches(), so exactly one character
			return v -> v.length() == 1 && (v.charAt(0) == '0' || v.charAt(0) == '1');
		}
		if (pattern == BLANK) {
			return String::isEmpty;
		}
		if (pattern == UUID_PATTERN) {
			return ColumnPatternTester::isUuid;
		}
		// NOT_BLANK deliberately has no fast path. Its equivalent is subtle - the
		// lookahead, and the fact that '.' rejects five line-terminator characters
		// so String.isBlank() is NOT equivalent - and measured on 2,246,130 real
		// term values it is worth only 1.55x (0.439s to 0.284s). The regex earns
		// its keep here; see ColumnPatternFastPathTest.notBlankIsNotSimplyIsBlank
		// for the trap that makes a hand-written version harder than it looks.
		return null;
	}

	/** {@code \d} without UNICODE_CHARACTER_CLASS is exactly [0-9]. */
	private static boolean asciiDigits(final String v) {
		for (int i = 0; i < v.length(); i++) {
			final char c = v.charAt(i);
			if (c < '0' || c > '9') {
				return false;
			}
		}
		return true;
	}

	/** ^[0-9a-fA-F]{8}-{4}-{4}-{4}-{12}$ */
	private static boolean isUuid(final String v) {
		if (v.length() != 36) {
			return false;
		}
		for (int i = 0; i < 36; i++) {
			final char c = v.charAt(i);
			if (i == 8 || i == 13 || i == 18 || i == 23) {
				if (c != '-') {
					return false;
				}
			} else if (!isHex(c)) {
				return false;
			}
		}
		return true;
	}

	private static boolean isHex(final char c) {
		return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
	}




	private enum Rf2CoreFileKind {
		CONCEPT, DESCRIPTION, TEXT_DEFINITION, RELATIONSHIP
	}

	private final ValidationLog validationLog;
	private final ResourceProvider resourceManager;
	private final TestReportable testReport;
	private Map<ColumnType, PatternTest> columnTests;
	
	private final Logger logger = LoggerFactory.getLogger(ColumnPatternTester.class.getName());

	public ColumnPatternTester(final ValidationLog validationLog, final ResourceProvider resourceManager, final TestReportable testReport) {
		this.validationLog = validationLog;
		this.resourceManager = resourceManager;
		this.testReport = testReport;
		columnTests = assembleColumnTests();
	}

	public void runTests() {

		// Stats
		final Date startTime = new Date();
		int filesTested = 0;
		long linesTested = 0;

		// for each config file (should only the one)
		final List<String> fileNames = resourceManager.getFileNames();
		final SchemaFactory schemaFactory = new SchemaFactory();
		// Two pools, deliberately. The outer one is unbounded and holds one task
		// per file, each of which spends most of its life reading and waiting; the
		// inner one is fixed at the core count and does the validation. Nothing
		// submitted to the inner pool submits further work, so an outer task
		// waiting on inner tasks cannot starve them - the deadlock that a single
		// shared pool would risk.
		final int cores = Runtime.getRuntime().availableProcessors();
		try (ExecutorService executor = Executors.newCachedThreadPool();
			 ExecutorService lineWorkers = Executors.newFixedThreadPool(cores)) {
			// Caps lines held in memory across every file at once, so a 1GB file
			// cannot be read faster than it is validated.
			final Semaphore batchPermits = new Semaphore(cores * 4);
			List<Future<Long>> tasks = new ArrayList<>();
			for (final String fileName : resourceManager.getFileNamesLargestFirst()) {
				Future<Long> task = executor.submit(
						() -> runTestForFile(fileName, schemaFactory, lineWorkers, batchPermits));
				tasks.add(task);
			}

			for (Future<Long> task : tasks) {
				try {
					long totalLines = task.get();
					if (totalLines > 0) {
						filesTested++;
						linesTested += totalLines;
					}
				} catch (InterruptedException | ExecutionException e) {
					logger.error("Error occurred when executing column validations", e);
				}
			}
			validationLog.info("{} files and {} lines tested in {} milliseconds.", filesTested, linesTested, (new Date().getTime() - startTime.getTime()));
		}
	}

	private long runTestForFile(String fileName, SchemaFactory schemaFactory,
			ExecutorService lineWorkers, Semaphore batchPermits) {
		final Date startTime = new Date();
		long linesTested = 0;
		if (fileName == null) {
			validationLog.executionError("Null file");
			return linesTested;
		}
		if (!fileName.endsWith("txt")) {
			testReport.addError("0-0", startTime, fileName, resourceManager.getFilePath(), "", FILE_NAME_TEST_TYPE, COMPLIANT_FILENAME,
					"Incorrect file extension, should end with a .txt", fileName,null);
			return linesTested;
		}

		TableSchema tableSchema;
		try {
			tableSchema = schemaFactory.createSchemaBean(fileName);
		} catch (final FileRecognitionException e) {
			// log the problem and continue to the next file
			testReport.addError("0-0", startTime, fileName, resourceManager.getFilePath(), "", FILE_NAME_TEST_TYPE, COMPLIANT_FILENAME, e.getMessage(), fileName, null);
			return linesTested;
		}
		if (tableSchema == null) {
			// log the problem and continue to the next file
			testReport.addError("0-0", startTime, fileName, resourceManager.getFilePath(), "", FILE_NAME_TEST_TYPE, COMPLIANT_FILENAME, "unrecognized filename", fileName,null);
			return linesTested;
		}

		final Rf2CoreFileKind coreFileKind = detectCoreFileKind(fileName);
		List<Field> fields = tableSchema.getFields();
		if (fields != null) {
			try (BufferedReader reader = resourceManager.getReader(fileName, StandardCharsets.UTF_8)) {
				final int configColumnCount = fields.size();

				// The header is processed first and alone, because it can REDEFINE
				// the schema: populateExtendedRefsetAdditionalFieldNames replaces
				// the field list that every data line is then validated against.
				final String header = reader.readLine();
				if (header != null) {
					linesTested++;
					if (validateRow(startTime, fileName, header, 1, configColumnCount, header.split("\t", -1).length)) {
						if (havingAdditionalFields(tableSchema)) {
							schemaFactory.populateExtendedRefsetAdditionalFieldNames(tableSchema, header);
							fields = tableSchema.getFields();
						}
						final String[] headerData = header.split("\t", -1);
						int columnIndex = 0;
						for (final Field column : fields) {
							testHeaderValue(headerData[columnIndex], column, startTime, fileName, columnIndex);
							columnIndex++;
						}
					}

					// Data lines, in batches across the worker pool. One file's
					// lines therefore use every core, which is what stops the
					// largest file setting the floor for the whole phase.
					final List<Field> dataFields = fields;
					final List<Future<?>> batches = new ArrayList<>();
					List<String> batch = new ArrayList<>(LINE_BATCH_SIZE);
					long firstLineOfBatch = 2;
					long lineNumber = 1;
					String line;
					while ((line = reader.readLine()) != null) {
						lineNumber++;
						linesTested++;
						batch.add(line);
						if (batch.size() == LINE_BATCH_SIZE) {
							batches.add(submitBatch(batch, firstLineOfBatch, dataFields, configColumnCount,
									startTime, fileName, coreFileKind, lineWorkers, batchPermits));
							batch = new ArrayList<>(LINE_BATCH_SIZE);
							firstLineOfBatch = lineNumber + 1;
						}
					}
					if (!batch.isEmpty()) {
						batches.add(submitBatch(batch, firstLineOfBatch, dataFields, configColumnCount,
								startTime, fileName, coreFileKind, lineWorkers, batchPermits));
					}
					for (final Future<?> b : batches) {
						try {
							b.get();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							validationLog.executionError("Interrupted validating {}", fileName);
							break;
						} catch (ExecutionException e) {
							validationLog.executionError("Problem validating {}", fileName, e);
						}
					}
				}
			} catch (final IOException e) {
				validationLog.executionError("Problem reading file {}", fileName, e);
				testReport.addError("0-0", startTime, fileName, resourceManager.getFilePath(), null, FILE_NAME_TEST_TYPE, "", "Unable to read the file", null,null);
			}

		} else {
			String errorMsg = String.format("Invalid fileName {} does not match the expected pattern", fileName);
			validationLog.executionError(errorMsg);
			testReport.addError("0-0", startTime, fileName, resourceManager.getFilePath(), "", FILE_NAME_TEST_TYPE, "", errorMsg, null,null);
		}
		return linesTested;
		
	}

	/**
	 * Hands one batch of data lines to the worker pool.
	 *
	 * <p>The permit is taken BEFORE submitting and released by the task, so a
	 * reader that outruns the validators blocks here rather than filling the heap
	 * with unvalidated lines.
	 */
	private Future<?> submitBatch(final List<String> batch, final long firstLineNumber,
			final List<Field> fields, final int configColumnCount, final Date startTime,
			final String fileName, final Rf2CoreFileKind coreFileKind,
			final ExecutorService lineWorkers, final Semaphore batchPermits) {
		try {
			batchPermits.acquire();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return CompletableFuture.completedFuture(null);
		}
		return lineWorkers.submit(() -> {
			try {
				validateBatch(batch, firstLineNumber, fields, configColumnCount, startTime, fileName, coreFileKind);
			} finally {
				batchPermits.release();
			}
		});
	}

	/**
	 * Exactly what the sequential loop did to each data line, for a contiguous
	 * run of them. Line numbers are carried in rather than counted, so a report
	 * row names the same line it always did regardless of which thread produced
	 * it.
	 */
	private void validateBatch(final List<String> batch, final long firstLineNumber,
			final List<Field> fields, final int configColumnCount, final Date startTime,
			final String fileName, final Rf2CoreFileKind coreFileKind) {
		long lineNumber = firstLineNumber;
		for (final String line : batch) {
			final String[] columnData = line.split("\t", -1);
			if (validateRow(startTime, fileName, line, lineNumber, configColumnCount, columnData.length)) {
				int columnIndex = 0;
				for (final Field column : fields) {
					testDataValue(lineNumber + "-" + columnIndex, lineNumber, columnData[columnIndex],
							column, startTime, fileName, coreFileKind);
					columnIndex++;
				}
			}
			lineNumber++;
		}
	}

	private boolean havingAdditionalFields(final TableSchema tableSchema) {
		for (final Field field : tableSchema.getFields()) {
			if (field.getName() == null) {
				return true;
			}
		}
		return false;
	}

	public boolean validateRow(final Date startTime, final String fileName, final String line, final long lineNumber, final int configColumnCount, final int dataColumnCount) {
		if (line.isEmpty()) {
			validationLog.assertionError("Empty line at line {}", lineNumber);
			testReport.addError(lineNumber + "-0", startTime, fileName, resourceManager.getFilePath(), "Empty Row", EMPTY_ROW_TEST, "", line, "expected data",lineNumber);
			return false;
		}
		if (dataColumnCount != configColumnCount) {
			validationLog.assertionError("Column count on line {} does not match expectation: " +
					" {}, actual {}", lineNumber, configColumnCount, dataColumnCount);
			testReport.addError(lineNumber + "-0", startTime, fileName, resourceManager.getFilePath(), "Column Count Mismatch", COLUMN_COUNT_TEST_TYPE, "", String.valueOf(dataColumnCount), String.valueOf(configColumnCount),lineNumber);
			// cannot continue at this point as any validation will be off
			return false;
		}

		// will catch spaces at the end of a line
		if (line.endsWith(" ")) {
			// extra spaces lets see if it is at the end, can still continue testing
			validationLog.assertionError("Extra space at the end of line {}, expected {}, actual {}", lineNumber, line.trim(), line);
			testReport.addError(lineNumber + "-" + dataColumnCount + 1, startTime, fileName, resourceManager.getFilePath(), "End of Row Space", ROW_SPACE_TEST_TYPE, "", line, line.trim(),lineNumber);
			// continue testing
			return true;
		}

		return true;
	}

	private void testDataValue(final String id, final long lineNumber, final String value, final Field column, final Date startTime, final String fileName, final Rf2CoreFileKind coreFileKind) {

		final ColumnType columnType = getColumnType(column);

		final PatternTest columnTest = columnTests.get(columnType);

		if (columnTest != null) {
			if (canBeBlank(value, column)) {
				testReport.addSuccess(id, startTime, fileName, resourceManager.getFilePath(), column.getName(),
						columnTest.getTestType(), columnTest.getPatternString());
			} else if (!columnTest.validate(column, lineNumber, value)) {
				final String testedValue = value.isEmpty() ? "No Value" : value;
				validationLog.assertionError(columnTest.getMessage(), columnTest.getErrorArgs());
				testReport.addError(id, startTime, fileName, resourceManager.getFilePath(), column.getName(),
						columnTest.getTestType(), columnTest.getPatternString(), testedValue, columnTest.getExpectedValue(), lineNumber);
			} else if (coreFileKind != null && isNumericSctId(value) && !partitionMatchesCoreRf2File(coreFileKind, column, value)) {
				final String partition = extractPartitionDigits(value);
				final String expected = expectedPartitionLabel(coreFileKind, column.getName());
				validationLog.assertionError("SCTID partition identifier does not match RF2 file type on line {}, column '{}': value '{}'", lineNumber, column.getName(), value);
				testReport.addError(id, startTime, fileName, resourceManager.getFilePath(), column.getName(),
						SCTID_PARTITION_TEST_TYPE, String.format("partition %s", expected), String.format("partition %s (%s)", partition, value),  expected, lineNumber);
			} else {
				testReport.addSuccess(id, startTime, fileName, resourceManager.getFilePath(), column.getName(),
						columnTest.getTestType(), columnTest.getPatternString());
			}
		}
	}

	// The content type may carry the optional scope tag (sct2_ConceptEdition_...), see RF2FileTableMapper.SCOPE_TAG
	private static final Pattern CORE_CONCEPT = Pattern.compile("_Concept" + RF2FileTableMapper.SCOPE_TAG + "_");
	private static final Pattern CORE_DESCRIPTION = Pattern.compile("_Description" + RF2FileTableMapper.SCOPE_TAG + "_");
	private static final Pattern CORE_TEXT_DEFINITION = Pattern.compile("_TextDefinition" + RF2FileTableMapper.SCOPE_TAG + "_");
	private static final Pattern CORE_RELATIONSHIP = Pattern.compile(
			"_(?:RelationshipConcreteValues|StatedRelationship|Relationship)" + RF2FileTableMapper.SCOPE_TAG + "_");

	private static Rf2CoreFileKind detectCoreFileKind(String fileName) {
		if (fileName == null) {
			return null;
		}
		String n = fileName;
		if (n.startsWith("x")) {
			n = n.substring(1);
		}
		if (!(n.startsWith("sct2_") || n.startsWith("rel2_"))) {
			return null;
		}
		if (CORE_CONCEPT.matcher(n).find()) {
			return Rf2CoreFileKind.CONCEPT;
		}
		if (CORE_DESCRIPTION.matcher(n).find()) {
			return Rf2CoreFileKind.DESCRIPTION;
		}
		if (CORE_TEXT_DEFINITION.matcher(n).find()) {
			return Rf2CoreFileKind.TEXT_DEFINITION;
		}
		if (CORE_RELATIONSHIP.matcher(n).find()) {
			return Rf2CoreFileKind.RELATIONSHIP;
		}
		return null;
	}

	private static boolean isNumericSctId(String value) {
		// Same test as SCTID_PATTERN (^\d{6,18}$) without the regex engine: this
		// runs on the success path for every field of every row.
		return value != null && value.length() >= 6 && value.length() <= 18 && asciiDigits(value);
	}

	/**
	 * Two-digit partition: the two digits immediately before the check digit (the final digit of the SCTID).
	 */
	public static String extractPartitionDigits(String sctId) {
		if (!isNumericSctId(sctId) || sctId.length() < 3) {
			return null;
		}
		return sctId.substring(sctId.length() - 3, sctId.length() - 1);
	}

	private boolean partitionMatchesCoreRf2File(Rf2CoreFileKind kind, Field column, String sctId) {
		final DataType dataType = column.getType();
		if (dataType != DataType.SCTID && dataType != DataType.SCTID_OR_UUID) {
			return true;
		}
		if (dataType == DataType.SCTID_OR_UUID && !isNumericSctId(sctId)) {
			return true;
		}
		final String partition = extractPartitionDigits(sctId);
		if (partition == null) {
			return true;
		}
		final Set<String> allowed = allowedPartitions(kind, column.getName());
		return allowed.contains(partition);
	}

	private static Set<String> allowedPartitions(Rf2CoreFileKind kind, String columnName) {
		final boolean isComponentId = "id".equalsIgnoreCase(columnName);
		return switch (kind) {
			case CONCEPT -> Set.of("00", "10");
			case DESCRIPTION, TEXT_DEFINITION -> isComponentId ? Set.of("01", "11") : Set.of("00", "10");
			case RELATIONSHIP -> isComponentId ? Set.of("02", "12") : Set.of("00", "10");
		};
	}

	private static String expectedPartitionLabel(Rf2CoreFileKind kind, String columnName) {
		final Set<String> allowed = allowedPartitions(kind, columnName);
		return "partition " + String.join(" or ", allowed);
	}

	private boolean canBeBlank(final String value, final Field column) {
		return !column.isMandatory() && isBlank(value);
	}

	private ColumnType getColumnType(final Field field) {
        return switch (field.getType()) {
            case SCTID -> ColumnType.SCTID;
            case SCTID_OR_UUID -> ColumnType.REL_SCTID;
            case UUID -> field.isMandatory() ? ColumnType.UUID : ColumnType.REL_UUID;
            case TIME -> field.isMandatory() ? ColumnType.TIME : ColumnType.REL_TIME;
            case BOOLEAN -> ColumnType.BOOLEAN;
            case INTEGER -> ColumnType.INTEGER;
            case STRING -> ColumnType.STRING;
        };
    }

	private void testHeaderValue(final String value, final Field column, final Date startTime, final String fileName, final int colIndex) {
		final String expectedColumnName = column.getName();
		if (expectedColumnName == null) {
			validationLog.info("Column name in the {} file is expected to be null actual '{}' at column {}", fileName, value, colIndex+1);
			column.setName(value);
		} else if (!expectedColumnName.equalsIgnoreCase(value)) {
			validationLog.assertionError("Column name does not match expected value: expected '{}', actual '{}'", expectedColumnName, value);
			testReport.addError("1-" + colIndex, startTime, fileName, resourceManager.getFilePath(), expectedColumnName, COLUMN_HEADING_TEST, "", value, expectedColumnName, 1L);
		} else {
			testReport.addSuccess("1-" + colIndex, startTime, fileName, resourceManager.getFilePath(), expectedColumnName, COLUMN_HEADING_TEST, "");
		}
	}

	private Map<ColumnType, PatternTest> assembleColumnTests() {
		columnTests = new HashMap<>();

		columnTests.put(ColumnType.SCTID, new PatternTest("sctid", "Value does not match SCTID pattern on line {}, column name '{}': value '{}'",
				SCTID_PATTERN));
		columnTests.put(ColumnType.REL_SCTID, new PatternTest("sctid", "Value does not match SCTID or UUID pattern on line {}, column name '{}': value '{}'",
				SCTID_PATTERN, UUID_PATTERN));

		columnTests.put(ColumnType.UUID, new PatternTest("uuid", "Value does not match UUID pattern on line {}, column name '{}': value '{}'",
				UUID_PATTERN));
		columnTests.put(ColumnType.REL_UUID, new PatternTest("uuid", "Value does not match UUID or Blank patterns on line {}, column name '{}': value '{}'",
				UUID_PATTERN, BLANK));

		columnTests.put(ColumnType.TIME, new DateTimeTest("dateStamp", "Value does not match Time pattern on line {}, column name '{}': value '{}'"));
		columnTests.put(ColumnType.REL_TIME, new RelDateTimeTest("dateStamp", "Value does not match Time or Blank pattern on line {}, column name '{}': value '{}'"));

		columnTests.put(ColumnType.BOOLEAN, new BooleanPatternTest("boolean", "Value does not match Boolean pattern on line {}, column name '{}': value '{}'",
				"1 or 0", BOOLEAN_PATTERN));

		columnTests.put(ColumnType.INTEGER, new PatternTest("integer", "Value does not match the required pattern of numbers only on line {}, column name '{}': value '{}'", INTEGER_PATTERN));

		// TODO: I think the only thing we can really test here is the length of the string. KK
		columnTests.put(ColumnType.STRING, new PatternTest("string", "Value does not match expected on line {}, expected '{}': actual '{}'", NOT_BLANK, BLANK));

		return columnTests;
	}

	public boolean isBlank(final String value) {
		// BLANK is ^$ under matches(), which is exactly isEmpty(). Called per
		// field, so it does not need the regex engine.
		return value.isEmpty();
	}

	private class PatternTest {

		protected final Pattern[] patterns;
		/** Parallel to {@link #patterns}; an entry is null when only the regex will do. */
		protected final FastPath[] fastPaths;
		private final String patternString;
		protected final String methodName;
		protected String errorMessage;
		protected Object[] errorArgs;
		private String expectedValue;

		public PatternTest(final String methodName, final String errorMessage, final Pattern... patterns) {
			this.methodName = methodName;
			this.patterns = patterns;
			this.fastPaths = new FastPath[patterns.length];
			for (int i = 0; i < patterns.length; i++) {
				this.fastPaths[i] = fastPathFor(patterns[i]);
			}
			this.errorMessage = errorMessage;
			this.patternString = buildPatternString();
			this.expectedValue = this.patternString;
		}

		public boolean validate(final Field column, final long lineNumber, final String value) {
			// ignore a null value if this is the case
			if ((column.getType() == DataType.SCTID_OR_UUID) && isBlank(value)) return true;

			if (anyPatternMatches(value)) {
				return true;
			}
			// Built here rather than on entry: getErrorArgs() is only read after
			// this returns false, and building it up front allocated a String[]
			// and a String for every field of every line.
			errorArgs = new String[]{lineNumber + "", column.getName(), value};
			validationLog.assertionError(errorMessage, lineNumber, column.getName(), value);
			return false;
		}

		/**
		 * Whether any of this test's patterns accepts the value, using the
		 * hand-written equivalent where one exists and the regex engine where it
		 * does not.
		 */
		protected boolean anyPatternMatches(final String value) {
			for (int i = 0; i < patterns.length; i++) {
				final FastPath fastPath = fastPaths[i];
				if (fastPath != null ? fastPath.matches(value) : patterns[i].matcher(value).matches()) {
					return true;
				}
			}
			return false;
		}

		public String getTestType() {
			return COLUMN_VALUE_TEST_TYPE;
		}

		public String getMessage() {
			return errorMessage;
		}

		public Object[] getErrorArgs() {
			return errorArgs;
		}

		public String getExpectedValue() {
			return expectedValue;
		}

		public void setExpectedValue(final String expectedValue) {
			this.expectedValue = expectedValue;
		}

		/**
		 * Built once in the constructor. It used to be rebuilt on every call, and
		 * the success path calls it per field.
		 */
		public String getPatternString() {
			return patternString;
		}

		private String buildPatternString() {
			final StringBuilder builder = new StringBuilder();
			builder.append(patterns[0].toString());
			if (patterns.length > 1) {
				for (int i = 1; i < patterns.length; i++) {
					final Pattern pattern = patterns[i];
					builder.append(" or ");
					builder.append(pattern.toString());
				}
			}
			return builder.toString();
		}
	}

	private class BooleanPatternTest extends PatternTest {

		public BooleanPatternTest(final String methodName, final String errorMessage, final String expectedValue, final Pattern pattern) {
			super(methodName, errorMessage, pattern);
			setExpectedValue(expectedValue);
		}

		@Override
		public boolean validate(final Field column, final long lineNumber, final String value) {
			if (anyPatternMatches(value)) {
				return true;
			}
			errorArgs = new String[]{lineNumber + "", "1 or 2", value};
			validationLog.assertionError(errorMessage, lineNumber, "1 or 2", value);
			return false;
		}

		@Override
		public String getTestType() {
			return COLUMN_BOOLEAN_TEST_TYPE;
		}
	}

	private class DateTimeTest extends PatternTest {

		public DateTimeTest(final String methodName, final String errorMessage) {
			super(methodName, errorMessage, DATE_PATTERN);
		}

		@Override
		public boolean validate(final Field column, final long lineNumber, final String value) {
			// Date Stamp. Via anyPatternMatches so it takes the same fast path as
			// every other column: effectiveTime is one field on every single row.
			if (!anyPatternMatches(value)) {
				errorArgs = new String[]{lineNumber + "", column.getName(), value};
				return false;
			}
			return true;
		}

		@Override
		public String getTestType() {
			return COLUMN_DATE_TEST_TYPE;
		}
	}

	private class RelDateTimeTest extends DateTimeTest {

		private RelDateTimeTest(final String methodName, final String errorMessage) {
			super(methodName, errorMessage);
		}

		@Override
		public boolean validate(final Field column, final long lineNumber, final String value) {
			return value.isEmpty() || super.validate(column, lineNumber, value);
		}

	}

}
