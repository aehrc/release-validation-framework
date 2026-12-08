package org.ihtsdo.rvf.core.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ihtsdo.otf.resourcemanager.ResourceManager;
import org.ihtsdo.rvf.config.ExecutionEngine;
import org.ihtsdo.rvf.core.service.config.ValidationReleaseStorageConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ReleaseCatalogue} over the RF2 packages in {@code rvf.release.storage}.
 *
 * <p>This is what lets a nightly work under DuckDB. That engine keeps no
 * persistent schemas - a release is materialised into a per-run database file and
 * deleted with it - so "the last release" has to be kept as the package itself.
 * The packages are already the contract:
 * {@code ReleaseAcquisitionService.downloadPreviousReleaseFromFallbackSource}
 * resolves {@code previousRelease} by reading that exact filename from this
 * store, so every name listed here can be passed straight back as
 * {@code previousRelease}.
 *
 * <p>Why the package and not a materialised DuckDB file: the package is the
 * system of record and a materialised file is a derivative that can be rebuilt
 * from it. Measured on the AU edition, the package is 853MB and its materialised
 * form is 1.57GB, so the derivative is also the larger of the two. Caching that
 * derivative is worthwhile and is a separate concern from keeping the release.
 *
 * <p>Each kept package has a record beside it, {@code <name>.kept.json}, holding
 * its SHA-256, size, and who kept it when. A name alone cannot say which bytes
 * are behind it: the same filename can be kept twice with different contents,
 * and a caller deciding whether to upload again has to be able to tell. The
 * record also holds the package's last-modified time as it was when the record
 * was written. A package replaced any other way - copied into the mount, or
 * rewritten by hand - then no longer matches its record, and is reported with an
 * unknown checksum until it is hashed again, rather than with the old one.
 *
 * <p>Packages without a valid record are hashed in the background, once, at
 * startup and whenever a listing finds one. Hashing is not done inline in a
 * listing because a package is close to a gigabyte and the store may be a
 * network mount. Only the API should hash: every worker shares the same store,
 * and a worker started for one validation would otherwise read every unrecorded
 * package first. Workers set {@value #BACKFILL_PROPERTY} to false, as the reaper
 * is switched off on them with a retention of 0.
 */
@Service
@ConditionalOnProperty(name = ExecutionEngine.PROPERTY, havingValue = ExecutionEngine.DUCKDB)
public class StoredReleaseCatalogue implements ReleaseCatalogue {

	private static final Logger LOGGER = LoggerFactory.getLogger(StoredReleaseCatalogue.class);

	private static final String ZIP = ".zip";

	/** Suffix of the record kept beside each package. Not a {@link #ZIP}, so never listed as a release. */
	static final String RECORD_SUFFIX = ".kept.json";

	/** Whether this process hashes packages that have no valid record. Default true; workers set false. */
	static final String BACKFILL_PROPERTY = "rvf.release.backfill.enabled";

	private final ValidationReleaseStorageConfig releaseStorageConfig;
	private final ResourceLoader cloudResourceLoader;
	private final ObjectMapper json = new ObjectMapper();
	private final Object recordLock = new Object();
	private final AtomicBoolean backfillQueued = new AtomicBoolean();
	private final ExecutorService ownExecutor;
	private final Executor backfillExecutor;
	private final boolean backfillEnabled;
	private ResourceManager releaseStore;

	@Autowired
	public StoredReleaseCatalogue(ValidationReleaseStorageConfig releaseStorageConfig,
			ResourceLoader cloudResourceLoader,
			@Value("${" + BACKFILL_PROPERTY + ":true}") boolean backfillEnabled) {
		this.releaseStorageConfig = releaseStorageConfig;
		this.cloudResourceLoader = cloudResourceLoader;
		this.backfillEnabled = backfillEnabled;
		this.ownExecutor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "kept-release-hashing");
			thread.setDaemon(true);
			return thread;
		});
		this.backfillExecutor = ownExecutor;
	}

	@PostConstruct
	public void init() {
		releaseStore = new ResourceManager(releaseStorageConfig, cloudResourceLoader);
	}

	/**
	 * Test seam: a store built directly, without a Spring context, and an
	 * executor for the background hashing so a test can run it in line.
	 */
	StoredReleaseCatalogue(ResourceManager releaseStore, Executor backfillExecutor, boolean backfillEnabled) {
		this.releaseStorageConfig = null;
		this.cloudResourceLoader = null;
		this.releaseStore = releaseStore;
		this.ownExecutor = null;
		this.backfillExecutor = backfillExecutor;
		this.backfillEnabled = backfillEnabled;
	}

	@PreDestroy
	public void shutdown() {
		if (ownExecutor != null) {
			ownExecutor.shutdownNow();
		}
	}

	@EventListener(ApplicationReadyEvent.class)
	public void hashUnrecordedPackagesAtStartup() {
		scheduleBackfill();
	}

	@Override
	public Set<String> names() {
		try {
			// Sorted, because this is a list a human reads to choose a previous
			// release, and release names sort chronologically by construction.
			return new TreeSet<>(releaseStore.listFilenamesBySuffix(ZIP));
		} catch (Exception e) {
			// An unconfigured or absent store is "no releases kept", not a 500:
			// a fresh deployment has none and should say so plainly. Exception
			// rather than IOException deliberately - ResourceManager.listFilenames
			// throws NullPointerException when the local directory does not
			// exist, because File.listFiles() returns null and it dereferences
			// the result. A fresh deployment is exactly that case.
			LOGGER.warn("Could not list the release store, reporting no kept releases: {}", e.toString());
			return Set.of();
		}
	}

	@Override
	public List<KeptRelease> describe() {
		List<KeptRelease> releases = new ArrayList<>();
		boolean unrecorded = false;
		for (String name : names()) {
			Long lastModified = lastModified(name);
			Record record = readRecord(name);
			if (record != null && record.matches(lastModified)) {
				releases.add(new KeptRelease(name, record.sha256(), record.sizeBytes(),
						isoOrNull(lastModified), record.keptAt(), record.keptBy()));
			} else {
				unrecorded = true;
				releases.add(new KeptRelease(name, null, null, isoOrNull(lastModified), null, null));
			}
		}
		if (unrecorded) {
			scheduleBackfill();
		}
		return releases;
	}

	@Override
	public boolean contains(String name) {
		if (name == null || name.isBlank()) {
			return false;
		}
		try {
			return releaseStore.doesObjectExist(name);
		} catch (Exception e) {
			LOGGER.warn("Could not check the release store for '{}': {}", name, e.toString());
			return false;
		}
	}

	@Override
	public String store(MultipartFile file, String product, String version, String keptBy) throws IOException {
		String filename = file.getOriginalFilename();
		if (filename == null || filename.isBlank()) {
			throw new IOException("The uploaded release has no filename, and the filename is the name"
					+ " a validation will later use to ask for it");
		}
		// Hashed from the upload, before it is written, rather than while it is
		// written: whether writeResource reads its stream to the end is the
		// store's business, and a checksum of part of a package is worse than
		// none. The upload is a local temporary file, so reading it twice is cheap.
		Hashed hashed;
		try (InputStream in = file.getInputStream()) {
			hashed = hash(in);
		}
		// The package and its record are written under one lock. Written apart,
		// two overlapping uploads of the same name could interleave as zip A,
		// zip B, record A - and record A would then carry B's last-modified time,
		// vouching for A's checksum over B's bytes. Uploads are rare, so
		// serialising them costs nothing. This holds within one process; it does
		// not across API replicas, and the API runs as one.
		synchronized (recordLock) {
			try (InputStream in = file.getInputStream()) {
				releaseStore.writeResource(filename, in);
			}
			writeRecord(filename, new Record(hashed.sha256(), hashed.sizeBytes(),
					Instant.now().toString(), keptBy, lastModified(filename)));
		}
		// product/version are the MySQL schema-naming convention and have no
		// meaning here. Say so rather than silently accepting them, because a
		// caller who passes them is expecting rvf_{product}_{version} back.
		LOGGER.info("Kept release '{}' sha256={} by {} (product={} version={} name a MySQL schema,"
				+ " not a stored package)", filename, hashed.sha256(), keptBy, product, version);
		return filename;
	}

	/** Queues one background pass over the packages that have no valid record. */
	void scheduleBackfill() {
		if (!backfillEnabled || !backfillQueued.compareAndSet(false, true)) {
			return;
		}
		try {
			backfillExecutor.execute(() -> {
				try {
					backfill();
				} finally {
					backfillQueued.set(false);
				}
			});
		} catch (RuntimeException e) {
			backfillQueued.set(false);
			LOGGER.warn("Could not queue hashing of kept releases: {}", e.toString());
		}
	}

	private void backfill() {
		for (String name : names()) {
			Long before = lastModified(name);
			Record existing = readRecord(name);
			if (existing != null && existing.matches(before)) {
				continue;
			}
			Hashed hashed;
			try (InputStream in = releaseStore.readResourceStream(name)) {
				if (in == null) {
					continue;
				}
				LOGGER.info("Hashing kept release '{}', which has no valid record", name);
				hashed = hash(in);
			} catch (IOException e) {
				LOGGER.warn("Could not hash kept release '{}': {}", name, e.toString());
				continue;
			}
			synchronized (recordLock) {
				// Replaced while it was being hashed: this checksum is of the old
				// bytes. Leave it for the next pass, or for store()'s own record.
				if (!Objects.equals(before, lastModified(name))) {
					continue;
				}
				Record now = readRecord(name);
				if (now != null && now.matches(before)) {
					continue;
				}
				// Not kept through the API, or kept before records existed, so
				// who kept it and when are not known and are not guessed.
				writeRecord(name, new Record(hashed.sha256(), hashed.sizeBytes(), null, null, before));
				LOGGER.info("Recorded kept release '{}' sha256={}", name, hashed.sha256());
			}
		}
	}

	private Long lastModified(String name) {
		try {
			return releaseStore.getResourceLastModifiedDate(name);
		} catch (Exception e) {
			return null;
		}
	}

	private Record readRecord(String name) {
		try (InputStream in = releaseStore.readResourceStreamOrNullIfNotExists(name + RECORD_SUFFIX)) {
			return in == null ? null : json.readValue(in, Record.class);
		} catch (Exception e) {
			LOGGER.warn("Ignoring the unreadable record for kept release '{}': {}", name, e.toString());
			return null;
		}
	}

	private void writeRecord(String name, Record record) {
		try {
			releaseStore.writeResource(name + RECORD_SUFFIX,
					new ByteArrayInputStream(json.writeValueAsBytes(record)));
		} catch (IOException e) {
			// The package is kept either way. Without a record it is listed with
			// an unknown checksum, and the next listing queues it for hashing.
			LOGGER.warn("Could not write the record for kept release '{}': {}", name, e.toString());
		}
	}

	private static String isoOrNull(Long epochMillis) {
		return epochMillis == null ? null : Instant.ofEpochMilli(epochMillis).toString();
	}

	private static Hashed hash(InputStream in) throws IOException {
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Every Java runtime provides SHA-256", e);
		}
		byte[] buffer = new byte[1 << 16];
		long size = 0;
		int read;
		while ((read = in.read(buffer)) != -1) {
			digest.update(buffer, 0, read);
			size += read;
		}
		return new Hashed(HexFormat.of().formatHex(digest.digest()), size);
	}

	private record Hashed(String sha256, long sizeBytes) {
	}

	/**
	 * What is written to {@code <name>.kept.json}.
	 *
	 * @param packageLastModified the package's last-modified time, epoch millis, when this was
	 *                            written; a package whose time differs is not the one hashed here
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	record Record(String sha256, Long sizeBytes, String keptAt, String keptBy, Long packageLastModified) {

		boolean matches(Long currentLastModified) {
			return sha256 != null && packageLastModified != null
					&& packageLastModified.equals(currentLastModified);
		}
	}
}
