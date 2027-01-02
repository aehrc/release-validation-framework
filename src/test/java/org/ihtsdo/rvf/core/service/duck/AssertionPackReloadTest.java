package org.ihtsdo.rvf.core.service.duck;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fetching a pack over HTTP, verifying its digest, and swapping the corpus -
 * or not, in which case the old corpus must still be serving.
 *
 * <p>A real {@link HttpServer} rather than a mocked client, because the things
 * that go wrong here are the ones a mock is least able to show: a body that
 * arrives but is not what was pinned, a 404 from a repository that moved a
 * release asset, a pack that parses but cannot be merged. All three are
 * exercised against a socket.
 *
 * <p>What matters most is the invariant after a failure. A pack is executable
 * SQL fetched over a network, and the failure mode to design against is not an
 * exception - it is an engine that ends up serving a half-applied assertion
 * set, because that reports a release as clean for assertions it no longer
 * holds.
 */
class AssertionPackReloadTest {

	private static final String UUID_BASE = "11111111-1111-1111-1111-111111111111";
	private static final String UUID_PACK = "22222222-2222-2222-2222-222222222222";

	private HttpServer server;
	private byte[] served = new byte[0];
	private byte[] servedIndex = new byte[0];
	private int status = 200;

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/pack.json", exchange -> {
			exchange.sendResponseHeaders(status, status == 200 ? served.length : -1);
			if (status == 200) {
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(served);
				}
			}
			exchange.close();
		});
		// The channel index, on the pack's own host: an index may only list
		// URLs at its own scheme and host.
		server.createContext("/index.json", exchange -> {
			exchange.sendResponseHeaders(200, servedIndex.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(servedIndex);
			}
			exchange.close();
		});
		server.start();
	}

	private void serveIndex(String body) {
		servedIndex = body.getBytes(StandardCharsets.UTF_8);
	}

	/** The channel that serves amtv4, with its index on the test server. */
	private String channel() {
		return "name=amtv4;index=http://127.0.0.1:" + server.getAddress().getPort() + "/index.json;packs=amtv4";
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	private URI uri() {
		return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/pack.json");
	}

	private void serve(String body) {
		served = body.getBytes(StandardCharsets.UTF_8);
	}

	private static String sha256(String s) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
				.digest(s.getBytes(StandardCharsets.UTF_8)));
	}

	/**
	 * A store with one assertion in a group the corpus below declares.
	 *
	 * <p>The declared {@code sha256} is the real prefix of the .sql this test
	 * writes into the corpus, because {@link DuckStoreLocator} verifies every
	 * assertion's recorded hash against the corpus file of the same name and
	 * refuses a store published from a different one. Faking it here would test
	 * a path production does not have.
	 */
	private static String store(String uuid, String file, String macro) {
		return """
				{
				 "formatVersion": 1,
				 "generator": {"sqlglot": "30.15.0"},
				 "runIdSentinel": "424242424242424242",
				 "qaResultToken": "qa_result",
				 "sentinels": [{"placeholder": "<RUNID>", "sentinel": "424242424242424242"},
				  {"placeholder": "<ASSERTIONUUID>", "sentinel": "rvfph_assertionuuid_"},
				  {"placeholder": "<PREVIOUS>", "sentinel": "rvfph_previous_"}],
				 "knownTables": ["concept_s"],
				 "tableColumns": {"concept_s": "id BIGINT"},
				 "ports": ["%s"],
				 "prerequisites": [],
				 "assertions": {
				  "%s": {"file": "%s", "sha256": "%s", "text": "%s",
				         "keywords": "component-centric-validation", "severity": "",
				         "statements": ["INSERT INTO qa_result (run_id, assertion_id, concept_id) SELECT 424242424242424242, 'rvfph_assertionuuid_', c.id FROM concept_s c"]}
				 }
				}
				""".formatted(macro, uuid, file, sourceHash(file), file);
	}

	/** The 16-char sha256 prefix of the .sql body this test writes for a file. */
	private static String sourceHash(String file) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(sourceOf(file).getBytes(StandardCharsets.UTF_8))).substring(0, 16);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static String sourceOf(String file) {
		return "-- " + file + "\ninsert into qa_result select 1;\n";
	}

	private static final String MACRO = "CREATE OR REPLACE MACRO m(x) AS x";
	private static final String MACRO_CONFLICTING = "CREATE OR REPLACE MACRO m(x) AS 1";

	/** The bundled store plus the groups/policies the source needs. */
	private DuckAssertionService serviceWith(Path dir, String packSpec) throws Exception {
		Files.createDirectories(dir.resolve("scripts"));
		for (String file : List.of("base.sql", "pack.sql", "something-else.sql")) {
			Files.writeString(dir.resolve("scripts").resolve(file), sourceOf(file));
		}
		Files.writeString(dir.resolve("store.json"), store(UUID_BASE, "base.sql", MACRO));
		Files.writeString(dir.resolve("groups.xml"), """
				<assertionGroupingStrategy>
				 <group name="component-centric-validation" includeStandaloneCategories="component-centric-validation"/>
				</assertionGroupingStrategy>
				""");
		Files.writeString(dir.resolve("policies.xml"), "<policyValues/>");
		DuckStoreLocator locator = new DuckStoreLocator(
				dir.resolve("store.json").toString(), dir.toString());
		return new DuckAssertionService(locator, dir.toString(),
				packSpec == null ? List.of() : List.of(packSpec), List.of());
	}

	/** As above, plus channels a pin may be named from. */
	private DuckAssertionService serviceWith(Path dir, String packSpec, String channelSpec)
			throws Exception {
		serviceWith(dir, null);
		DuckStoreLocator locator = new DuckStoreLocator(
				dir.resolve("store.json").toString(), dir.toString());
		return new DuckAssertionService(locator, dir.toString(),
				packSpec == null ? List.of() : List.of(packSpec),
				channelSpec == null ? List.of() : List.of(channelSpec));
	}

	/** An index as a channel publishes one: version, uri and the byte digest. */
	private String index(String channel, String version, String digest) {
		return """
				{"formatVersion": 1,
				 "channel": "%s",
				 "versions": [
				  {"version": "%s", "uri": "%s", "sha256": "%s", "assertions": 1}
				 ]}
				""".formatted(channel, version, uri(), digest);
	}

	private String spec(String digest) {
		return "name=amtv4;version=2026.09.1;uri=" + uri() + ";sha256=" + digest;
	}

	/** A store carrying its own identity, digest included. */
	private static String identifiedStore(String uuid, String file, String macro,
			String name, String version) {
		String json = store(uuid, file, macro);
		String digest;
		try {
			digest = DuckStore.parse(json).digest();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return json.replace(" \"assertions\": {",
				" \"pack\": {\"name\": \"" + name + "\", \"version\": \"" + version
						+ "\", \"corpusRef\": \"abc123\", \"digest\": \"" + digest
						+ "\", \"assertions\": 1},\n \"assertions\": {");
	}

	@Test
	void aDeploymentWithNoPacksStillReportsWhatItIsRunning(@TempDir Path dir)
			throws Exception {
		// The normal deployment: no packs pinned. loadedPacks() is configuration
		// and so answered [], which meant a report and GET /assertions/packs
		// said NOTHING about the assertions that ran on exactly the case that is
		// the norm. Provenance comes from the store instead.
		DuckAssertionService service = serviceWith(dir, null);
		Files.writeString(dir.resolve("store.json"),
				identifiedStore(UUID_BASE, "base.sql", MACRO, "international", "2026.07.27"));

		assertEquals(1, service.findAll().size(), "first use loads the bundled store");
		List<DuckStore.PackRecord> provenance = service.loadedProvenance();
		assertEquals(1, provenance.size(), "the base is a pack of its own");
		assertEquals("international", provenance.get(0).name());
		assertEquals("2026.07.27", provenance.get(0).version());
		assertTrue(provenance.get(0).digest().startsWith("sha256:"),
				provenance.get(0).digest());
		assertTrue(service.loadedPacks().isEmpty(), "and no packs were configured");
	}

	@Test
	void provenanceBeforeAnythingIsLoadedIsEmptyRatherThanAFetch(@TempDir Path dir)
			throws Exception {
		// An inspection method that loads - or fetches over the network - is not
		// usable from a health endpoint or an error path, and this is called
		// from both. Nothing is serving yet, and that is the honest answer.
		DuckAssertionService service = serviceWith(dir, null);
		assertTrue(service.loadedProvenance().isEmpty());
	}

	@Test
	void aVerifiedPackIsMergedAndSwappedIn(@TempDir Path dir) throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)));

		// First use loads the configured packs by itself. It used to serve the
		// bundled store alone until someone POSTed a refresh, which meant a pod
		// restart quietly dropped the pack.
		assertEquals(2, service.findAll().size(), "configured packs load on first use");

		String description = service.refreshConfiguredPacks();

		assertEquals(2, service.findAll().size(), "base plus pack");
		assertTrue(description.contains("amtv4@2026.09.1"), description);
		assertEquals(1, service.loadedPacks().size());
		assertEquals("amtv4", service.loadedPacks().get(0).name());
		assertTrue(service.loadedPacks().get(0).digest().startsWith("sha256:"));
		assertTrue(service.storedAssertion(UUID_PACK).isPresent(),
				"the pack's statements are what the engine would now execute");
	}

	@Test
	void aBodyThatIsNotWhatWasPinnedIsRefusedAndNothingChanges(@TempDir Path dir)
			throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		serve(pack);
		// Pin the digest of a DIFFERENT pack: the fetch succeeds, the bytes are
		// well-formed and parseable, and they are still not what was approved.
		String wrong = sha256(store(UUID_PACK, "something-else.sql", MACRO));
		DuckAssertionService service = serviceWith(dir, spec(wrong));

		IOException e = assertThrows(IOException.class, service::refreshConfiguredPacks);
		assertTrue(e.getMessage().contains("pinned"), e.getMessage());
		// And with nothing loaded yet it REFUSES to serve, rather than falling
		// back to the bundled corpus: fewer assertions validating a release is
		// indistinguishable from a clean pass.
		assertThrows(UncheckedIOException.class, service::findAll);
		assertTrue(service.loadedPacks().isEmpty());
	}

	@Test
	void anUnreachablePackLeavesTheCorpusAlone(@TempDir Path dir) throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)));
		service.refreshConfiguredPacks();
		assertEquals(2, service.findAll().size(), "loaded once, successfully");

		// The release asset moves, as they do.
		status = 404;
		IOException e = assertThrows(IOException.class, service::refreshConfiguredPacks);
		assertTrue(e.getMessage().contains("404"), e.getMessage());
		assertEquals(2, service.findAll().size(),
				"the corpus from the last good refresh keeps serving");
		assertEquals(1, service.loadedPacks().size());
	}

	/**
	 * A GitHub release asset is served by redirect, and the API decides what to
	 * send from the Accept header. Both defaults were wrong: the client did not
	 * follow redirects, so the fetch died on "returned HTTP 302", and it asked
	 * for {@code application/json}, which returns the asset's metadata rather
	 * than the asset. A private pack could not be fetched at all.
	 */
	@Test
	void aPackBehindARedirectIsFetched(@TempDir Path dir) throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		serve(pack);
		String accepted = "/asset";
		StringBuilder sawAccept = new StringBuilder();
		server.createContext(accepted, exchange -> {
			sawAccept.append(exchange.getRequestHeaders().getFirst("Accept"));
			exchange.getResponseHeaders().add("Location", uri().toString());
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
		URI asset = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + accepted);

		DuckAssertionService service = serviceWith(dir,
				"name=amtv4;version=2026.09.1;uri=" + asset + ";sha256=" + sha256(pack));

		assertEquals(2, service.findAll().size(), "the redirect was followed");
		assertEquals(1, service.loadedPacks().size());
		// EQUALITY, not contains. "application/octet-stream, application/json"
		// contains it and is still wrong: the GitHub API picks json from that
		// list and returns the asset's metadata, which fails the digest check
		// and, because the metadata carries download_count, hashes differently
		// every time.
		assertEquals("application/octet-stream", sawAccept.toString(),
				"asked for the asset, and nothing else");
	}

	@Test
	void aPackThatCannotBeMergedIsRefusedAndNothingChanges(@TempDir Path dir) throws Exception {
		// Parses, verifies, and redefines the bundled store's macro - the
		// conflict that would otherwise change the meaning of the base pack's
		// SQL.
		String pack = store(UUID_PACK, "pack.sql", MACRO_CONFLICTING);
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)));

		var conflict = assertThrows(DuckStorePacks.ConflictException.class,
				service::refreshConfiguredPacks);
		assertTrue(conflict.getMessage().contains("redefines"), conflict.getMessage());
		assertThrows(DuckStorePacks.ConflictException.class, service::findAll);
		assertTrue(service.loadedPacks().isEmpty());
	}

	@Test
	void anUnpinnedPackIsRejectedByConfigurationNotAtFetchTime(@TempDir Path dir)
			throws Exception {
		// No sha256 in the spec. Refused when the source is built, so a
		// deployment cannot start with an unpinnable pack configured and find
		// out on the first refresh.
		DuckAssertionService service = serviceWith(dir,
				"name=amtv4;version=1;uri=" + uri());
		IllegalArgumentException e =
				assertThrows(IllegalArgumentException.class, service::configuredPackSources);
		assertTrue(e.getMessage().contains("pinned"), e.getMessage());
	}

	@Test
	void aPackThatDoesNotExecuteIsRefusedAndNothingChanges(@TempDir Path dir) throws Exception {
		// The failure this check exists for. The pack is well-formed, its digest
		// matches, and it merges cleanly - every guard before this one passes -
		// but its SQL calls a macro nothing defines. Without the check the swap
		// succeeds and the assertion fails hours later inside a validation, as
		// findings that never appeared.
		//
		// Not hypothetical: a publisher change dropped substring_index and four
		// international assertions died with exactly this error. Inside one
		// store a test caught it; across packs fetched at runtime nothing
		// would have.
		String pack = store(UUID_PACK, "pack.sql", MACRO)
				.replace("c.id FROM concept_s c", "no_such_macro(c.id) FROM concept_s c");
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)));

		IOException e = assertThrows(IOException.class, service::refreshConfiguredPacks);
		assertTrue(e.getMessage().contains("does not execute"), e.getMessage());
		assertTrue(e.getMessage().contains("pack.sql"), e.getMessage());
		assertThrows(UncheckedIOException.class, service::findAll);
		assertTrue(service.loadedPacks().isEmpty());
	}

	@Test
	void aPackNeedingAReleaseThisCheckCannotSupplyIsNotAFailure(@TempDir Path dir)
			throws Exception {
		// An assertion comparing against the PREVIOUS release cannot execute
		// here, and must not be treated as broken: the binder skips it, exactly
		// as production does when no previous release is configured. Treating a
		// skip as a failure would make every release-type pack unloadable.
		String pack = store(UUID_PACK, "pack.sql", MACRO)
				.replace("FROM concept_s c", "FROM rvfph_previous_.concept_s c");
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)));

		service.refreshConfiguredPacks();
		assertEquals(2, service.findAll().size(), "loaded, with the skip left to the run");
	}

	@Test
	void noConfiguredPacksMeansTheBundledStoreAndThatIsNotAnError(@TempDir Path dir)
			throws Exception {
		// Every current deployment. A refresh with nothing configured must
		// reload the bundled store rather than empty the corpus.
		DuckAssertionService service = serviceWith(dir, null);
		String description = service.refreshConfiguredPacks();
		assertTrue(description.contains("bundled store only"), description);
		assertEquals(1, service.findAll().size());
	}

	@Test
	void aFilePackWorksBecauseThatIsHowTheVolumeLayoutFeedsIt(@TempDir Path dir)
			throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		Path packFile = dir.resolve("amtv4-pack.json");
		Files.writeString(packFile, pack);
		DuckAssertionService service = serviceWith(dir,
				"name=amtv4;version=1;uri=" + packFile.toUri() + ";sha256=" + sha256(pack));

		service.refreshConfiguredPacks();
		assertEquals(2, service.findAll().size());
	}


	/**
	 * A pin may be name@version, and is still pinned by digest.
	 *
	 * <p>This is the whole point of a channel: a pipeline variable can be a
	 * version and nothing else, and the digest - the thing that makes a report
	 * mean something, and the thing that caught an asset's metadata being served
	 * in place of the asset - comes from the channel's index rather than from
	 * somebody copying hex out of release notes.
	 */
	@Test
	void aPinMayNameAVersionAndTheDigestComesFromTheIndex(@TempDir Path dir) throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		serve(pack);
		serveIndex(index("amtv4", "2026.09.2", "sha256:" + sha256(pack)));
		DuckAssertionService service = serviceWith(dir, null, channel());

		DuckAssertionService.Corpus corpus = service.corpusFor(List.of("amtv4@2026.09.2"));

		assertEquals(2, corpus.source().findAll().size(), "base plus the named version");
		assertEquals(1, corpus.packs().size());
		assertEquals("2026.09.2", corpus.packs().get(0).version());
		assertTrue(corpus.packs().get(0).digest().startsWith("sha256:"),
				"still pinned: " + corpus.packs().get(0).digest());
	}

	/**
	 * An index whose digest is wrong is refused exactly as a hand-written pin is.
	 *
	 * <p>Resolving a digest rather than typing one must not become a way to skip
	 * checking it. The index says what the bytes should be; the fetcher still
	 * decides whether they are.
	 */
	@Test
	void anIndexDigestThatDoesNotMatchIsStillRefused(@TempDir Path dir) throws Exception {
		serve(store(UUID_PACK, "pack.sql", MACRO));
		serveIndex(index("amtv4", "2026.09.2",
				"sha256:" + sha256(store(UUID_PACK, "something-else.sql", MACRO))));
		DuckAssertionService service = serviceWith(dir, null, channel());

		IOException e = assertThrows(IOException.class,
				() -> service.corpusFor(List.of("amtv4@2026.09.2")));
		assertTrue(e.getMessage().contains("pinned"), e.getMessage());
	}

	/** A version the channel does not offer names what it does offer. */
	@Test
	void anUnknownVersionSaysWhichExist(@TempDir Path dir) throws Exception {
		serve(store(UUID_PACK, "pack.sql", MACRO));
		serveIndex(index("amtv4", "2026.09.2", "sha256:whatever"));
		DuckAssertionService service = serviceWith(dir, null, channel());

		IOException e = assertThrows(IOException.class,
				() -> service.corpusFor(List.of("amtv4@2026.09.9")));
		assertTrue(e.getMessage().contains("2026.09.2"),
				"says what it has: " + e.getMessage());
	}

	/**
	 * A pack no channel serves is refused rather than fetched.
	 *
	 * <p>The channel list is the trust boundary. Shorthand resolution must not
	 * become a way to reach a location this deployment was never configured to
	 * read, so an unlisted pack name fails before any request is made.
	 */
	@Test
	void aPackNoChannelServesIsRefused(@TempDir Path dir) throws Exception {
		serve(store(UUID_PACK, "pack.sql", MACRO));
		serveIndex(index("amtv4", "2026.09.2", "sha256:whatever"));
		DuckAssertionService service = serviceWith(dir, null, channel());

		IOException e = assertThrows(IOException.class,
				() -> service.corpusFor(List.of("somebody-elses-pack@1.0.0")));
		assertTrue(e.getMessage().contains("no configured channel"), e.getMessage());
	}

	/**
	 * An index that declares itself to be a different channel is refused.
	 *
	 * <p>Cheap, and the one check that distinguishes "this location was
	 * misconfigured" from "this location is serving somebody else's corpus".
	 */
	@Test
	void anIndexNamingAnotherChannelIsRefused(@TempDir Path dir) throws Exception {
		serve(store(UUID_PACK, "pack.sql", MACRO));
		serveIndex(index("somebody-else", "2026.09.2", "sha256:x"));
		DuckAssertionService service = serviceWith(dir, null, channel());

		IOException e = assertThrows(IOException.class,
				() -> service.corpusFor(List.of("amtv4@2026.09.2")));
		assertTrue(e.getMessage().contains("declares itself"), e.getMessage());
	}

	/**
	 * The index as GitHub serves a file on a branch, beside a pack served as a
	 * release asset - each answering only the Accept header the real API
	 * answers with bytes.
	 *
	 * <p>The index used to be a release asset, and re-uploading an asset
	 * allocates a new id, so the configured URL died on every publish. A file
	 * on a branch keeps its URL, but the contents API wants
	 * {@code application/vnd.github.raw}: octet-stream is a 415, and no Accept
	 * at all is the file's metadata. The asset wants octet-stream alone. One
	 * fetcher reads both, so getting either wrong fails here.
	 */
	@Test
	void anIndexOnABranchResolvesAPackThatIsAReleaseAsset(@TempDir Path dir) throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		byte[] packBytes = pack.getBytes(StandardCharsets.UTF_8);
		String base = "http://127.0.0.1:" + server.getAddress().getPort();
		String assetPath = "/repos/aehrc/rvf/releases/assets/898862373";
		byte[] indexBytes = """
				{"formatVersion": 1, "channel": "amtv4",
				 "versions": [{"version": "2026.09.2", "uri": "%s", "sha256": "sha256:%s"}]}
				""".formatted(base + assetPath, sha256(pack)).getBytes(StandardCharsets.UTF_8);
		byte[] metadata = "{\"name\": \"described, not served\"}".getBytes(StandardCharsets.UTF_8);

		server.createContext("/repos/aehrc/rvf/contents/amtv4-index.json", exchange -> {
			String accept = exchange.getRequestHeaders().getFirst("Accept");
			boolean raw = "application/vnd.github.raw".equals(accept)
					&& "ref=pack-index".equals(exchange.getRequestURI().getRawQuery());
			int code = "application/octet-stream".equals(accept) ? 415 : 200;
			byte[] body = raw ? indexBytes : metadata;
			exchange.sendResponseHeaders(code, code == 200 ? body.length : -1);
			if (code == 200) {
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
			}
			exchange.close();
		});
		server.createContext(assetPath, exchange -> {
			boolean octets = "application/octet-stream".equals(exchange.getRequestHeaders().getFirst("Accept"));
			byte[] body = octets ? packBytes : metadata;
			exchange.sendResponseHeaders(200, body.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
			exchange.close();
		});
		DuckAssertionService service = serviceWith(dir, null, "name=amtv4;index=" + base
				+ "/repos/aehrc/rvf/contents/amtv4-index.json?ref=pack-index;packs=amtv4");

		DuckAssertionService.Corpus corpus = service.corpusFor(List.of("amtv4@2026.09.2"));

		assertEquals(2, corpus.source().findAll().size(), "base plus the version the index named");
		assertEquals("sha256:" + sha256(pack), corpus.packs().get(0).digest());
	}

	/**
	 * A configured full spec still works, with or without channels configured.
	 * Only the deployment's own rvf.assertion.packs may carry one; a run may not
	 * (DuckPerRunPinsTest).
	 */
	@Test
	void aConfiguredFullSpecNeverTouchesTheIndex(@TempDir Path dir) throws Exception {
		String pack = store(UUID_PACK, "pack.sql", MACRO);
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)),
				"name=amtv4;index=file:///nonexistent-index.json;packs=amtv4");

		service.refreshConfiguredPacks();

		assertEquals(2, service.findAll().size(),
				"a pin carrying its own uri and digest never touches the index");
	}

	// ---- groups a pack declares

	/** A pack whose one assertion is keyworded {@code amtv4}, declaring these groups. */
	private static String groupedStore(String groups) {
		return store(UUID_PACK, "pack.sql", MACRO)
				.replace("\"keywords\": \"component-centric-validation\"", "\"keywords\": \"amtv4\"")
				.replace(" \"assertions\": {", " \"groups\": " + groups + ",\n \"assertions\": {");
	}

	private static final String AMT_GROUP = "[{\"name\": \"amtv4\", \"includeStandaloneCategories\": \"amtv4\"}]";

	private static List<String> names(List<org.ihtsdo.rvf.core.data.model.AssertionGroup> groups) {
		return groups.stream().map(org.ihtsdo.rvf.core.data.model.AssertionGroup::getName).toList();
	}

	@Test
	void aPinnedPackServesTheGroupItDeclaresBesideTheCorpusGroups(@TempDir Path dir) throws Exception {
		// The 2026-09-17 rollback, reproduced and fixed: the pack's assertions
		// loaded with the right digests and no group named them, because groups
		// came only from the corpus's groups.xml, which knows nothing of amtv4.
		String pack = groupedStore(AMT_GROUP);
		serve(pack);
		DuckAssertionService service = serviceWith(dir, spec(sha256(pack)));

		var amt = service.getAssertionGroupByName("amtv4");
		assertTrue(amt != null, "the group the pack declares exists");
		assertEquals(1, amt.getAssertions().size());
		assertEquals(UUID_PACK, amt.getAssertions().iterator().next().getUuid().toString());
		assertEquals(UUID_BASE, service.getAssertionGroupByName("component-centric-validation")
				.getAssertions().iterator().next().getUuid().toString(), "and the corpus's groups still resolve");
		assertEquals(List.of("component-centric-validation", "amtv4"), names(service.getAllAssertionGroups()));
		assertEquals(List.of("component-centric-validation", "amtv4"), names(service.getAssertionGroupsByNames(
				List.of("component-centric-validation", "amtv4"))), "what the submission check asks");
	}

	@Test
	void aPackRedefiningACorpusGroupIsRefusedAndNothingChanges(@TempDir Path dir) throws Exception {
		// The corpus's groups are the base's, so a pack may add to them but not
		// change one - here, widening it to pull its own assertions into every
		// run that asks for the international group.
		String pack = groupedStore("[{\"name\": \"component-centric-validation\", "
				+ "\"includeStandaloneCategories\": \"component-centric-validation,amtv4\"}]");
		serve(pack);
		DuckAssertionService service = serviceWith(dir, null);
		assertEquals(1, service.findAll().size(), "serving the corpus alone");

		DuckAssertionService refreshing = serviceWith(dir, spec(sha256(pack)));
		var conflict = assertThrows(DuckStorePacks.ConflictException.class, refreshing::refreshConfiguredPacks);
		assertTrue(conflict.getMessage().contains("group component-centric-validation is defined differently"),
				conflict.getMessage());
		assertEquals(1, service.findAll().size());
	}

	@Test
	void aDeclaredGroupThatSelectsNothingIsFoundNotRefused(@TempDir Path dir) throws Exception {
		// loinc-authoring in the real groups.xml has no rule at all. MySQL creates
		// it and accepts a run naming it; the DuckDB engine answered 412.
		DuckAssertionService service = serviceWith(dir, null);
		Files.writeString(dir.resolve("groups.xml"), """
				<assertionGroupingStrategy>
				 <group name="component-centric-validation" includeStandaloneCategories="component-centric-validation"/>
				 <group name="loinc-authoring" />
				</assertionGroupingStrategy>
				""");

		var empty = service.getAssertionGroupByName("loinc-authoring");
		assertTrue(empty != null, "declared, so it exists");
		assertTrue(empty.getAssertions().isEmpty());
		assertEquals(null, service.getAssertionGroupByName("no-such-group"), "undeclared is still unknown");
	}

	@Test
	void aRunIsCheckedAgainstTheGroupsItsOwnPinsDeclare(@TempDir Path dir) throws Exception {
		// The serving corpus has no amtv4. A run pinning amtv4 executes a corpus
		// that does, so the submission check has to ask THAT corpus.
		String pack = groupedStore(AMT_GROUP);
		serve(pack);
		serveIndex(index("amtv4", "2026.09.2", "sha256:" + sha256(pack)));
		DuckAssertionService service = serviceWith(dir, null, channel());

		assertTrue(service.getAssertionGroupsByNames(List.of("amtv4"), List.of()).isEmpty(),
				"no pins: the serving corpus, which has no amtv4");
		assertEquals(List.of("amtv4"), names(service.getAssertionGroupsByNames(
				List.of("amtv4"), List.of("amtv4@2026.09.2"))));
		assertTrue(service.getAssertionGroupByName("amtv4") == null, "and what is serving is unchanged");
	}
}
