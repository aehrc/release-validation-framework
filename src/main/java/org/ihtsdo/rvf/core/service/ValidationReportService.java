package org.ihtsdo.rvf.core.service;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.io.IOUtils;
import org.ihtsdo.otf.resourcemanager.ResourceManager;
import org.ihtsdo.otf.rest.exception.BusinessServiceException;
import org.ihtsdo.rvf.core.service.config.ValidationJobResourceConfig;
import org.ihtsdo.rvf.core.service.pojo.ValidationStatusReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
@Service
public class ValidationReportService {
	
	private static final String RVF = "rvf";
	
	private final Logger logger = LoggerFactory.getLogger(ValidationReportService.class);
	
	@Autowired
	private ValidationJobResourceConfig jobResourceConfig;
	
	@Autowired
	private ResourceLoader cloudResourceLoader;
	
	@Value("${rvf.jackson.max-string-length}")
	private int maxStringLength;
	
	private String stateFilePath;
	private String resultsFilePath;
	private String progressFilePath;
	private String submittedFilePath;
	private String runChannelFilePath;
	private String summaryFilePath;
	private String structureTestReportPath;
	private String failureArchivePath;
	private Gson prettyGson;
	private ResourceManager resourceManager;
	
	private static final String UTF_8 = "UTF-8";
	
	public enum State { QUEUED, READY, RUNNING, FAILED, COMPLETE }
	
	@PostConstruct
	public void init() {
		String rvfRoot = File.separator + RVF + File.separator;
		stateFilePath = rvfRoot + "state.txt";
		resultsFilePath = rvfRoot + "results.json";
		progressFilePath = rvfRoot + "progress.txt";
		submittedFilePath = rvfRoot + "submitted.txt";
		runChannelFilePath = rvfRoot + "runChannel.txt";
		summaryFilePath = rvfRoot + "summary.json";
		structureTestReportPath = rvfRoot + "structure_validation.txt";
		failureArchivePath = rvfRoot + "failures.parquet";
		prettyGson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
		resourceManager = new ResourceManager(jobResourceConfig, cloudResourceLoader);
	}
	
	public void writeResults(ValidationStatusReport statusReport, State state, String storageLocation) throws BusinessServiceException {
		// Backup token and username
		String backupToken = statusReport.getValidationConfig().getAuthenticationToken();
		String backupUsername = statusReport.getValidationConfig().getUsername();

		// Ignore token and user name to be persisted to S3
		statusReport.getValidationConfig().setAuthenticationToken(null);
		statusReport.getValidationConfig().setUsername(null);
		File temp = null;
		try {
			temp = File.createTempFile("resultJson", ".tmp");
			try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(temp), StandardCharsets.UTF_8))) {
				prettyGson.toJson(statusReport, bw);
				//Now copy to our S3 Location
			} 
			resourceManager.writeResource(storageLocation + resultsFilePath, new FileInputStream(temp));
			// The listing keeps a small sidecar of this report's headline numbers,
			// because reading whole reports to list them costs a 1.1MB network
			// read per run. Writing the report invalidates it: a stale sidecar
			// would misreport a run that had been re-run into the same location,
			// and it is rebuilt on the next listing from the report just written.
			try {
				resourceManager.deleteResource(storageLocation + summaryFilePath);
			} catch (IOException e) {
				logger.debug("No listing sidecar to invalidate for {}: {}", storageLocation, e.toString());
			}
			writeState(state, storageLocation);
		} catch (NoSuchAlgorithmException | IOException | DecoderException e) {
			throw new BusinessServiceException("Failed to write results to file.", e);
		} finally {
			// Restore token and username
			statusReport.getValidationConfig().setAuthenticationToken(backupToken);
			statusReport.getValidationConfig().setUsername(backupUsername);
			if (temp != null) {
				temp.delete();
			}
		}
	}
	
	public void writeState(final State state, String storageLocation) throws IOException, NoSuchAlgorithmException, DecoderException {
		writeToS3(state.name(), storageLocation + stateFilePath);
		if (state == State.QUEUED) {
			// WHEN a run was submitted, written once, because state.txt is
			// OVERWRITTEN on every transition - so its timestamp is the last
			// state change and says nothing about how long a run has been going.
			// The console showed "10s ago" for a run half an hour in, which is
			// the progress file's age rather than the run's.
			//
			// QUEUED is the enqueue moment (ValidationQueueManager) and the
			// first state any run reaches, so this fires exactly once per run.
			// A separate file rather than a richer state.txt: that file's
			// contents are parsed by this server, the console and SI's client,
			// and none of them need to learn a new format for this.
			writeToS3(Instant.now().toString(), storageLocation + submittedFilePath);
		}
	}
	
	/**
	 * Records the channel a run was submitted with, or removes any earlier one.
	 *
	 * <p>A file of its own, beside {@code submitted.txt}, for the same reason:
	 * the listing can read it for a run that has no report yet, and filtering by
	 * channel then costs one small read per run rather than a report parse.
	 * Removing it when there is no channel matters because a storage location
	 * can be reused, and a leftover file would label the new run with the old
	 * run's channel.
	 */
	public void writeRunChannel(final String runChannel, String storageLocation) throws IOException, NoSuchAlgorithmException, DecoderException {
		String path = storageLocation + runChannelFilePath;
		if (runChannel != null) {
			writeToS3(runChannel, path);
			return;
		}
		try {
			resourceManager.deleteResource(path);
		} catch (IOException e) {
			logger.debug("No run channel file to remove for {}: {}", storageLocation, e.toString());
		}
	}

	public void writeProgress(final String progress,  String storageLocation) {
		String filePath = storageLocation + progressFilePath;
		try {
			writeToS3(progress, filePath);
		} catch (NoSuchAlgorithmException | IOException | DecoderException e) {
			logger.error("Failed to write progress to S3: " + filePath);
		}
		
	}
	
	 private void writeToS3(final String writeMe, final String targetPath) throws IOException, NoSuchAlgorithmException, DecoderException {
		//First write the data to a local temp file
		final File temp = File.createTempFile("tempfile", ".tmp"); 
		try {
			try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(temp), StandardCharsets.UTF_8))) {
				bw.write(writeMe);
			}
			resourceManager.writeResource(targetPath, new FileInputStream(temp));
		} finally {
			//And clean up
			temp.delete();
		}
	}
	 
	 public String recoverProgress(String storageLocation) {
		 String filePath = storageLocation + progressFilePath;
		 String progressMsg = "Failed to read from " + filePath;
		 try {
			 try ( InputStream is = resourceManager.readResourceStreamOrNullIfNotExists(filePath)) {
				if (is != null) {
					 progressMsg = IOUtils.toString(is, StandardCharsets.UTF_8);
				 } else {
					logger.warn("Failed to find progress file {}, via resource config {}", filePath, jobResourceConfig);
				 } 
			 }
		 } catch (IOException e) {
			 logger.error("Failed to read data from progress file {}, via resource config {}", filePath, jobResourceConfig);
		 }
		 return progressMsg;
	 }
	 
	 public void recoverResult(final Map<String, Object> responseMap, String storageLocation) throws IOException {
			String filePath = storageLocation + resultsFilePath;
			try (InputStream is = resourceManager.readResourceStreamOrNullIfNotExists(filePath);
				InputStreamReader inputStreamReader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
				Object jsonResults = null;
				if (is == null) {
					logger.warn("Failed to find results file {}, via resource config {}", filePath, jobResourceConfig);
				} else {
					ObjectMapper mapper = new ObjectMapper();
					// Configure stream constraints to allow larger string values (default is 20MB)
					// Value is configurable via rvf.jackson.max-string-length property (default: Integer.MAX_VALUE)
					StreamReadConstraints streamReadConstraints = StreamReadConstraints.builder()
							.maxStringLength(maxStringLength)
							.build();
					mapper.getFactory().setStreamReadConstraints(streamReadConstraints);
					jsonResults  = mapper.readValue(inputStreamReader, Map.class);
				}
				if (jsonResults == null) {
					jsonResults = "Failed to recover results in " + filePath;
				}
				responseMap.put("rvfValidationResult", jsonResults);
			}
	}
	 
	 
	 public State getCurrentState(Long runId, String storageLocation) {
		 State currentState = null;
		 String filePath = storageLocation + stateFilePath;
		 try {
			 try (InputStream is = resourceManager.readResourceStreamOrNullIfNotExists(filePath)) {
				 if (is == null) {
					 logger.warn("Failed to find state file {}, via resource config {}", filePath, jobResourceConfig);
				 }
				 String stateStr = IOUtils.toString(is, StandardCharsets.UTF_8);
				 currentState = State.valueOf(stateStr);
			 }
			 
		 } catch (final Exception e) {
			 logger.warn("Failed to determine validation run state in file {} due to {}", filePath, e.toString());
		 }
		 return currentState;
	}

	public void putFileIntoS3(String reportStorage, File file) throws NoSuchAlgorithmException, IOException, DecoderException {
		resourceManager.writeResource(reportStorage + structureTestReportPath, new FileInputStream(file));
	}
	
	/**
	 * Stores the run's full failure detail beside its report.
	 *
	 * <p>{@code results.json} keeps only {@code failureCount} plus the first
	 * {@code failureExportMax} instances - 10 by default - so "40,000 concepts
	 * failed" is answerable afterwards and "which 40,000" is not. The rows exist
	 * during the run, in the engine's {@code qa_result}, and are then thrown away
	 * with the run database.
	 *
	 * <p>Parquet rather than a bigger {@code results.json}, because that file is
	 * parsed IN THE BROWSER by Release-Dashboard-UI. Measured on a million
	 * qa_result rows: 20.8MB as parquet+zstd against 177.3MB as CSV, and DuckDB
	 * reads it back months later with {@code read_parquet()} without loading it
	 * anywhere.
	 */
	public void writeFailureArchive(String reportStorage, File file) throws IOException {
		try (InputStream in = new FileInputStream(file)) {
			resourceManager.writeResource(reportStorage + failureArchivePath, in);
		}
	}

	public InputStream getFailureArchive(String storageLocation) throws IOException {
		return resourceManager.readResourceStreamOrNullIfNotExists(storageLocation + failureArchivePath);
	}

	public InputStream getStructureReport( Long runId, String storageLocation) throws IOException {
			return resourceManager.readResourceStreamOrNullIfNotExists(storageLocation + structureTestReportPath);
	}
}
