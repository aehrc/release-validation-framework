package org.ihtsdo.rvf.core.service.duck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.ihtsdo.rvf.importer.AssertionGroupingRules;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Merges precompiled assertion packs into the one store an engine executes.
 *
 * <p>A pack is a published artefact, not a folder of scripts: the server cannot
 * compile SQL - transpilation is sqlglot at publish time, which is why a store
 * exists at all - so a pack carries statements already transpiled, plus the
 * source hashes those statements were compiled from, so
 * {@link DuckStoreLocator}'s corpus check still means something.
 *
 * <p>See {@code duck/ASSERTION-PACKS.md} for why this shape rather than a
 * layered image.
 *
 * <h2>The merge rules, and why each is what it is</h2>
 *
 * Taken from comparing the real 360-assertion international store against the
 * 560-assertion build that adds AMT, not from first principles:
 *
 * <ul>
 * <li><b>{@code formatVersion}, {@code runIdSentinel}, {@code qaResultToken},
 *     {@code sentinels}: must be identical.</b> These are the contract between
 *     the store and {@link DuckBinder}. A pack with a different sentinel table
 *     would have its placeholders left unbound, and unbound placeholders reach
 *     execution as literal text.
 * <li><b>The transpiler version must be identical.</b> Two sqlglot versions in
 *     one store means two dialects of DuckDB SQL, and nothing downstream could
 *     say which assertion was compiled by which.
 * <li><b>{@code knownTables} unions; {@code tableColumns} unions but overlaps
 *     must agree.</b> Both derive from RVF's own DDL, so an extension pack
 *     restates them identically - and if it does not, one pack's SQL is reading
 *     a table shape the other does not have.
 * <li><b>{@code assertions} are additive, and a uuid may repeat only if the
 *     entry is identical.</b> Identical repetition is normal: a national pack
 *     built from a combined corpus contains the international assertions too.
 *     Two DIFFERENT assertions under one uuid is a collision, and the report
 *     would attribute one's findings to the other.
 * <li><b>{@code ports} union BY MACRO NAME, and a redefinition is refused.</b>
 *     This is the rule that is not obvious. Ports are DuckDB macros emitted per
 *     PUBLISH rather than per corpus - the international store has 20 and the
 *     AMT build 19, and AMT carries its own {@code get_cr_ADRS_PT} - so
 *     appending them would let one pack silently change the meaning of another
 *     pack's SQL. That is the failure class that produces a plausible wrong
 *     report rather than an error.
 * <li><b>{@code prerequisites} union by file, and the same file with a
 *     different hash is refused</b>, for the same reason.
 * <li><b>Pack names are unique within a merge.</b> A requirement, a report and
 *     a refresh name a pack by its name alone, so two inputs sharing one could
 *     not be told apart - and a {@code requires} check would run against
 *     whichever was recorded last.
 * <li><b>{@code groups} and {@code policies} union BY NAME; a redefinition is
 *     refused, and so is a group naming a policy nothing declares.</b> A pack
 *     may ADD a group - that is how {@code amtv4} reaches a server whose corpus
 *     never heard of it - but a group is a rule over every assertion in the
 *     merge, so redefining another pack's group or policy changes which of THAT
 *     pack's assertions its users run, and nothing in the report would show it.
 *     Identical repetition is fine, as for assertions. A policy reference that
 *     resolves to nothing makes the rule silently select nothing by it, which
 *     is the same quiet narrowing. A pack's assertions may still JOIN another
 *     pack's group through their keywords, as they always could in a combined
 *     corpus: that is the group's rule applied, not changed.
 * </ul>
 *
 * <p>Every refusal names the packs and the key, because a merge conflict is
 * something a person has to resolve in a publishing pipeline they may not own.
 * The pack named as the earlier definition is the one that made it, not
 * always the base: with three or more packs it is often another pack.
 */
public final class DuckStorePacks {

	/**
	 * A pack and its provenance.
	 *
	 * <p>{@code name}, {@code version} and {@code digest} are not decoration:
	 * once packs are fetched at runtime, "which assertions produced this
	 * report" is unanswerable without them, and trading a rebuild for silent
	 * drift is no trade. {@link #merge} carries them into the merged store so a
	 * run can record what it executed.
	 */
	public record Pack(String name, String version, String digest, DuckStore store) {

		/** How this pack should read in a conflict message. */
		public String label() {
			return name + (version == null || version.isBlank() ? "" : "@" + version);
		}
	}

	/** The merge was refused. Every conflict, not the first. */
	public static class ConflictException extends RuntimeException {

		private final List<String> conflicts;

		ConflictException(List<String> conflicts) {
			super("assertion packs cannot be merged:\n  " + String.join("\n  ", conflicts));
			this.conflicts = List.copyOf(conflicts);
		}

		public List<String> getConflicts() {
			return conflicts;
		}
	}

	/**
	 * The name a port defines: {@code CREATE OR REPLACE MACRO foo(...)},
	 * {@code ... TABLE x.dual ...}, {@code ... FUNCTION bar ...}.
	 *
	 * <p>Keyed on the name and not the whole statement, because two packs
	 * defining the same macro with different bodies is exactly the case worth
	 * refusing, and keying on the text would call that two ports.
	 */
	private static final Pattern PORT_NAME = Pattern.compile(
			"CREATE\\s+(?:OR\\s+REPLACE\\s+)?(MACRO|TABLE|FUNCTION|PROCEDURE)\\s+"
					+ "([\\w.\"`]+)", Pattern.CASE_INSENSITIVE);

	private DuckStorePacks() {
	}

	/**
	 * Merges packs in order, the first being the base.
	 *
	 * @throws ConflictException if any rule above is broken
	 */
	public static DuckStore merge(List<Pack> packs) throws IOException {
		if (packs.isEmpty()) {
			throw new IllegalArgumentException(
					"no packs to merge - an empty store reports every release as clean");
		}
		ObjectMapper mapper = new ObjectMapper();
		Pack base = packs.get(0);
		ObjectNode out = (ObjectNode) mapper.readTree(base.store().toJson());
		List<String> conflicts = new ArrayList<>();

		// A requirement, a report and a refresh all name a pack by its name alone.
		Map<String, String> byName = new LinkedHashMap<>();
		for (Pack pack : packs) {
			String earlier = byName.putIfAbsent(pack.name(), pack.label());
			if (earlier != null) {
				conflicts.add("two packs in this merge are named " + pack.name() + " (" + earlier + " and "
						+ pack.label() + ") - a requirement or a report naming it could not tell them apart");
			}
		}

		// Provenance first, so even a refused merge has told the caller what it
		// was trying to combine.
		ArrayNode provenance = out.putArray("packs");
		for (Pack pack : packs) {
			ObjectNode entry = provenance.addObject();
			entry.put("name", pack.name());
			entry.put("version", pack.version());
			entry.put("digest", pack.digest());
			entry.put("assertions", pack.store().assertions().size());
		}

		// Each definition with the label of the pack that made it, so a conflict
		// names its owner rather than always the base.
		Map<String, String> ports = portsByName(base, conflicts);
		Map<String, String> portOwners = owners(ports.keySet(), base);
		Map<String, JsonNode> prerequisites = prerequisitesByFile(base);
		Map<String, String> prerequisiteOwners = owners(prerequisites.keySet(), base);
		Set<String> knownTables = new LinkedHashSet<>(base.store().knownTables());
		Map<String, String> tableColumns = new LinkedHashMap<>(base.store().tableColumns());
		Map<String, String> tableOwners = owners(tableColumns.keySet(), base);
		ObjectNode assertions = (ObjectNode) out.path("assertions");
		Map<String, String> assertionOwners = owners(base.store().assertions().keySet(), base);

		for (Pack pack : packs.subList(1, packs.size())) {
			DuckStore store = pack.store();
			mustMatch(conflicts, base, pack, "formatVersion",
					base.store().formatVersion(), store.formatVersion());
			mustMatch(conflicts, base, pack, "runIdSentinel",
					base.store().runIdSentinel(), store.runIdSentinel());
			mustMatch(conflicts, base, pack, "qaResultToken",
					base.store().qaResultToken(), store.qaResultToken());
			mustMatch(conflicts, base, pack, "sentinels",
					base.store().sentinels(), store.sentinels());
			mustMatch(conflicts, base, pack, "transpiler version",
					base.store().transpilerVersion(), store.transpilerVersion());

			knownTables.addAll(store.knownTables());
			store.tableColumns().forEach((table, columns) -> {
				String existing = tableColumns.putIfAbsent(table, columns);
				tableOwners.putIfAbsent(table, pack.label());
				if (existing != null && !existing.equals(columns)) {
					conflicts.add("table " + table + " is declared differently by "
							+ tableOwners.get(table) + " and " + pack.label()
							+ " - one pack's SQL reads a shape the other does not have");
				}
			});

			portsByName(pack, conflicts).forEach((name, statement) -> {
				String existing = ports.putIfAbsent(name, statement);
				portOwners.putIfAbsent(name, pack.label());
				if (existing != null && !existing.equals(statement)) {
					conflicts.add(pack.label() + " redefines " + name + ", already defined by "
							+ portOwners.get(name) + " - a redefinition silently changes the meaning "
							+ "of the other pack's SQL");
				}
			});

			prerequisitesByFile(pack).forEach((file, node) -> {
				JsonNode existing = prerequisites.putIfAbsent(file, node);
				prerequisiteOwners.putIfAbsent(file, pack.label());
				if (existing != null && !hashOf(existing).equals(hashOf(node))) {
					conflicts.add("prerequisite " + file + " differs between " + prerequisiteOwners.get(file)
							+ " and " + pack.label());
				}
			});

			JsonNode incoming = ((ObjectNode) toObject(store)).path("assertions");
			incoming.fieldNames().forEachRemaining(uuid -> {
				JsonNode entry = incoming.path(uuid);
				JsonNode existing = assertions.get(uuid);
				if (existing == null) {
					assertions.set(uuid, entry);
					assertionOwners.put(uuid, pack.label());
				} else if (!existing.equals(entry)) {
					// Identical repetition is fine and normal - a national pack
					// built from a combined corpus contains the international
					// assertions too. Two DIFFERENT assertions under one uuid
					// would have the report attribute one's findings to the
					// other.
					conflicts.add("assertion " + uuid + " is different in " + assertionOwners.get(uuid)
							+ " (" + existing.path("file").asText() + ") and " + pack.label()
							+ " (" + entry.path("file").asText() + ")");
				}
			});
		}

		checkRequirements(packs, conflicts);
		AssertionGroupingRules grouping = mergeGrouping(packs, conflicts);

		if (!conflicts.isEmpty()) {
			throw new ConflictException(conflicts);
		}

		out.remove("groups");
		out.remove("policies");
		if (grouping != null) {
			DuckStore.writeGrouping(out, grouping);
		}

		ArrayNode tables = out.putArray("knownTables");
		knownTables.forEach(tables::add);
		ObjectNode columns = out.putObject("tableColumns");
		tableColumns.forEach(columns::put);
		ArrayNode portArray = out.putArray("ports");
		ports.values().forEach(portArray::add);
		ArrayNode prereqArray = out.putArray("prerequisites");
		prerequisites.values().forEach(prereqArray::add);

		// Every input's requirements, not just the base's. `out` starts as the
		// base's JSON, so without this a merged store keeps only the base's and
		// silently drops what the packs on top of it demanded - and a later
		// merge against that store would not re-check them.
		ArrayNode requires = out.putArray("requires");
		Set<String> seen = new LinkedHashSet<>();
		for (Pack pack : packs) {
			for (JsonNode need : toObject(pack.store()).path("requires")) {
				if (seen.add(need.toString())) {
					requires.add(need);
				}
			}
		}
		if (requires.isEmpty()) {
			out.remove("requires");
		}

		return DuckStore.parse(out.toString());
	}

	/**
	 * Every input's groups and policies, united by name; null when no input declares any, so a
	 * merge of stores that predate groups still takes them from the corpus XML.
	 */
	private static AssertionGroupingRules mergeGrouping(List<Pack> packs, List<String> conflicts) {
		Map<String, Map<String, String>> groups = new LinkedHashMap<>();
		Map<String, String> groupOwners = new LinkedHashMap<>();
		Map<String, Map<String, String>> policies = new LinkedHashMap<>();
		Map<String, String> policyOwners = new LinkedHashMap<>();
		boolean declared = false;
		for (Pack pack : packs) {
			AssertionGroupingRules rules = pack.store().grouping().orElse(null);
			if (rules == null) {
				continue;
			}
			declared = true;
			unite("group", rules.groups(), pack, groups, groupOwners, conflicts);
			unite("policy", rules.policies(), pack, policies, policyOwners, conflicts);
		}
		if (!declared) {
			return null;
		}
		groups.forEach((name, rule) -> {
			for (String policy : AssertionGroupingRules.policiesReferencedBy(rule)) {
				if (!policies.containsKey(policy)) {
					conflicts.add("group " + name + ", declared by " + groupOwners.get(name)
							+ ", names policy " + policy + ", which nothing in this merge declares"
							+ " - the group would silently select nothing by it");
				}
			}
		});
		return AssertionGroupingRules.of(groups, policies);
	}

	private static void unite(String kind, Map<String, Map<String, String>> incoming, Pack pack,
			Map<String, Map<String, String>> into, Map<String, String> owners, List<String> conflicts) {
		incoming.forEach((name, definition) -> {
			Map<String, String> existing = into.putIfAbsent(name, definition);
			owners.putIfAbsent(name, pack.label());
			if (existing != null && !existing.equals(definition)) {
				conflicts.add(kind + " " + name + " is defined differently by " + owners.get(name)
						+ " and " + pack.label() + " (" + difference(existing, definition)
						+ ") - a pack may add a " + kind + ", not redefine one another pack declares,"
						+ " because that changes which of the other pack's assertions its users run");
			}
		});
	}

	/**
	 * Which attributes differ, each value shortened: a policy's uuid list runs to thousands of
	 * characters, and a refusal that prints it whole buries the one attribute that matters.
	 */
	private static String difference(Map<String, String> earlier, Map<String, String> later) {
		List<String> out = new ArrayList<>();
		Set<String> keys = new java.util.TreeSet<>(earlier.keySet());
		keys.addAll(later.keySet());
		for (String key : keys) {
			String a = earlier.get(key);
			String b = later.get(key);
			if (!java.util.Objects.equals(a, b)) {
				out.add(key + ": " + shorten(a) + " vs " + shorten(b));
			}
		}
		return String.join("; ", out);
	}

	private static String shorten(String value) {
		if (value == null) {
			return "absent";
		}
		return "'" + (value.length() > 80 ? value.substring(0, 77) + "..." : value) + "'";
	}

	/** {@code key -> label} for every key, all owned by {@code pack}. */
	private static Map<String, String> owners(Set<String> keys, Pack pack) {
		Map<String, String> owners = new LinkedHashMap<>();
		keys.forEach(key -> owners.put(key, pack.label()));
		return owners;
	}

	private static JsonNode toObject(DuckStore store) throws IOException {
		return new ObjectMapper().readTree(store.toJson());
	}

	/**
	 * {@code YYYY.MM.DD}, or {@code YYYY.MM.DD.N} for the Nth further store
	 * published that day - the only version shapes this can order. N is at least
	 * 1 with no leading zero, so {@code .01} and {@code .1} are not two spellings
	 * of one version, and at most 9 digits so it fits an int. The publisher's
	 * {@code pack_version.py} parses the same grammar.
	 */
	private static final Pattern DATE_VERSION = Pattern.compile(
			"(\\d{4})\\.(\\d{2})\\.(\\d{2})(?:\\.([1-9]\\d{0,8}))?");

	/**
	 * Every pack's declared requirements against what this merge actually holds.
	 *
	 * <p>The failure this turns into a refusal: when the publisher regression
	 * dropped {@code substring_index}, four assertions died at RUN time with
	 * "Scalar Function with name substring_index does not exist". The pack had
	 * fetched cleanly, matched its digest and merged without conflict - every
	 * check passed and the corpus was broken. A pack that states what it needs
	 * of its base fails at merge instead, with both versions named.
	 */
	private static void checkRequirements(List<Pack> packs, List<String> conflicts)
			throws IOException {
		// Everything the merge HOLDS, not just what was handed in by name. A
		// merged store is a legitimate base for a later merge - see
		// DuckStore.toJson - and it arrives as ONE pack under one name while
		// containing several. Keying only on the given names would refuse a
		// carried `requires international` against a base that contains
		// international, which is the opposite of the intent.
		Map<String, DuckStore.PackRecord> present = new LinkedHashMap<>();
		for (Pack pack : packs) {
			present.put(pack.name(), new DuckStore.PackRecord(pack.name(),
					pack.version(), pack.digest(), pack.store().assertions().size()));
			for (DuckStore.PackRecord nested : pack.store().packs()) {
				present.putIfAbsent(nested.name(), nested);
			}
		}
		for (Pack pack : packs) {
			for (DuckStore.Requirement need : pack.store().requirements()) {
				DuckStore.PackRecord target = present.get(need.pack());
				if (target == null) {
					conflicts.add(pack.label() + " requires " + need.describe()
							+ ", but this merge has no pack called " + need.pack()
							+ " - it holds " + present.keySet());
					continue;
				}
				if (need.kind() == DuckStore.Requirement.Kind.DIGEST) {
					if (!need.value().equals(target.digest())) {
						conflicts.add(pack.label() + " requires " + need.describe()
								+ ", but " + label(target) + " is " + target.digest()
								+ " - this is a combination nobody validated");
					}
					continue;
				}
				Integer ordered = compareDateVersions(target.version(), need.value());
				if (ordered == null) {
					// Versions are DATES here, not semver, so the comparison has
					// to be defined rather than assumed. A lexicographic compare
					// happens to order YYYY.MM.DD and silently mis-orders
					// everything else - 2026.9.1 above 2026.10.1, 2026.12.17.9
					// above 2026.12.17.10 - so anything this cannot parse is
					// refused rather than guessed at.
					conflicts.add(pack.label() + " requires " + need.describe()
							+ " and " + label(target) + " is " + target.version()
							+ ", but versions are compared as YYYY.MM.DD or YYYY.MM.DD.N "
							+ "and one of these is neither, so the requirement cannot be checked");
				} else if (ordered < 0) {
					conflicts.add(pack.label() + " requires " + need.describe()
							+ ", but this merge has " + label(target)
							+ " - the older corpus may not define what this pack calls");
				}
			}
		}
	}

	/** How a pack present in the merge should read in a refusal. */
	private static String label(DuckStore.PackRecord pack) {
		return pack.name() + (pack.version() == null || pack.version().isBlank()
				? "" : "@" + pack.version());
	}

	/**
	 * {@code left <=> right} as dated versions, or null when either is not one.
	 *
	 * <p>Field by field, with a bare date ordering before the same date's
	 * {@code .1}: {@code 2026.12.17 < 2026.12.17.1 < 2026.12.17.2 < 2026.12.18},
	 * and {@code .10} after {@code .9}.
	 *
	 * <p>Null rather than a fallback: the caller refuses on it, and the whole
	 * point of this method existing is that "it happens to sort correctly" is
	 * not a comparison.
	 */
	static Integer compareDateVersions(String left, String right) {
		Matcher l = DATE_VERSION.matcher(left == null ? "" : left);
		Matcher r = DATE_VERSION.matcher(right == null ? "" : right);
		if (!l.matches() || !r.matches()) {
			return null;
		}
		for (int group = 1; group <= 4; group++) {
			int diff = Integer.compare(versionField(l, group), versionField(r, group));
			if (diff != 0) {
				return diff;
			}
		}
		return 0;
	}

	/** One field of a matched version; an absent {@code .N} is 0. */
	private static int versionField(Matcher version, int group) {
		String field = version.group(group);
		return field == null ? 0 : Integer.parseInt(field);
	}

	private static Map<String, String> portsByName(Pack pack, List<String> conflicts) {
		Map<String, String> byName = new LinkedHashMap<>();
		for (String statement : pack.store().ports()) {
			Matcher m = PORT_NAME.matcher(statement);
			// An unrecognised port is keyed on its own text: better to carry it
			// twice than to drop it, and better to say so than to guess a name.
			String key = m.find() ? m.group(2).toLowerCase(java.util.Locale.ROOT)
					: "verbatim:" + statement;
			String previous = byName.put(key, statement);
			if (previous != null && !previous.equals(statement)) {
				conflicts.add(pack.label() + " defines " + key + " twice, differently");
			}
		}
		return byName;
	}

	private static Map<String, JsonNode> prerequisitesByFile(Pack pack) throws IOException {
		Map<String, JsonNode> byFile = new LinkedHashMap<>();
		JsonNode array = toObject(pack.store()).path("prerequisites");
		for (JsonNode node : array) {
			byFile.put(node.path("file").asText(), node);
		}
		return byFile;
	}

	private static String hashOf(JsonNode prerequisite) {
		return prerequisite.path("sha256").asText("");
	}

	private static void mustMatch(List<String> conflicts, Pack base, Pack pack, String what,
			Object expected, Object actual) {
		if (!java.util.Objects.equals(expected, actual)) {
			conflicts.add(what + " differs: " + base.label() + " has " + expected
					+ ", " + pack.label() + " has " + actual);
		}
	}
}
