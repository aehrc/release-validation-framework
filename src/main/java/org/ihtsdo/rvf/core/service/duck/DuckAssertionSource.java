package org.ihtsdo.rvf.core.service.duck;

import org.ihtsdo.rvf.core.data.model.Assertion;
import org.ihtsdo.rvf.importer.AssertionGroupImporter;
import org.ihtsdo.rvf.importer.AssertionGroupingRules;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The assertion corpus and its group membership, with no database anywhere.
 *
 * <p>The DuckDB counterpart of {@link
 * org.ihtsdo.rvf.core.service.AssertionService}, restricted to the two questions
 * a validation run actually asks it: which assertions are in these groups, and
 * which are the resource assertions. Everything else on that interface -
 * create, save, delete, addTest, the AssertionTest and Test graph - exists to
 * populate and edit MySQL rows, and there are no rows here.
 *
 * <p>Both inputs are already published artefacts, so this class composes rather
 * than parses:
 * <ul>
 * <li>{@link DuckStore} carries each assertion's uuid, text, keywords and
 *     severity alongside its precompiled statements. It is built from the same
 *     manifest the MySQL importer reads, so the metadata is the same metadata.
 * <li>{@link AssertionGroupImporter#resolveGroups} applies the group rules
 *     without touching a database. Those rules are subtle (exclusions beat
 *     includes, three include paths, special handling for the default
 *     categories) and reimplementing them here would be a second copy to keep
 *     in step with the corpus.
 * </ul>
 *
 * <p>The RULES come from the store when it declares them - a pack carries its
 * own groups, and a merged store the union of every pack's - and otherwise from
 * the corpus's {@code groups.xml} and {@code policies.xml}, which is where every
 * store published before packs could declare groups gets them.
 *
 * <p>Keyed on assertion UUID throughout. The numeric {@code assertionId} is a
 * MySQL AUTO_INCREMENT artefact - it is assigned by the insert order of a
 * startup import that does not happen in this mode, so there is no value it
 * could truthfully hold. It is deliberately left null rather than synthesised:
 * a fabricated id would look like an identity, join to nothing, and differ
 * between two runs of the same corpus.
 *
 * <p>Immutable and cheap to hold: resolve once per store, share across runs.
 */
public final class DuckAssertionSource {

	private final List<Assertion> assertions;
	private final Map<String, Assertion> byUuid;
	private final Map<String, Set<String>> groupsByUuid;
	private final Set<String> declaredGroups;

	private DuckAssertionSource(List<Assertion> assertions, Map<String, Set<String>> groupsByUuid,
			Set<String> declaredGroups) {
		this.assertions = List.copyOf(assertions);
		this.groupsByUuid = Map.copyOf(groupsByUuid);
		this.declaredGroups = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(declaredGroups));
		Map<String, Assertion> index = new LinkedHashMap<>();
		assertions.forEach(a -> index.put(a.getUuid().toString(), a));
		this.byUuid = Map.copyOf(index);
	}

	/**
	 * Reads the corpus from a store and the two grouping files.
	 *
	 * <p>{@code groups.xml} and {@code policies.xml} ship in the assertion corpus
	 * root, beside the {@code manifest.xml} the store was published from. Passing
	 * streams rather than paths keeps this usable from a resource manager, a jar
	 * entry or a test fixture. Ignored when the store declares its own groups.
	 */
	public static DuckAssertionSource from(DuckStore store, InputStream groupsXml,
			InputStream policiesXml) {
		return from(store, store.grouping()
				.orElseGet(() -> AssertionGroupingRules.fromXml(groupsXml, policiesXml)));
	}

	/** Reads the corpus from a store, grouped by these rules. */
	public static DuckAssertionSource from(DuckStore store, AssertionGroupingRules rules) {
		List<Assertion> assertions = new ArrayList<>();
		for (DuckStore.StoredAssertion stored : store.assertions().values()) {
			assertions.add(toAssertion(stored));
		}
		// Null AssertionService: resolveGroups is documented DB-free and never
		// touches the field. Constructing it here rather than injecting a bean is
		// what keeps the importer a MySQL-only bean while its rules stay
		// available in a mode that has no MySQL.
		Map<String, Set<String>> groups = new AssertionGroupImporter(null)
				.resolveGroups(rules, assertions);
		// The @Transient groups field is what MysqlFailuresExtractor reads to
		// decide whether a failure is whitelist-eligible, so it is populated
		// here for the same reason the MySQL path populates it from the DB.
		// A CONCURRENT set, not an immutable one, and not a plain HashSet.
		//
		// These Assertion objects are shared between requests, and callers that
		// join groups - AssertionController.getAssertionsAndJoinGroups upstream -
		// call addGroup on them. Against an immutable set that throws; against a
		// plain HashSet two concurrent requests race for no gain, since the group
		// is already present and the add is a no-op.
		//
		// A concurrent set makes the caller's add safe AND idempotent, so the
		// shared corpus needs nothing from the caller. Cost is one set per
		// assertion at LOAD, not per request.
		assertions.forEach(a -> {
			Set<String> resolved = groups.getOrDefault(a.getUuid().toString(), Set.of());
			Set<String> live = ConcurrentHashMap.newKeySet(Math.max(1, resolved.size()));
			live.addAll(resolved);
			a.setGroups(live);
		});
		return new DuckAssertionSource(assertions, groups, rules.groups().keySet());
	}

	/** Convenience for the on-disk layout: a store file and a corpus root. */
	public static DuckAssertionSource from(Path storeFile, Path corpusRoot) throws IOException {
		return from(DuckStore.read(storeFile), corpusRoot);
	}

	/**
	 * For a store already read - by {@link DuckStoreLocator}, which may have
	 * taken it off the classpath rather than a path. The corpus is not read at
	 * all when the store declares its own groups.
	 */
	public static DuckAssertionSource from(DuckStore store, Path corpusRoot) throws IOException {
		Optional<AssertionGroupingRules> declared = store.grouping();
		return from(store, declared.isPresent() ? declared.get() : corpusGrouping(corpusRoot));
	}

	/**
	 * The corpus's {@code groups.xml} and {@code policies.xml}.
	 *
	 * @throws IOException if either file cannot be opened: with no grouping
	 *     files every requested group resolves to nothing, and a run over zero
	 *     assertions reports a clean pass
	 */
	public static AssertionGroupingRules corpusGrouping(Path corpusRoot) throws IOException {
		try (InputStream groups = Files.newInputStream(corpusRoot.resolve("groups.xml"));
				InputStream policies = Files.newInputStream(corpusRoot.resolve("policies.xml"))) {
			return AssertionGroupingRules.fromXml(groups, policies);
		}
	}

	/**
	 * Every assertion in these groups, de-duplicated, in store order.
	 *
	 * <p>The query {@code MysqlValidationService} makes: it asks for the groups by
	 * name and unions their assertions into a Set. The union is done here instead,
	 * because an {@code AssertionGroup} is a JPA entity whose only purpose in that
	 * code is to be immediately flattened.
	 *
	 * <p>Store order, not hash order, so that two runs of the same corpus execute
	 * the same assertions in the same sequence and their reports diff cleanly.
	 * An unknown group name selects nothing and is not an error - which matches
	 * {@code getAssertionGroupsByNames}, and is worth knowing when a run reports
	 * zero assertions.
	 */
	public List<Assertion> getAssertionsInGroups(Collection<String> groupNames) {
		Set<String> wanted = new LinkedHashSet<>(groupNames);
		List<Assertion> out = new ArrayList<>();
		for (Assertion assertion : assertions) {
			Set<String> in = groupsByUuid.getOrDefault(assertion.getUuid().toString(), Set.of());
			if (in.stream().anyMatch(wanted::contains)) {
				out.add(assertion);
			}
		}
		return out;
	}

	/**
	 * Mirrors {@code AssertionService.getAssertionsByKeyWords}, including its
	 * asymmetry.
	 *
	 * <p>{@code exactMatch} compares the WHOLE keywords field, not one token of
	 * it - the MySQL implementation is a derived query on the column, so
	 * {@code ("resource", true)} finds assertions keyworded exactly "resource"
	 * and not those keyworded "resource,AU". That is the call
	 * {@code MysqlValidationService} makes before every run, so the difference is
	 * the difference between building the shared tables and not.
	 */
	public List<Assertion> getAssertionsByKeyWords(String keyWord, boolean exactMatch) {
		List<Assertion> out = new ArrayList<>();
		for (Assertion assertion : assertions) {
			String keywords = assertion.getKeywords();
			if (exactMatch ? keywords.equals(keyWord) : keywords.contains(keyWord)) {
				out.add(assertion);
			}
		}
		return out;
	}

	/**
	 * Every assertion the store holds, in store order, as an IMMUTABLE list.
	 *
	 * <p>Immutable on purpose, and it has already earned it. The corpus is
	 * loaded once and shared by every request and every validation, so a caller
	 * that appends to this list is editing the assertion set the next run will
	 * execute. {@code GET /assertions?includeDroolsRules=true} did exactly that
	 * - it appended Drools rules to the list it was given - and because this is
	 * a {@code List.copyOf} it failed with an {@code UnsupportedOperationException}
	 * instead of quietly adding rules the engine has no statements for, which
	 * every later validation would have reported as "store and assertion corpus
	 * are out of step".
	 *
	 * <p>The MySQL implementation returns a fresh list from a query, so it
	 * tolerates the same caller. That difference is why the endpoint's
	 * assumption survived: it was only ever tested against the implementation
	 * that hides it.
	 */
	public List<Assertion> findAll() {
		// A MUTABLE COPY, because that is what the other implementation of this
		// interface returns and callers are entitled to assume it.
		//
		// AssertionServiceImpl.findAll() delegates to a Spring Data repository,
		// so it hands back a fresh list every call and its callers append to it.
		// Returning the corpus itself - even as an unmodifiable view - makes the
		// two implementations differ in a way no caller can see until one of them
		// throws, which is the actual defect. Handing back a copy costs this
		// implementation one list of a few hundred references per call and costs
		// the other implementation, and every caller, nothing at all.
		//
		// The objects in it are still shared; that is deliberate and safe,
		// because their group sets are concurrent - see from().
		return new ArrayList<>(assertions);
	}

	/** The assertion with this uuid, or null - as {@code findAssertionByUUID} does. */
	public Assertion getAssertionByUuid(UUID uuid) {
		return byUuid.get(uuid.toString());
	}

	/** The group names this assertion belongs to; empty for one in no group. */
	public Set<String> groupsOf(UUID uuid) {
		return groupsByUuid.getOrDefault(uuid.toString(), Set.of());
	}

	/**
	 * Every group the rules declare, in declaration order, whether or not it
	 * selects anything.
	 *
	 * <p>This, and not whether a group selects anything, is what decides whether
	 * a requested group EXISTS. A declared group can legitimately select nothing
	 * in one corpus - {@code loinc-authoring} has no rule at all - and MySQL,
	 * which creates every declared group, accepts it. Refusing it here refused
	 * a run for asking for a group that adds no assertion.
	 */
	public Set<String> declaredGroupNames() {
		return declaredGroups;
	}

	private static Assertion toAssertion(DuckStore.StoredAssertion stored) {
		Assertion assertion = new Assertion();
		assertion.setUuid(UUID.fromString(stored.uuid()));
		assertion.setAssertionText(stored.text());
		assertion.setKeywords(stored.keywords());
		assertion.setSeverity(stored.severity());
		return assertion;
	}
}
