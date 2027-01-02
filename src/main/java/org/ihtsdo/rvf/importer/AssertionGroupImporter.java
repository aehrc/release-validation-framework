package org.ihtsdo.rvf.importer;

import org.ihtsdo.rvf.core.data.model.Assertion;
import org.ihtsdo.rvf.core.data.model.AssertionGroup;
import org.ihtsdo.rvf.core.service.AssertionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.InputStream;
import java.util.*;
import java.util.stream.Collectors;
import org.ihtsdo.rvf.config.ConditionalOnMysqlEngine;

/**
 * Imports assertion groups from {@link AssertionGroupingXml#GROUPS_RESOURCE_FILENAME} and
 * {@link AssertionGroupingXml#POLICIES_RESOURCE_FILENAME}, assigning each {@link Assertion} to zero
 * or more {@link AssertionGroup}s according to {@code group} element rules.
 *
 * <p>Layout (see {@link AssertionGroupingXml} for element and attribute names):
 * <ul>
 *   <li>{@code policies.xml} &mdash; {@code policyValues/policy} named policies with
 *       {@code assertionUuids}, {@code assertionTextPhrases}, and/or {@code categoryWithCentrePairs}.</li>
 *   <li>{@code groups.xml} &mdash; {@code assertionGroupingStrategy/group} elements referencing
 *       policies via {@code excludeByPolicy} and {@code includeByPolicy}.</li>
 * </ul>
 *
 * <p>For a given assertion and group definition, membership is decided in order:
 * <ol>
 *   <li><strong>Exclusions</strong> &mdash; if any applies, the assertion is not in the group:
 *       UUID listed under a named policy in {@code excludeByPolicy}, or assertion text matches a
 *       named {@code assertionTextPhrases} policy (comma-separated policy names);
 *       assertion keywords (comma-separated) contain any token from {@code excludeCategories}.</li>
 *   <li><strong>{@code includeByPolicy}</strong> &mdash; assertion is included when any named policy
 *       matches by UUID list, or by {@code categoryWithCentrePairs} (category and centre both present
 *       in assertion keywords, category is a default validation category, centre is not).</li>
 *   <li><strong>{@code includeStandaloneCategories}</strong> &mdash; overlap between the group's token
 *       list and the assertion's keyword tokens, with special handling for the default category
 *       keywords ({@code file-centric-validation}, {@code component-centric-validation},
 *       {@code release-type-validation}).</li>
 * </ol>
 * If no inclusion rule matches, the assertion is not added to that group.
 *
 * <p>On import, existing groups are cleared of assertions, missing groups are created, and only groups
 * listed in the manifest are populated; other groups in the database are removed from the working set
 * for this pass.
 */
@Service
@Transactional
@ConditionalOnMysqlEngine
public class AssertionGroupImporter {

    private static final Logger LOGGER = LoggerFactory.getLogger(AssertionGroupImporter.class);

    private final AssertionService assertionService;

    private Map<String, List<String>> manifestPolicyUuids = Map.of();
    private Map<String, List<String>> manifestPolicyTextPhrases = Map.of();
    private Map<String, List<List<String>>> manifestPolicyCategoryCentrePairs = Map.of();
    private Map<String, Map<String, String>> manifestGroups = Map.of();
    /** Keyword tokens treated as default "category" dimensions for standalone and centre matching. */
    private final List<String> defaultStandaloneCategories = List.of("file-centric-validation", "component-centric-validation", "release-type-validation");

    /**
     * @param assertionService persistence and group membership API
     */
    @Autowired
    public AssertionGroupImporter(AssertionService assertionService) {
        this.assertionService = assertionService;
    }

    /**
     * Loads policies and groups from the assertions package XML files, then rebuilds group
     * membership in the database.
     *
     * @param groupsInputStream {@link AssertionGroupingXml#GROUPS_RESOURCE_FILENAME} content
     * @param policiesInputStream {@link AssertionGroupingXml#POLICIES_RESOURCE_FILENAME} content
     */
    public void importAssertionGroups(InputStream groupsInputStream, InputStream policiesInputStream) {
        load(AssertionGroupingRules.fromXml(groupsInputStream, policiesInputStream));
        importAssertionGroupsCore();
    }

    /**
     * Resolve group membership from the packaged XML alone, touching no database.
     *
     * <p>{@link #importAssertionGroups} applies exactly these rules and then writes the result
     * through {@code assertionService}; this returns it instead. Two reasons that is worth
     * having: the decision is otherwise only observable as a database side effect, and a
     * runtime that executes assertions without RVF's schema - the DuckDB engine, or any
     * offline analysis of a corpus - still has to know which assertions a named group selects.
     * Running a corpus unfiltered is not a neutral choice: on an Australian release the
     * unfiltered IHTSDO corpus spent 84% of its findings on ten other countries' assertions.
     *
     * @return assertion uuid to the set of group names containing it
     */
    public Map<String, Set<String>> resolveGroups(InputStream groupsInputStream,
            InputStream policiesInputStream, Collection<Assertion> assertions) {
        return resolveGroups(AssertionGroupingRules.fromXml(groupsInputStream, policiesInputStream), assertions);
    }

    /**
     * As {@link #resolveGroups(InputStream, InputStream, Collection)}, for definitions already
     * parsed - from the corpus XML, or declared by assertion packs and merged.
     *
     * @return assertion uuid to the set of group names containing it
     */
    public Map<String, Set<String>> resolveGroups(AssertionGroupingRules rules,
            Collection<Assertion> assertions) {
        load(rules);
        if (manifestGroups.isEmpty()) {
            throw new IllegalStateException(AssertionGroupingXml.GROUPS_RESOURCE_FILENAME
                    + " must define <assertionGroupingStrategy> with one or more <group> elements.");
        }
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Assertion assertion : assertions) {
            Set<String> groups = new LinkedHashSet<>();
            manifestGroups.forEach((name, rule) -> {
                if (assertionMatchesGroupRule(assertion, rule)) {
                    groups.add(name);
                }
            });
            out.put(assertion.getUuid().toString(), groups);
        }
        return out;
    }

    private void load(AssertionGroupingRules rules) {
        manifestPolicyUuids = new HashMap<>();
        manifestPolicyTextPhrases = new HashMap<>();
        manifestPolicyCategoryCentrePairs = new HashMap<>();
        rules.policies().forEach((name, policy) -> {
            String uuids = policy.get(AssertionGroupingXml.ATTR_ASSERTION_UUIDS);
            if (uuids != null) {
                manifestPolicyUuids.put(name, parseCommaUuidList(uuids));
            }
            String textPhrases = policy.get(AssertionGroupingXml.ATTR_ASSERTION_TEXT_PHRASES);
            if (textPhrases != null) {
                manifestPolicyTextPhrases.put(name, parsePipeSeparatedPhrases(textPhrases));
            }
            String categoryCentrePairs = policy.get(AssertionGroupingXml.ATTR_CATEGORY_WITH_CENTRE_PAIRS);
            if (categoryCentrePairs != null) {
                manifestPolicyCategoryCentrePairs.put(name, parseCategoryWithCentrePairs(categoryCentrePairs));
            }
        });
        manifestGroups = rules.groups();
    }

    /** Splits a comma-separated UUID list from manifest policy definitions. */
    private static List<String> parseCommaUuidList(String csv) {
        List<String> out = new ArrayList<>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** Splits a comma-separated attribute value into trimmed non-empty tokens. */
    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** UUIDs declared for a policy name in the loaded manifest, or empty if absent. */
    private List<String> policyUuidsFromManifest(String policyKey) {
        List<String> fromManifest = manifestPolicyUuids.get(policyKey);
        if (fromManifest == null || fromManifest.isEmpty()) {
            return List.of();
        }
        return fromManifest;
    }

    /** Pipe-separated phrases declared for a policy name, or empty if absent. */
    private List<String> policyTextPhrasesFromManifest(String policyKey) {
        List<String> fromManifest = manifestPolicyTextPhrases.get(policyKey);
        if (fromManifest == null || fromManifest.isEmpty()) {
            return List.of();
        }
        return fromManifest;
    }

    private static List<String> parsePipeSeparatedPhrases(String pipeSeparated) {
        return Arrays.stream(pipeSeparated.split("\\|")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** Each entry is a [category, centre] pair from a pipe-separated {@code category,centre} list. */
    private static List<List<String>> parseCategoryWithCentrePairs(String pipeSeparated) {
        List<List<String>> pairs = new ArrayList<>();
        for (String raw : pipeSeparated.split("\\|")) {
            List<String> pair = splitCsv(raw.trim());
            if (pair.size() == 2) {
                pairs.add(pair);
            }
        }
        return pairs;
    }

    private List<List<String>> policyCategoryCentrePairsFromManifest(String policyKey) {
        List<List<String>> fromManifest = manifestPolicyCategoryCentrePairs.get(policyKey);
        if (fromManifest == null || fromManifest.isEmpty()) {
            return List.of();
        }
        return fromManifest;
    }

    private static String normalizePolicyToken(String token) {
        return token == null ? "" : token.trim();
    }

    /** @return whether {@code uuid} is listed under the named manifest policy */
    private boolean uuidInPolicyList(String policyName, String uuid) {
        return policyUuidsFromManifest(normalizePolicyToken(policyName)).contains(uuid);
    }

    /**
     * Inclusion via {@code includeStandaloneCategories}: after optional default-category shortcut,
     * any remaining token from the group list that appears in assertion keywords (excluding default
     * categories from both sides for the overlap pass) yields a match.
     */
    private boolean matchesIncludeStandaloneCategories(Assertion assertion, Map<String, String> group) {
        String includeStandaloneCategoriesCsv = group.get(AssertionGroupingXml.ATTR_INCLUDE_STANDALONE_CATEGORIES);
        if (includeStandaloneCategoriesCsv == null || includeStandaloneCategoriesCsv.isBlank()) {
            return false;
        }
        String assertionKeywords = assertion.getKeywords();
        List<String> assertionKeywordList = new ArrayList<>(splitCsv(assertionKeywords));
        List<String> tokenList = new ArrayList<>(splitCsv(includeStandaloneCategoriesCsv));
        for (String t : defaultStandaloneCategories) {
            String s = t.trim();
            if (assertionKeywords.equals(s) && tokenList.contains(s)) {
                return true;
            }
        }
        assertionKeywordList.removeAll(defaultStandaloneCategories);
        tokenList.removeAll(defaultStandaloneCategories);
        for (String t : tokenList) {
            String s = t.trim();
            if (assertionKeywordList.contains(s)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesCategoryCentrePolicy(Assertion assertion, String policyName) {
        List<List<String>> pairs = policyCategoryCentrePairsFromManifest(policyName);
        if (pairs.isEmpty()) {
            return false;
        }
        List<String> categoryTokens = splitCsv(assertion.getKeywords());
        for (List<String> categoryWithCentres : pairs) {
            if (defaultStandaloneCategories.contains(categoryWithCentres.get(0))
                    && !defaultStandaloneCategories.contains(categoryWithCentres.get(1))
                    && new HashSet<>(categoryTokens).containsAll(categoryWithCentres)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if the assertion should be excluded: a named {@code excludeByPolicy} matches by UUID or
     * assertion text phrase, or assertion keywords contain any {@code excludeCategories} token.
     */
    private boolean violatesExcludeByPolicy(Assertion assertion, String excludeByPolicyCsv, String excludeCategories) {
        if (excludedByNamedPolicies(assertion, excludeByPolicyCsv)) {
            return true;
        }
        return assertionKeywordsMatchExcludedCategories(assertion, excludeCategories);
    }

    private boolean excludedByNamedPolicies(Assertion assertion, String excludeByPolicyCsv) {
        if (!StringUtils.hasLength(excludeByPolicyCsv)) {
            return false;
        }
        String uuid = assertion.getUuid().toString();
        String assertionText = assertion.getAssertionText();
        for (String raw : splitCsv(excludeByPolicyCsv)) {
            String policyName = raw.trim();
            if (uuidInPolicyList(policyName, uuid)) {
                return true;
            }
            if (assertionTextMatchesPolicyPhrases(assertionText, policyName)) {
                return true;
            }
        }
        return false;
    }

    private boolean assertionTextMatchesPolicyPhrases(String text, String policyName) {
        List<String> phrases = policyTextPhrasesFromManifest(policyName);
        if (phrases.isEmpty()) {
            return false;
        }
        String lower = text.toLowerCase();
        for (String phrase : phrases) {
            if (lower.contains(phrase.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private boolean assertionKeywordsMatchExcludedCategories(Assertion assertion, String excludeCategories) {
        if (!StringUtils.hasLength(excludeCategories)) {
            return false;
        }
        List<String> assertionKeywordList = splitCsv(assertion.getKeywords());
        for (String raw : splitCsv(excludeCategories)) {
            String token = raw.trim();
            if (assertionKeywordList.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /** True if any named {@code includeByPolicy} matches by UUID or category-with-centre pairs. */
    private boolean matchesIncludeByPolicy(Assertion assertion, String includeByPolicyCsv) {
        String uuid = assertion.getUuid().toString();
        for (String raw : splitCsv(includeByPolicyCsv)) {
            String policyName = raw.trim();
            if (uuidInPolicyList(policyName, uuid)) {
                return true;
            }
            if (matchesCategoryCentrePolicy(assertion, policyName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code assertion} belongs in the group described by {@code group}'s rule attributes:
     * exclusions first, then {@code includeByPolicy} and {@code includeStandaloneCategories}.
     */
    private boolean assertionMatchesGroupRule(Assertion assertion, Map<String, String> group) {
        if (violatesExcludeByPolicy(assertion, group.get(AssertionGroupingXml.ATTR_EXCLUDE_BY_POLICY), group.get(AssertionGroupingXml.ATTR_EXCLUDE_CATEGORIES))) {
            return false;
        }

        String includeByPolicyCsv = group.get(AssertionGroupingXml.ATTR_INCLUDE_BY_POLICY);
        if (StringUtils.hasLength(includeByPolicyCsv) && matchesIncludeByPolicy(assertion, includeByPolicyCsv)) {
            return true;
        }

        return matchesIncludeStandaloneCategories(assertion, group);
    }

    /**
     * Clears existing manifest-defined groups, creates missing groups, drops assertions from groups
     * not in the manifest, and repopulates membership from the in-memory group elements loaded
     * from the manifest.
     *
     * @throws IllegalStateException if no group definitions were loaded from the manifest
     */
    private void importAssertionGroupsCore() {
        if (manifestGroups.isEmpty()) {
            throw new IllegalStateException(AssertionGroupingXml.GROUPS_RESOURCE_FILENAME
                    + " must define <assertionGroupingStrategy> with one or more <group> elements.");
        }
        List<AssertionGroup> allGroups = assertionService.getAllAssertionGroups();
        if (allGroups == null) {
            allGroups = new ArrayList<>();
        }
        List<String> existingGroups = new ArrayList<>();
        for (AssertionGroup group : allGroups) {
            LOGGER.info("Validation group is already created: {}", group.getName());
            group.removeAllAssertionsFromGroup();
            existingGroups.add(group.getName());
        }

        List<String> allGroupNames = new ArrayList<>(manifestGroups.keySet());

        for (String groupName : allGroupNames) {
            if (!existingGroups.contains(groupName)) {
                LOGGER.info("creating assertion group: {}", groupName);
                AssertionGroup group = new AssertionGroup();
                group.setName(groupName);
                allGroups.add(assertionService.createAssertionGroup(group));
            }
        }

        List<Assertion> allAssertions = assertionService.findAll();
        Set<String> nameSet = new LinkedHashSet<>(allGroupNames);
        allGroups = allGroups.stream().filter(ag -> nameSet.contains(ag.getName())).collect(Collectors.toList());

        for (AssertionGroup group : allGroups) {
            Map<String, String> def = manifestGroups.get(group.getName());
            if (def == null) {
                LOGGER.warn("Missing <group> definition for name {}", group.getName());
                continue;
            }
            int added = 0;
            for (Assertion assertion : allAssertions) {
                if (assertionMatchesGroupRule(assertion, def)) {
                    assertionService.addAssertionToGroup(assertion, group);
                    added++;
                }
            }
            LOGGER.info("Total assertions added {} for assertion group {}", added, group.getName());
        }
    }
}
