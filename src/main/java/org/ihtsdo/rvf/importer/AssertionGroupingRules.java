package org.ihtsdo.rvf.importer;

import org.jdom2.Document;
import org.jdom2.Element;
import org.jdom2.JDOMException;
import org.jdom2.filter.ElementFilter;
import org.jdom2.input.SAXBuilder;
import org.jdom2.xpath.XPathFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The group and policy DEFINITIONS of {@code groups.xml} and {@code policies.xml}, parsed once and
 * independent of where they came from.
 *
 * <p>Two sources feed {@link AssertionGroupImporter}: the XML files beside a corpus's
 * {@code manifest.xml}, and - in the DuckDB engine - the {@code groups} and {@code policies}
 * sections an assertion pack declares in its store. Both describe the same thing, so both become
 * this, and the importer applies one set of rules to either.
 *
 * <p>A definition is its name and its attributes. Attributes are kept only when they are rule
 * attributes the importer reads and are non-blank, because the importer treats a blank attribute as
 * absent: two definitions that select the same assertions for the same reasons compare equal here,
 * which is what a merge deciding "is this the same group" needs.
 *
 * <p>Declaration order is preserved: it is the order {@code GET /groups} lists groups in.
 */
public final class AssertionGroupingRules {

	private static final Logger LOGGER = LoggerFactory.getLogger(AssertionGroupingRules.class);

	/** The attributes a {@code group} rule may carry, besides its name. */
	public static final Set<String> GROUP_ATTRIBUTES = Set.of(
			AssertionGroupingXml.ATTR_EXCLUDE_BY_POLICY,
			AssertionGroupingXml.ATTR_EXCLUDE_CATEGORIES,
			AssertionGroupingXml.ATTR_INCLUDE_BY_POLICY,
			AssertionGroupingXml.ATTR_INCLUDE_STANDALONE_CATEGORIES);

	/** The attributes a {@code policy} may carry, besides its name. */
	public static final Set<String> POLICY_ATTRIBUTES = Set.of(
			AssertionGroupingXml.ATTR_ASSERTION_UUIDS,
			AssertionGroupingXml.ATTR_ASSERTION_TEXT_PHRASES,
			AssertionGroupingXml.ATTR_CATEGORY_WITH_CENTRE_PAIRS);

	/** The attributes of a group that name policies. */
	private static final List<String> POLICY_REFERENCES = List.of(
			AssertionGroupingXml.ATTR_EXCLUDE_BY_POLICY,
			AssertionGroupingXml.ATTR_INCLUDE_BY_POLICY);

	public static final AssertionGroupingRules EMPTY = new AssertionGroupingRules(Map.of(), Map.of());

	private final Map<String, Map<String, String>> groups;
	private final Map<String, Map<String, String>> policies;

	private AssertionGroupingRules(Map<String, Map<String, String>> groups,
			Map<String, Map<String, String>> policies) {
		this.groups = freeze(groups);
		this.policies = freeze(policies);
	}

	/**
	 * Definitions given as data, refusing anything the importer would not read.
	 *
	 * <p>Strict where {@link #fromXml} is lenient, on purpose. The XML is a corpus file the importer
	 * has always read leniently, and it must keep resolving exactly as it does. A declaration inside
	 * a published store is a newer contract: an attribute this runtime does not understand was
	 * written by a publisher that meant something by it, and ignoring it would make an unchecked
	 * rule read as a checked one.
	 *
	 * @throws IllegalArgumentException for a blank or repeated name, or an unknown attribute
	 */
	public static AssertionGroupingRules of(Map<String, Map<String, String>> groups,
			Map<String, Map<String, String>> policies) {
		return new AssertionGroupingRules(checked("group", groups, GROUP_ATTRIBUTES),
				checked("policy", policies, POLICY_ATTRIBUTES));
	}

	private static Map<String, Map<String, String>> checked(String kind,
			Map<String, Map<String, String>> definitions, Set<String> allowed) {
		Map<String, Map<String, String>> out = new LinkedHashMap<>();
		definitions.forEach((name, attributes) -> {
			if (name == null || name.isBlank()) {
				throw new IllegalArgumentException("a " + kind + " is declared with no name");
			}
			List<String> unknown = new ArrayList<>();
			attributes.keySet().forEach(key -> {
				if (!allowed.contains(key)) {
					unknown.add(key);
				}
			});
			if (!unknown.isEmpty()) {
				throw new IllegalArgumentException(kind + " " + name + " uses " + unknown
						+ ", which this runtime does not understand (it reads " + new TreeSet<>(allowed)
						+ " besides the name). Ignoring it "
						+ "would resolve the " + kind + " differently from what its publisher "
						+ "declared, so it is refused instead.");
			}
			out.put(name, canonical(attributes, allowed));
		});
		return out;
	}

	/**
	 * Reads the two corpus files the way {@link AssertionGroupImporter} always has.
	 *
	 * <p>Lenient exactly where it was: a file that does not parse is logged and contributes nothing,
	 * either root may be nested, a group or policy with a blank name is skipped, and attributes the
	 * importer does not read are ignored. A name declared twice is refused, because the importer used
	 * to resolve such a group one way when importing and another when resolving, and a merge cannot
	 * say which of the two a corpus meant.
	 *
	 * @param groupsXml   {@code groups.xml}, or null for none
	 * @param policiesXml {@code policies.xml}, or null for none
	 */
	public static AssertionGroupingRules fromXml(InputStream groupsXml, InputStream policiesXml) {
		return new AssertionGroupingRules(
				read(groupsXml, AssertionGroupingXml.GROUPS_RESOURCE_FILENAME,
						AssertionGroupingXml.STRATEGY_ELEMENT, AssertionGroupingXml.GROUP_ELEMENT,
						GROUP_ATTRIBUTES),
				read(policiesXml, AssertionGroupingXml.POLICIES_RESOURCE_FILENAME,
						AssertionGroupingXml.POLICY_VALUES_ELEMENT, AssertionGroupingXml.POLICY_ELEMENT,
						POLICY_ATTRIBUTES));
	}

	private static Map<String, Map<String, String>> read(InputStream in, String file, String container,
			String child, Set<String> allowed) {
		Map<String, Map<String, String>> out = new LinkedHashMap<>();
		if (in == null) {
			return out;
		}
		Element root;
		try {
			SAXBuilder builder = new SAXBuilder();
			builder.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			Document doc = builder.build(in);
			root = doc.getRootElement();
			if (!container.equals(root.getName())) {
				List<Element> found = XPathFactory.instance()
						.compile("//" + container, new ElementFilter(container)).evaluate(doc);
				if (found.isEmpty()) {
					LOGGER.warn("No {} element in {}", container, file);
					return out;
				}
				root = found.get(0);
			}
		} catch (JDOMException | IOException e) {
			LOGGER.warn("Failed to parse {}: {}", file, e.getMessage());
			return out;
		}
		for (Element element : root.getChildren(child)) {
			String name = element.getAttributeValue(AssertionGroupingXml.ATTR_NAME);
			if (name == null || name.isBlank()) {
				continue;
			}
			Map<String, String> attributes = new LinkedHashMap<>();
			element.getAttributes().forEach(a -> attributes.put(a.getName(), a.getValue()));
			if (out.put(name, canonical(attributes, allowed)) != null) {
				throw new IllegalStateException(file + " declares " + child + " " + name
						+ " twice. Which definition applies is not something to guess.");
			}
		}
		return out;
	}

	/** Known, non-blank attributes only, in a fixed order. */
	private static Map<String, String> canonical(Map<String, String> attributes, Set<String> allowed) {
		Map<String, String> out = new TreeMap<>();
		attributes.forEach((key, value) -> {
			if (allowed.contains(key) && value != null && !value.isBlank()) {
				out.put(key, value);
			}
		});
		return out;
	}

	private static Map<String, Map<String, String>> freeze(Map<String, Map<String, String>> in) {
		Map<String, Map<String, String>> out = new LinkedHashMap<>();
		in.forEach((name, attributes) -> out.put(name, Collections.unmodifiableMap(new TreeMap<>(attributes))));
		return Collections.unmodifiableMap(out);
	}

	/** {@code group name -> rule attributes}, in declaration order. */
	public Map<String, Map<String, String>> groups() {
		return groups;
	}

	/** {@code policy name -> attributes}, in declaration order. */
	public Map<String, Map<String, String>> policies() {
		return policies;
	}

	public boolean isEmpty() {
		return groups.isEmpty() && policies.isEmpty();
	}

	/** The policy names a group's rule refers to, in the order it names them. */
	public static Set<String> policiesReferencedBy(Map<String, String> group) {
		Set<String> out = new LinkedHashSet<>();
		for (String attribute : POLICY_REFERENCES) {
			String csv = group.get(attribute);
			if (csv == null) {
				continue;
			}
			for (String token : csv.split(",")) {
				if (!token.isBlank()) {
					out.add(token.trim());
				}
			}
		}
		return out;
	}

	@Override
	public boolean equals(Object other) {
		return other instanceof AssertionGroupingRules that
				&& groups.equals(that.groups) && policies.equals(that.policies);
	}

	@Override
	public int hashCode() {
		return groups.hashCode() * 31 + policies.hashCode();
	}

	@Override
	public String toString() {
		return "groups " + groups + ", policies " + policies;
	}
}
