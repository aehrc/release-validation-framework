package org.ihtsdo.rvf.core.service.duck;

import org.ihtsdo.rvf.config.ExecutionEngine;
import org.ihtsdo.rvf.core.data.model.Assertion;
import org.ihtsdo.rvf.core.data.model.TestRunItem;
import org.ihtsdo.rvf.core.data.model.AssertionGroup;
import org.ihtsdo.rvf.core.data.model.AssertionTest;
import org.ihtsdo.rvf.core.data.model.Test;
import org.ihtsdo.rvf.core.service.AssertionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link AssertionService} over the precompiled store and the corpus XML,
 * so the REST layer works in DuckDB mode without an assertion database.
 *
 * <p>This class exists because of one coupling. Every controller that submits a
 * validation - {@code TestUploadFileController}, {@code AutomatedTestController}
 * - injects {@code AssertionService}, whose only implementation was
 * {@code AssertionServiceImpl}: JPA, {@code @Transactional}, and therefore
 * {@code @ConditionalOnMysqlEngine}. That single dependency is what made the
 * whole submission path vanish in DuckDB mode, leaving an application that boots
 * and cannot be asked to validate anything.
 *
 * <h2>What is not supported, and why that is stated rather than faked</h2>
 *
 * <p>The corpus is FILES here, resolved at publish time. Three groups of methods
 * have no meaning against it:
 *
 * <ul>
 * <li><b>Mutation</b> - {@code create}, {@code save}, {@code delete},
 *     {@code addTest}, {@code addAssertionToGroup} and the rest. There is
 *     nothing to write to; an assertion enters this corpus by being committed to
 *     the assertions repository and republished. These throw.
 * <li><b>Lookup by numeric id</b> - {@code find(Long)},
 *     {@code getTestsByAssertionId}, {@code getGroupsForAssertion(Long)}. The
 *     store keys on UUID and never assigns a numeric id, because the ids in a
 *     MySQL instance are database sequence values with no meaning outside it.
 *     These return empty.
 *
 *     <p>A stable id COULD be synthesised from the UUID and would make these
 *     endpoints respond. That is exactly why it is not done: the number would
 *     not be the number the MySQL instance uses, so a client holding an id from
 *     one would silently address a different assertion in the other. An empty
 *     result is wrong in a way the caller can see.
 * <li><b>{@code getAssertionTests}</b> - the store holds an assertion's
 *     STATEMENTS, already transpiled and split; the AssertionTest/Test rows are
 *     a MySQL-side normalisation of the same thing and are not reconstructible
 *     from it.
 * </ul>
 *
 * <p>None of these is on the path a validation takes. Groups are addressed by
 * NAME when a run is submitted, which is the whole of what
 * {@code MysqlValidationService.getAssertions} and its DuckDB counterpart use.
 */
@Service
@ConditionalOnProperty(name = ExecutionEngine.PROPERTY, havingValue = ExecutionEngine.DUCKDB)
public class DuckAssertionService implements AssertionService {

	private static final Logger LOGGER = LoggerFactory.getLogger(DuckAssertionService.class);

	private final DuckStoreLocator storeLocator;
	private final String corpusRoot;

	/**
	 * The store is read on FIRST USE, not here.
	 *
	 * <p>Deliberate, and it mirrors {@link DuckDbValidationService}: Spring
	 * builds singletons eagerly, so a constructor that read the store would make
	 * an unreadable one - or one that disagrees with the corpus - a condition of
	 * the application STARTING rather than of a validation running. A deployment
	 * would then fail to boot with a message about assertions, when what it
	 * wants to say is "this run cannot proceed". The context test asserts the
	 * mode boots without a corpus for exactly that reason.
	 */
	/**
	 * {@code rvf.assertion.packs} - the packs a deployment has pinned.
	 *
	 * <p>Empty by default, which is every current deployment: the bundled store
	 * alone. A pack is only ever loaded because configuration named it AND
	 * pinned its digest.
	 */
	private final List<String> packSpecs;

	/**
	 * The locations a pack may be named from, rather than spelled out.
	 *
	 * <p>Empty means a pin must carry its own uri and sha256, which is how every
	 * deployment worked first. With a channel configured, {@code amtv4@2026.09.2}
	 * is enough and the digest is resolved from the channel's index - so a
	 * pipeline variable can be a version and nothing else, and nobody transcribes
	 * a hex string.
	 */
	private final AssertionPackChannels channels;

	@Autowired
	public DuckAssertionService(DuckStoreLocator storeLocator,
			@Value("${rvf.assertion.resource.local.path:}") String corpusRoot,
			@Value("${rvf.assertion.packs:}") List<String> packSpecs,
			@Value("${rvf.assertion.channels:}") List<String> channelSpecs) {
		this.storeLocator = storeLocator;
		this.corpusRoot = corpusRoot;
		this.packSpecs = packSpecs == null ? List.of() : packSpecs;
		this.channels = new AssertionPackChannels(
				AssertionPackChannels.parse(channelSpecs), new AssertionPackFetcher());
	}

	DuckAssertionService(DuckAssertionSource source) {
		this.storeLocator = null;
		this.corpusRoot = null;
		this.packSpecs = List.of();
		this.channels = new AssertionPackChannels(List.of(), new AssertionPackFetcher());
		this.loaded = source;
	}

	/** The configured channels, for discovery endpoints. */
	public AssertionPackChannels channels() {
		return channels;
	}

	private volatile DuckAssertionSource loaded;

	/**
	 * The store the current {@link #loaded} source was built from.
	 *
	 * <p>Kept because the source exposes assertions in RVF's model, which
	 * carries no SQL - the STATEMENTS live in the store. Answering "what does
	 * this assertion actually run" needs the store itself.
	 */
	private volatile DuckStore store;

	private DuckAssertionSource source() {
		DuckAssertionSource current = loaded;
		if (current != null) {
			return current;
		}
		synchronized (this) {
			if (loaded != null) {
				return loaded;
			}
			if (!packSpecs.isEmpty()) {
				// Configured packs are part of the corpus, so first use has to
				// load them. Without this a pod restart served the bundled
				// store ALONE until someone remembered to POST a refresh - the
				// AMT assertions silently absent, every report looking healthy,
				// which is the exact failure this project has spent its time
				// removing.
				//
				// And it refuses rather than falling back. A smaller corpus
				// validating a release is indistinguishable from a clean pass,
				// so a run that cannot have the assertions it was configured
				// with must fail loudly instead.
				try {
					reload(new AssertionPackFetcher().fetch(configuredPackSources()));
					return loaded;
				} catch (IOException e) {
					throw new UncheckedIOException("The configured assertion packs could not "
							+ "be loaded, and serving the bundled corpus alone would validate a "
							+ "release against fewer assertions than this deployment asked for, "
							+ "which reads as a clean pass. Fix the packs or remove "
							+ "rvf.assertion.packs.", e);
				}
			}
			try {
				DuckStore read = storeLocator.load();
				loaded = DuckAssertionSource.from(read, Path.of(corpusRoot));
				store = read;
			} catch (IOException e) {
				throw new UncheckedIOException("Failed to read the DuckDB assertion store "
						+ storeLocator.description(), e);
			}
			LOGGER.info("DuckDB assertion corpus: {} assertions in {} groups from {}",
					loaded.findAll().size(), loaded.declaredGroupNames().size(),
					storeLocator.description());
			return loaded;
		}
	}

	/**
	 * The store the loaded corpus was built from - bundled, or bundled merged
	 * with the configured packs.
	 *
	 * <p>This is what a validation must EXECUTE. Until now
	 * {@code DuckDbValidationService} called the locator itself and built its
	 * own source, so a deployment could load packs, see them on
	 * {@code GET /assertions}, and still validate every release against the
	 * bundled corpus alone. One owner of "the current corpus", and this is it.
	 */
	public DuckStore currentStore() {
		source();
		return store;
	}

	/** The loaded corpus itself, for a run that must not re-resolve it. */
	public DuckAssertionSource currentSource() {
		return source();
	}

	/** A corpus a run executes: the store, its source, and what it is made of. */
	public record Corpus(DuckStore store, DuckAssertionSource source,
			List<DuckStorePacks.Pack> packs) {
	}

	/**
	 * Corpora built for per-run pins, keyed by the pin set.
	 *
	 * <p>Bounded and access-ordered: the case this serves is re-running a
	 * handful of historical pin sets, and an unbounded map keyed by request
	 * input is a memory leak a caller controls. ~800KB per corpus, so four is
	 * cheap and a fifth distinct pin set costs a re-fetch rather than the heap.
	 */
	private final Map<String, Corpus> pinnedCorpora = Collections.synchronizedMap(
			new LinkedHashMap<>(8, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Corpus> eldest) {
					return size() > 4;
				}
			});

	/** What {@link #reload} published, which is what a run uses by default. */
	public Corpus currentCorpus() {
		DuckAssertionSource current = source();
		return new Corpus(store, current, packs);
	}

	/**
	 * The corpus for one run's pins, or the current one when it names none.
	 *
	 * <p>Why a run may pin at all: a report is only reproducible if the
	 * assertions that produced it can be named AND re-obtained. The deployment's
	 * own pins move when someone updates them, so "re-run build 16247" needs the
	 * pack set that run recorded, not today's.
	 *
	 * <p>Same pipeline as a reload - fetch, verify each digest, merge, build the
	 * source, prove it executes - because a per-run corpus that skipped any of
	 * those would report a release as clean for assertions it could not run. It
	 * does NOT touch what is serving: a pinned run is not a deployment change.
	 *
	 * <p>A run may pin only {@code name@version} of a pack a configured channel
	 * offers ({@link AssertionPackChannels#resolveRunPins}): the endpoints refuse
	 * anything else with 400, and this refuses it again for a run that arrives
	 * by another route, such as the queue.
	 *
	 * @throws IOException if a pin is not {@code name@version} of a pack a
	 *                     channel offers, or the corpus cannot be built
	 */
	public Corpus corpusFor(List<String> pinSpecs) throws IOException {
		if (pinSpecs == null || pinSpecs.stream().allMatch(p -> p == null || p.isBlank())) {
			return currentCorpus();
		}
		List<String> specs = channels.resolveRunPins(pinSpecs);
		String key = String.join("\n", new java.util.TreeSet<>(specs));
		Corpus cached = pinnedCorpora.get(key);
		if (cached != null) {
			return cached;
		}
		List<DuckStorePacks.Pack> pinned = new AssertionPackFetcher()
				.fetch(sourcesFrom(specs));
		DuckStore base = storeLocator.load();
		List<DuckStorePacks.Pack> all = new ArrayList<>();
		all.add(basePack(base));
		all.addAll(pinned);
		DuckStore merged = DuckStorePacks.merge(all);
		DuckAssertionSource built = DuckAssertionSource.from(merged, Path.of(corpusRoot));
		verifyExecutable(merged, built);
		Corpus corpus = new Corpus(merged, built, List.copyOf(pinned));
		pinnedCorpora.put(key, corpus);
		LOGGER.info("DuckDB corpus for this run's pins: {} assertions from {}",
				built.findAll().size(),
				pinned.stream().map(DuckStorePacks.Pack::label).toList());
		return corpus;
	}

	/**
	 * Do the configured pins differ from what is loaded?
	 *
	 * <p>The one staleness question this service can answer alone, and worth
	 * answering: a values file can be updated without anyone POSTing a refresh,
	 * and until they do the engine runs assertions the deployment no longer
	 * describes.
	 *
	 * <p>It cannot answer the other one - whether a NEWER pack exists somewhere -
	 * because a pinned digest is all it knows. That needs a registry query, and
	 * it belongs where update decisions are made rather than in a validation
	 * engine.
	 */
	public List<String> pendingPackChanges() {
		Map<String, String> loadedByName = new java.util.LinkedHashMap<>();
		for (DuckStorePacks.Pack pack : packs) {
			loadedByName.put(pack.name(), pack.digest());
		}
		List<String> pending = new ArrayList<>();
		List<AssertionPackFetcher.Source> configured;
		try {
			configured = configuredPackSources();
		} catch (IOException e) {
			// A shorthand default whose channel cannot be read right now. Report
			// it as the unanswered question it is rather than throwing: this
			// method exists to describe staleness, and a status endpoint that
			// fails because a remote index is unreachable tells the caller less
			// than the reason does.
			return List.of("cannot tell: the configured default could not be "
					+ "resolved from its channel - " + e.getMessage());
		}
		for (AssertionPackFetcher.Source source : configured) {
			String have = loadedByName.remove(source.name());
			String want = "sha256:" + source.sha256().replaceFirst("^sha256:", "");
			if (have == null) {
				pending.add(source.name() + " " + source.version()
						+ " is configured and not loaded");
			} else if (!have.equalsIgnoreCase(want)) {
				pending.add(source.name() + " is loaded at " + have
						+ " and configured as " + want);
			}
		}
		loadedByName.forEach((name, digest) ->
				pending.add(name + " is loaded and no longer configured"));
		return pending;
	}

	/** The packs the current corpus was assembled from, newest swap wins. */
	private volatile List<DuckStorePacks.Pack> packs = List.of();

	/**
	 * Replaces the assertion corpus with the bundled store merged with these
	 * packs, atomically.
	 *
	 * <p>Atomic in the only sense that matters here: the new corpus is built
	 * and validated COMPLETELY before anything is published, and the swap
	 * itself is two volatile writes. A validation already running holds its own
	 * reference and finishes against the corpus it started with - which is the
	 * behaviour you want, because a run that changed assertion sets halfway
	 * would produce a report describing neither.
	 *
	 * <p>On any failure the current corpus keeps serving and the exception
	 * carries the reason. The alternative - a half-applied swap, or an empty
	 * corpus after a bad fetch - reports every release as clean.
	 *
	 * @return a description of what is now loaded
	 */
	public synchronized String reload(List<DuckStorePacks.Pack> incoming) throws IOException {
		// The bundled store is always the base. A pack set that replaced it
		// rather than extending it could quietly drop the international corpus,
		// and nothing in a report would look different.
		DuckStore base = storeLocator.load();
		List<DuckStorePacks.Pack> all = new java.util.ArrayList<>();
		all.add(basePack(base));
		all.addAll(incoming);

		DuckStore merged = DuckStorePacks.merge(all);
		// Built before the swap, so a corpus the source cannot read leaves the
		// old one in place instead of taking the engine down with it.
		DuckAssertionSource candidate = DuckAssertionSource.from(merged, Path.of(corpusRoot));
		verifyExecutable(merged, candidate);

		this.store = merged;
		this.loaded = candidate;
		this.packs = List.copyOf(incoming);

		String description = candidate.findAll().size() + " assertions in "
				+ candidate.declaredGroupNames().size() + " groups from "
				+ (incoming.isEmpty() ? "the bundled store only"
						: incoming.size() + " pack(s): " + incoming.stream()
								.map(DuckStorePacks.Pack::label).toList());
		LOGGER.info("DuckDB assertion corpus reloaded: {}", description);
		return description;
	}

	/**
	 * The base store as a pack, named by the store's OWN identity.
	 *
	 * <p>It used to be the literal {@code bundled} with {@code bundled} for a
	 * version and a digest, so a report could say only that the assertions came
	 * from something bundled - not which assertions, and nothing could be
	 * required of it. A store published before it carried an identity still
	 * reads that way, which is honest: that store cannot say what it is.
	 */
	private DuckStorePacks.Pack basePack(DuckStore base) throws IOException {
		Optional<DuckStore.PackRecord> identity = base.identity();
		DuckStore grouped = withCorpusGroups(base);
		return identity
				.map(id -> new DuckStorePacks.Pack(id.name(), id.version(),
						id.digest(), grouped))
				.orElseGet(() -> new DuckStorePacks.Pack("bundled",
						storeLocator.description(), "bundled", grouped));
	}

	/**
	 * The base store, declaring the corpus's groups when it declares none of
	 * its own.
	 *
	 * <p>Every store published before packs could declare groups - the bundled
	 * one included - has its groups in the corpus's {@code groups.xml}. Merged
	 * as it is, a pack that declares groups would REPLACE them: the merged store
	 * declares groups, so the corpus would no longer be consulted and every
	 * international group would vanish. Attached here, the corpus's groups are
	 * the base's like any pack's, so a pack adds to them and is refused if it
	 * redefines one.
	 *
	 * <p>Identity is taken before this, by the caller: the digest a store
	 * declares does not cover groups it never carried.
	 */
	private DuckStore withCorpusGroups(DuckStore base) throws IOException {
		if (base.grouping().isPresent() || corpusRoot == null || corpusRoot.isBlank()
				|| !Files.isRegularFile(Path.of(corpusRoot, "groups.xml"))) {
			return base;
		}
		return base.withGrouping(DuckAssertionSource.corpusGrouping(Path.of(corpusRoot)));
	}

	/**
	 * Does this corpus actually execute? Answered before the swap, not at 4am.
	 *
	 * <p>Digest verification proves a pack is what was approved and the merge
	 * proves two packs can be combined. Neither proves the combination RUNS. A
	 * pack's SQL can call a macro its base defines, and the base can stop
	 * defining it - which is not hypothetical: a publisher change dropped
	 * {@code substring_index} and four assertions died with "Scalar Function
	 * with name substring_index does not exist". Inside one store that surfaced
	 * in a test. Across packs fetched at runtime it would surface in a
	 * validation, hours later, as findings that never appeared.
	 *
	 * <p>So the merged store is applied to a throwaway in-memory DuckDB with
	 * EMPTY tables in the shapes it declares, and every assertion is executed
	 * against them. That catches what this check exists for - a missing macro,
	 * a missing table, a missing column, a statement that will not parse -
	 * because DuckDB binds all of those at execution.
	 *
	 * <p>What it deliberately does NOT catch is anything data-dependent. With
	 * no rows, {@code mapGroup = ''} against a SMALLINT never evaluates its
	 * cast and passes here, and that exact assertion errored in production for
	 * years. Empty tables answer "is this corpus coherent", and a real release
	 * answers "is it correct" - which is
	 * {@code AssertionCorpusDigestTest}'s job, against a committed fixture, at
	 * build time. Two questions, two checks; conflating them would make this
	 * one slow enough to skip.
	 *
	 * <p>Assertions needing a release this check does not supply are SKIPPED by
	 * the binder, not failed - the same path production takes when no previous
	 * release is configured.
	 */
	private void verifyExecutable(DuckStore merged, DuckAssertionSource candidate)
			throws IOException {
		long start = System.currentTimeMillis();
		try {
			Class.forName("org.duckdb.DuckDBDriver");
		} catch (ClassNotFoundException e) {
			throw new IOException("no DuckDB driver to verify the corpus with", e);
		}
		try (java.sql.Connection con = java.sql.DriverManager.getConnection("jdbc:duckdb:")) {
			try (java.sql.Statement st = con.createStatement()) {
				// Settings first: the lock below freezes every one but the
				// search path - see DuckDbValidationService.
				st.execute("SET old_implicit_casting=true");
			}
			// Before anything a pack supplied reaches the connection, the table
			// shapes included: none of it gets any file access.
			DuckConnections.lockDown(con, List.of());
			try (java.sql.Statement st = con.createStatement()) {
				// All THREE release schemas, each with the declared table
				// shapes and no rows. Prospective alone is not enough: an
				// assertion may mix statements that read the previous release
				// with statements that do not, and with no previous schema the
				// binder skips the first kind and the rest then fail on a
				// temporary table the skipped statement would have built. That
				// is a fact about the RELEASE configuration, not about whether
				// the packs cohere, and this check is only asking the latter.
				//
				// (It is also a real production behaviour worth knowing: a run
				// with no previous release does not cleanly skip such an
				// assertion, it fails it. component-centric-snapshot-
				// description-active-inactive-term-match.sql is one.)
				for (String schema : List.of("prospective", "previous", "dependency")) {
					st.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
					for (Map.Entry<String, String> table : merged.tableColumns().entrySet()) {
						st.execute("CREATE TABLE IF NOT EXISTS " + schema + "." + table.getKey()
								+ " (" + table.getValue() + ")");
					}
				}
				st.execute("SET search_path='prospective'");
				st.execute("CREATE SCHEMA IF NOT EXISTS rvf_results");
				st.execute("CREATE TABLE rvf_results.qa_result ("
						+ "id BIGINT, run_id BIGINT, assertion_id VARCHAR, concept_id BIGINT, "
						+ "details VARCHAR, component_id VARCHAR, table_name VARCHAR, "
						+ "skip_module_check BOOLEAN)");
			}
			DuckBinder binder = new DuckBinder(merged.sentinels(), new DuckBinder.Config(
					1L, "prospective", "previous", "dependency", "rvf_results.qa_result",
					null, List.of(), "20000101"));
			DuckDbAssertionExecutionService service =
					new DuckDbAssertionExecutionService(merged, binder, con);
			service.prepareSchema();

			// Resource assertions FIRST, exactly as DuckDbValidationService runs
			// them (selection.resources() before selection.assertions()). They
			// build the shared intermediate tables the rest select from -
			// res_edited_active_concepts, tmp_pt, ancestors - so in store order
			// four real assertions fail on a table nothing has created yet. A
			// check that does not reproduce production's ORDER measures a
			// corpus production never runs.
			List<Assertion> ordered = new java.util.ArrayList<>();
			List<Assertion> rest = new java.util.ArrayList<>();
			for (Assertion assertion : candidate.findAll()) {
				boolean isResource = assertion.getKeywords() != null
						&& java.util.Arrays.stream(assertion.getKeywords().split(","))
								.map(String::trim).anyMatch("resource"::equals);
				(isResource ? ordered : rest).add(assertion);
			}
			ordered.addAll(rest);

			List<String> broken = new java.util.ArrayList<>();
			for (TestRunItem item : service.execute(ordered)) {
				String message = item.getFailureMessage();
				if (message != null && !message.isBlank()
						&& !message.startsWith("Not run: requires")) {
					broken.add(merged.assertions()
							.get(String.valueOf(item.getAssertionUuid())).file()
							+ ": " + message);
				}
			}
			if (!broken.isEmpty()) {
				throw new IOException("the merged corpus does not execute - "
						+ broken.size() + " assertion(s) failed against empty tables, so the "
						+ "packs are internally inconsistent rather than merely disagreeing:\n  "
						+ String.join("\n  ", broken.subList(0, Math.min(10, broken.size()))));
			}
			LOGGER.info("Corpus verified executable: {} assertions in {}ms",
					candidate.findAll().size(), System.currentTimeMillis() - start);
		} catch (java.sql.SQLException e) {
			throw new IOException("could not verify the merged corpus: " + e.getMessage(), e);
		} catch (DuckDbAssertionExecutionService.SetupFailedException e) {
			// The prerequisites and ports themselves do not apply, so nothing
			// downstream of them would have been trustworthy either.
			throw new IOException("the merged corpus setup failed on "
					+ e.getFailures().size() + " statement(s): "
					+ String.join("; ", e.getFailures().subList(0,
							Math.min(5, e.getFailures().size()))), e);
		}
	}

	/**
	 * What the loaded corpus is made of, for the report and for an operator.
	 *
	 * <p>This is the provenance packs cost. Baked into the image, the tag named
	 * the corpus; fetched at runtime, only this can answer which assertions
	 * produced a report.
	 */
	public List<DuckStorePacks.Pack> loadedPacks() {
		// Deliberately does NOT force a load. An inspection method that can
		// throw - or that quietly fetches packs over the network - is not
		// usable from a health endpoint or an error path, and this one is called
		// from both.
		return packs;
	}

	/**
	 * The provenance of what is currently serving, base included.
	 *
	 * <p>{@link #loadedPacks()} is the CONFIGURED packs, which is empty on a
	 * deployment that pins none - so an operator asking what produced a report
	 * got an empty list on precisely the normal case. This answers from the
	 * store that is loaded, which names the base as a pack of its own.
	 *
	 * <p>Like {@code loadedPacks}, it never forces a load: before first use
	 * there is nothing serving, and saying so is the honest answer for an
	 * inspection endpoint.
	 */
	public List<DuckStore.PackRecord> loadedProvenance() throws IOException {
		DuckStore current = this.store;
		return current == null ? List.of() : current.provenance();
	}

	/**
	 * Fetches the configured packs and swaps, or leaves the corpus alone.
	 *
	 * <p>Configuration, not a request body: a caller who can name a URL can
	 * name any URL, and a pack is executable SQL. The endpoint decides WHEN to
	 * re-read what a deployment has already pinned - which is what makes an
	 * assertion update a config change plus a POST rather than an image build.
	 *
	 * <p>Each entry is {@code name=<name>;version=<v>;uri=<u>;sha256=<hex>},
	 * semicolon-separated because a URL contains commas far more often than it
	 * contains semicolons, and Spring splits list properties on commas.
	 */
	public String refreshConfiguredPacks() throws IOException {
		List<AssertionPackFetcher.Source> sources = configuredPackSources();
		if (sources.isEmpty()) {
			// Not an error: the bundled store alone is a legitimate deployment,
			// and it is what every current one runs.
			return reload(List.of());
		}
		return reload(new AssertionPackFetcher().fetch(sources));
	}

	/**
	 * The configured default pins, resolved.
	 *
	 * <p>Shorthand works here as well as in a run's own pins: the default is the
	 * corpus a request gets when it names none, and there is no reason for the
	 * two to be written differently. A deployment may therefore say
	 * {@code name=amtv4;version=...;uri=...;sha256=...} or just
	 * {@code amtv4@2026.09.2}.
	 */
	List<AssertionPackFetcher.Source> configuredPackSources() throws IOException {
		return sourcesFrom(channels.resolveAll(packSpecs));
	}

	/**
	 * Pin specs to fetchable sources.
	 *
	 * <p>Shared by the configured pins and a run's own, so a per-run pin is
	 * written exactly like a deployment's and neither grammar can drift into
	 * accepting what the other rejects.
	 */
	private static List<AssertionPackFetcher.Source> sourcesFrom(List<String> specs) {
		List<AssertionPackFetcher.Source> sources = new java.util.ArrayList<>();
		for (String spec : specs) {
			if (spec == null || spec.isBlank()) {
				continue;
			}
			java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
			for (String part : spec.split(";")) {
				String[] kv = part.split("=", 2);
				if (kv.length == 2) {
					fields.put(kv[0].trim().toLowerCase(java.util.Locale.ROOT), kv[1].trim());
				}
			}
			sources.add(new AssertionPackFetcher.Source(
					fields.getOrDefault("name", ""),
					fields.getOrDefault("version", ""),
					java.net.URI.create(fields.getOrDefault("uri", "")),
					fields.getOrDefault("sha256", ""),
					// By reference, so the token itself is a secret the platform
					// supplies rather than a string in a values file.
					fields.get("authheader")));
		}
		return sources;
	}

	/**
	 * What an assertion actually executes - its file, keywords and transpiled
	 * statements.
	 *
	 * <p>Empty for an assertion this store does not carry, which includes every
	 * Drools rule and MRCM check: those are not SQL and have no statements to
	 * show. The caller has to say so rather than imply the assertion is unknown.
	 */
	public Optional<DuckStore.StoredAssertion> storedAssertion(String uuid) {
		source();
		DuckStore current = store;
		return current == null
				? Optional.empty()
				: Optional.ofNullable(current.assertions().get(uuid));
	}

	@Override
	public List<Assertion> findAll() {
		return source().findAll();
	}

	@Override
	public Assertion findAssertionByUUID(UUID uuid) {
		return source().getAssertionByUuid(uuid);
	}

	@Override
	public Assertion getAssertionByUuid(UUID assertionUUID) {
		return source().getAssertionByUuid(assertionUUID);
	}

	@Override
	public List<Assertion> getAssertionsByKeyWords(String keyWord, boolean exactMatch) {
		return source().getAssertionsByKeyWords(keyWord, exactMatch);
	}

	@Override
	public Long count() {
		return (long) source().findAll().size();
	}

	/**
	 * A DECLARED group, empty or not.
	 *
	 * <p>Declared, not populated: this is what the submission check asks, and
	 * a group that selects nothing in this corpus - {@code loinc-authoring} -
	 * used to be refused with 412 where MySQL, which creates every declared
	 * group, accepts it. Unknown stays null, and stays a 412.
	 */
	@Override
	public AssertionGroup getAssertionGroupByName(String groupName) {
		return group(source(), groupName);
	}

	@Override
	public List<AssertionGroup> getAssertionGroupsByNames(List<String> groupNames) {
		return groupsIn(source(), groupNames);
	}

	/**
	 * The requested groups as the run's OWN corpus declares them.
	 *
	 * <p>A run that pins packs executes a corpus built for those pins, and a
	 * pinned pack may declare the very group the run asks for. Checked against
	 * what is serving instead, {@code amtv4@<version>} pinned on a deployment
	 * that serves no amtv4 was refused with 412 for a group its own pack
	 * declares. The corpus is built exactly as the worker will build it, and
	 * cached, so the worker's build costs nothing more.
	 *
	 * @throws IOException if the pins cannot be resolved or fetched
	 * @throws DuckStorePacks.ConflictException if the pinned packs cannot be
	 *     merged with the base
	 */
	@Override
	public List<AssertionGroup> getAssertionGroupsByNames(List<String> groupNames,
			List<String> assertionPacks) throws IOException {
		return groupsIn(corpusFor(assertionPacks).source(), groupNames);
	}

	private List<AssertionGroup> groupsIn(DuckAssertionSource corpus, List<String> groupNames) {
		List<AssertionGroup> groups = new ArrayList<>();
		for (String name : groupNames) {
			AssertionGroup group = group(corpus, name);
			if (group != null) {
				groups.add(group);
			}
		}
		return groups;
	}

	@Override
	public List<AssertionGroup> getAllAssertionGroups() {
		DuckAssertionSource corpus = source();
		List<AssertionGroup> groups = new ArrayList<>();
		for (String name : corpus.declaredGroupNames()) {
			groups.add(group(corpus, name));
		}
		return groups;
	}

	@Override
	public List<AssertionGroup> getGroupsForAssertion(Assertion assertion) {
		List<AssertionGroup> groups = new ArrayList<>();
		if (assertion != null && assertion.getUuid() != null) {
			DuckAssertionSource corpus = source();
			for (String name : corpus.groupsOf(assertion.getUuid())) {
				groups.add(group(corpus, name));
			}
		}
		return groups;
	}

	/** The group as {@code corpus} declares it, or null when it declares no such group. */
	private static AssertionGroup group(DuckAssertionSource corpus, String name) {
		if (!corpus.declaredGroupNames().contains(name)) {
			return null;
		}
		AssertionGroup group = new AssertionGroup();
		group.setName(name);
		group.setAssertions(new HashSet<>(corpus.getAssertionsInGroups(List.of(name))));
		return group;
	}

	// ---- keyed on a numeric id the store does not have: empty, not fabricated

	@Override
	public Assertion find(Long id) {
		LOGGER.debug("find({}) - the DuckDB corpus is keyed on UUID and has no numeric ids", id);
		return null;
	}

	@Override
	public List<Test> getTestsByAssertionId(Long assertionId) {
		return List.of();
	}

	@Override
	public List<AssertionGroup> getGroupsForAssertion(Long assertionId) {
		return List.of();
	}

	@Override
	public List<AssertionTest> getAssertionTests(Assertion assertion) {
		return List.of();
	}

	@Override
	public List<Test> getTests(Assertion assertion) {
		return List.of();
	}

	// ---- mutation: there is nothing to write to

	@Override
	public Assertion create(Assertion assertion) {
		throw readOnly("create an assertion");
	}

	@Override
	public Assertion save(Assertion assertion) {
		throw readOnly("save an assertion");
	}

	@Override
	public void delete(Assertion assertion) {
		throw readOnly("delete an assertion");
	}

	@Override
	public Assertion addTest(Assertion assertion, Test test) {
		throw readOnly("add a test");
	}

	@Override
	public Assertion addTest(Long assertionId, Test test) {
		throw readOnly("add a test");
	}

	@Override
	public Assertion addTests(Assertion assertion, Collection<Test> tests) {
		throw readOnly("add tests");
	}

	@Override
	public Assertion deleteTest(Assertion assertion, Test test) {
		throw readOnly("delete a test");
	}

	@Override
	public Assertion deleteTests(Assertion assertion, Collection<Test> tests) {
		throw readOnly("delete tests");
	}

	@Override
	public AssertionGroup addAssertionToGroup(Assertion assertion, AssertionGroup group) {
		throw readOnly("add an assertion to a group");
	}

	@Override
	public AssertionGroup removeAssertionFromGroup(Assertion assertion, AssertionGroup group) {
		throw readOnly("remove an assertion from a group");
	}

	@Override
	public AssertionGroup createAssertionGroup(AssertionGroup group) {
		throw readOnly("create an assertion group");
	}

	private static UnsupportedOperationException readOnly(String what) {
		return new UnsupportedOperationException("Cannot " + what + ": with "
				+ ExecutionEngine.PROPERTY + "=" + ExecutionEngine.DUCKDB + " the assertion corpus "
				+ "is the published store, not a database. Change the assertions repository and "
				+ "republish the store.");
	}
}
