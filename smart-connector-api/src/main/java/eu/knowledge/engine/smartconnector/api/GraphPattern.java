package eu.knowledge.engine.smartconnector.api;

import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.jena.graph.Node_Variable;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.Syntax;
import org.apache.jena.shared.PrefixMapping;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.graph.PrefixMappingZero;
import org.apache.jena.sparql.lang.arq.javacc.ParseException;
import org.apache.jena.sparql.syntax.Element;
import org.apache.jena.sparql.syntax.ElementGroup;
import org.apache.jena.sparql.syntax.ElementPathBlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import eu.knowledge.engine.smartconnector.util.GraphPatternSerialization;

/**
 * A {@link GraphPattern} expresses a 'shape' of knowledge. We use Basic Graph
 * Pattern syntax from <a href="https://www.w3.org/TR/sparql11-query/">SPARQL
 * 1.1</a> to represent this knowledge.
 *
 * It is a conjunction of triple patterns, where each triple pattern consists of
 * a {@code subject}, {@code predicate} and {@code object}. Each of these can be
 * either a variable or a SPARQL literal/iri.
 */
public class GraphPattern {

	private static final Logger LOG = LoggerFactory.getLogger(GraphPattern.class);

	private final ElementPathBlock epb;

	/**
	 * According to Basic Graph Pattern syntax in SPARQL 1.1
	 * {@linkplain https://www.w3.org/TR/sparql11-query/}
	 */
	private final String pattern;

	/**
	 *
	 * @param aPrefixMapping       A prefix mapping with prefixes that are allowed
	 *                             to be used in the pattern.
	 * @param somePatternFragments Strings that, when concatenated, contain a SPARQL
	 *                             1.1 Basic Graph Pattern
	 *                             {@linkplain https://www.w3.org/TR/sparql11-query/}.
	 *                             It encodes a particular type of knowledge about
	 *                             which the {@link KnowledgeBase} wants to
	 *                             communicate with other {@link KnowledgeBase}.
	 *                             Cannot be null.
	 * @throws ParseException
	 */
	public GraphPattern(PrefixMapping aPrefixMapping, String... somePatternFragments) throws IllegalArgumentException {
		String patternWithPrefixes = String.join("", somePatternFragments);

		// Parsing is expensive and the same patterns are created over and over again
		// (e.g. for every metadata update), so we cache the results.
		String canonicalKey = aPrefixMapping.getNsPrefixMap() + "\u0000" + patternWithPrefixes;
		String canonical = CANONICAL_PATTERNS.get(canonicalKey);
		if (canonical == null) {
			// First we parse the graph pattern with the given prefixes.
			ElementPathBlock epb;
			try {
				epb = parseGraphPattern(aPrefixMapping, patternWithPrefixes);
			} catch (ParseException e) {
				throw new IllegalArgumentException(String.format("Invalid graph pattern: %s", patternWithPrefixes), e);
			}

			// From this, we serialize it to a canonical pattern with full IRIs.
			canonical = GraphPatternSerialization.serialize(epb);
			putBounded(CANONICAL_PATTERNS, canonicalKey, canonical);
		}
		this.pattern = canonical;

		// Then we parse it from the canonical pattern to an ElementPathBlock again
		// (we cache this object, which is only read and never modified).
		ElementPathBlock cached = PARSED_PATTERNS.get(this.pattern);
		if (cached == null) {
			try {
				cached = parseGraphPattern(new PrefixMappingZero(), this.pattern);
			} catch (ParseException e) {
				throw new IllegalArgumentException(String.format("Invalid graph pattern: %s", this.pattern), e);
			}
			putBounded(PARSED_PATTERNS, this.pattern, cached);
		}
		this.epb = cached;
	}

	private static final int MAX_CACHE_SIZE = 10000;
	private static final Map<String, String> CANONICAL_PATTERNS = new ConcurrentHashMap<>();
	private static final Map<String, ElementPathBlock> PARSED_PATTERNS = new ConcurrentHashMap<>();

	private static <V> void putBounded(Map<String, V> aCache, String aKey, V aValue) {
		if (aCache.size() >= MAX_CACHE_SIZE)
			aCache.clear();
		aCache.put(aKey, aValue);
	}

	/**
	 * Create a {@link GraphPattern}.
	 *
	 * @param somePatternFragments Strings that, when concatenated, contain a SPARQL
	 *                             1.1 Basic Graph Pattern
	 *                             {@linkplain https://www.w3.org/TR/sparql11-query/}.
	 *                             It encodes a particular type of knowledge about
	 *                             which the {@link KnowledgeBase} wants to
	 *                             communicate with other {@link KnowledgeBase}.
	 *                             Cannot be null.
	 * @throws ParseException
	 */
	public GraphPattern(String... somePatternFragments) {
		this(new PrefixMappingZero(), somePatternFragments);
	}

	/**
	 * @return A string that contains a SPARQL 1.1 Basic Graph Pattern
	 *         {@linkplain https://www.w3.org/TR/sparql11-query/}.
	 */
	public String getPattern() {
		return this.pattern;
	}

	/**
	 * @return A list of all the variable names (excluding the '?') occurring in
	 *         this {@link GraphPattern}.
	 */
	public Set<Var> getVariables() {
		var triples = this.getGraphPattern().getPattern().getList();
		return triples.stream()
				// Redirect the subjects, predicates and objects to a single stream of nodes.
				.flatMap(t -> Stream.of(t.getSubject(), t.getPredicate(), t.getObject()))
				// Map the nodes to variable names if they're variables, and otherwise `null`.
				.map(n -> {
					if (n instanceof Node_Variable) {
						return (Var.alloc(n.getName()));
					} else {
						return null;
					}
				})
				// Filter out the nulls.
				.filter(Objects::nonNull)
				// Collect them into a set.
				.collect(Collectors.toSet());
	}

	public ElementPathBlock getGraphPattern() {
		return this.epb;
	}

	private static ElementPathBlock parseGraphPattern(PrefixMapping prefixes, String pattern) throws ParseException {
		ElementGroup eg;
		String queryString = "SELECT * {" + pattern + "}";

		Query query = new Query();
		query.setPrefixMapping(prefixes);
		QueryFactory.parse(query, queryString, null, Syntax.defaultQuerySyntax);

		Element e = query.getQueryPattern();
		eg = (ElementGroup) e;
		Element last = eg.getLast();

		if (!(last instanceof ElementPathBlock)) {
			LOG.error("This knowledge '{}' should be parseable to a ElementPathBlock", pattern);
			throw new ParseException(
					"The knowledge should be parseable to a ARQ ElementPathBlock (i.e. a BasicGraphPattern in the SPARQL syntax specification)");
		}
		return (ElementPathBlock) eg.getLast();

	}

	@Override
	public String toString() {
		return "GraphPattern [" + (this.pattern != null ? "pattern=" + this.pattern : "") + "]";
	}

}
