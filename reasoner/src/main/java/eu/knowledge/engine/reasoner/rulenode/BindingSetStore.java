package eu.knowledge.engine.reasoner.rulenode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.jena.graph.Node;
import org.apache.jena.sparql.core.Var;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import eu.knowledge.engine.reasoner.BaseRule;
import eu.knowledge.engine.reasoner.BaseRule.CombiMatch;
import eu.knowledge.engine.reasoner.Match;
import eu.knowledge.engine.reasoner.api.TripleNode;
import eu.knowledge.engine.reasoner.api.TriplePattern;
import eu.knowledge.engine.reasoner.api.TripleVarBinding;
import eu.knowledge.engine.reasoner.api.TripleVarBindingSet;

/**
 * 
 * A class that manages the bindingsets of a RuleNode. Keeps track of which
 * neighbors contributed which binding sets and whether they changed.
 * 
 * @author nouwtb
 *
 */
public class BindingSetStore {

	private final Set<RuleNode> neighbors;
	private final Map<BaseRule, Map<Match, TripleVarBindingSet>> neighborBindingSet = new HashMap<>();

	private static final Logger LOG = LoggerFactory.getLogger(BindingSetStore.class);

	/**
	 * This combi matches set need to be initialized <strong>after</strong> the
	 * constructor has been called.
	 */
	private Set<CombiMatch> combiMatches = null;
	private final Set<TriplePattern> graphPattern;

	/**
	 * Keep a cache and see if it improves performance.
	 */
	private TripleVarBindingSet cache;

	public BindingSetStore(Set<TriplePattern> aGraphPattern, Set<RuleNode> someNeighbors) {
		this.graphPattern = aGraphPattern;
		this.neighbors = someNeighbors;
	}

	/**
	 * Register the given {@code aBindingSet} to this BindingSetStore as coming from
	 * neighbor {@code aNeighbor}
	 * 
	 * @param aNeighbor       the neighbor who brought this bindingset.
	 * @param someBindingSets the bindingset brought by this neighbor.
	 * @return whether adding this bindingset changed anything. I.e. this particular
	 *         neighbor did not yet give a bindingset or this bindingset is
	 *         different from the previous one.
	 */
	public boolean add(RuleNode aNeighbor, Map<Match, TripleVarBindingSet> someBindingSets) {
		assert someBindingSets != null;
		assert neighbors.contains(aNeighbor);

		Map<Match, TripleVarBindingSet> previousBindingSet = this.neighborBindingSet.put(aNeighbor.getRule(),
				someBindingSets);

		boolean changed = previousBindingSet == null || !previousBindingSet.equals(someBindingSets);

		if (changed)
			this.cache = null;

		return changed;
	}

	/**
	 * @return all binding sets (one per neighbor and match) that were contributed
	 *         to this store.
	 */
	public java.util.List<TripleVarBindingSet> getAllNeighborBindingSets() {
		return this.neighborBindingSet.values().stream().flatMap(m -> m.values().stream())
				.collect(Collectors.toList());
	}

	public boolean haveAllNeighborsContributed() {
		return this.neighborBindingSet.keySet()
				.containsAll(neighbors.stream().map(x -> x.getRule()).collect(Collectors.toSet()));
	}

	// TODO: It feels ugly to do this.
	public boolean haveAllNeighborsContributedExcept(Set<RuleNode> nodes) {
		var allNeighboursWithException = new HashSet<BaseRule>();
		allNeighboursWithException.addAll(neighbors.stream().map(x -> x.getRule()).collect(Collectors.toSet()));
		allNeighboursWithException.removeAll(nodes.stream().map(x -> x.getRule()).collect(Collectors.toSet()));
		return this.neighborBindingSet.keySet().containsAll(allNeighboursWithException);
	}

	/**
	 * Combine the given TripleVarBindingSets from neighbors to a single
	 * TripleVarBindingSet using the given combi matches. Because the combi matches
	 * are very specific to how they should be formed, using this information should
	 * speed up the binding set merging process considerably.
	 * 
	 * @param aGraphPattern    The graph pattern of the binding set that is created.
	 * @param someCombiMatches The CombiMatches of the node.
	 * @param someNeighborBS   The already translated binding sets from all
	 *                         neighbors of a node per match.
	 * @return A TripleVarBindingSet that consists of only valid (according to the
	 *         combimatches) bindings.
	 */
	private TripleVarBindingSet combineWithCombiMatches(Set<TriplePattern> aGraphPattern,
			Set<CombiMatch> someCombiMatches, Map<BaseRule, Map<Match, TripleVarBindingSet>> someNeighborBS) {
		var combinedTVBS = new TripleVarBindingSet(aGraphPattern);

		// Many combi matches share (parts of) the same binding sets. We cache the
		// partial results per sequence of binding sets, so those joins are only done
		// once, and skip combi matches as soon as a partial join is empty.
		Map<List<Integer>, TripleVarBindingSet> prefixCache = new HashMap<>();
		Map<TripleVarBindingSet, Integer> ids = new IdentityHashMap<>();
		Set<List<Integer>> completedCombinations = new HashSet<>();
		long[] cachedBindings = new long[1];

		AtomicLong i = new AtomicLong(0);
		int size = someCombiMatches.size();

		someCombiMatches.stream().forEach(cMatch -> {
			i.incrementAndGet();
			LOG.trace("Creating binding set for combi match of {} rules: {}/{}", cMatch.size(), i.get(), size);

			Set<TripleVarBindingSet> toCombine = Collections.newSetFromMap(new IdentityHashMap<>());

			for (Entry<BaseRule, Set<Match>> cEntry : cMatch.entrySet()) {
				BaseRule aNeighborRule = cEntry.getKey();
				Map<Match, TripleVarBindingSet> matchToBS = someNeighborBS.get(aNeighborRule);

				if (matchToBS != null) {
					for (Match cSingleMatch : cEntry.getValue()) {
						TripleVarBindingSet tvbs = matchToBS.get(cSingleMatch);

						if (tvbs != null)
							toCombine.add(tvbs);
					}
				}
			}

			if (toCombine.isEmpty())
				return;

			var cMatchTVBS = combineSmallestFirst(new ArrayList<>(toCombine), ids, prefixCache,
					completedCombinations, cachedBindings);

			// addAll instead of merge, because different combi matches do not need to be
			// combined.
			if (cMatchTVBS != null)
				combinedTVBS.addAll(cMatchTVBS.getBindings());
		});

		return combinedTVBS;

	}

	private static final long MAX_CACHED_BINDINGS = 2_000_000;

	/**
	 * Combines the given binding sets, always picking next the smallest binding set
	 * that shares a variable with the result so far (or else the smallest one), to
	 * keep intermediate results small. The order is deterministic, so combi matches
	 * that start with the same binding sets reuse the cached partial results.
	 * 
	 * @return the combined binding set or {@code null} when it is empty or when the
	 *         same combination was already combined before.
	 */
	private TripleVarBindingSet combineSmallestFirst(List<TripleVarBindingSet> someBindingSets,
			Map<TripleVarBindingSet, Integer> ids, Map<List<Integer>, TripleVarBindingSet> prefixCache,
			Set<List<Integer>> completedCombinations, long[] cachedBindings) {

		for (TripleVarBindingSet bs : someBindingSets) {
			if (bs.isEmpty())
				return null;
			ids.computeIfAbsent(bs, x -> ids.size());
		}

		var remaining = new ArrayList<>(someBindingSets);
		var key = new ArrayList<Integer>();
		TripleVarBindingSet result = null;
		Set<Var> resultVars = new HashSet<>();

		while (!remaining.isEmpty()) {
			TripleVarBindingSet best = null;
			boolean bestShares = false;
			for (TripleVarBindingSet candidate : remaining) {
				boolean shares = result == null || !Collections.disjoint(resultVars, getBoundVars(candidate));
				if (best == null || (shares && !bestShares)
						|| (shares == bestShares && isSmaller(candidate, best, ids))) {
					best = candidate;
					bestShares = shares;
				}
			}
			remaining.remove(best);
			key.add(ids.get(best));

			if (result == null) {
				result = best;
			} else {
				var cached = prefixCache.get(key);
				if (cached == null) {
					cached = result.combine(best);
					if (cachedBindings[0] < MAX_CACHED_BINDINGS) {
						prefixCache.put(new ArrayList<>(key), cached);
						cachedBindings[0] += cached.getBindings().size();
					}
				}
				result = cached;
			}

			if (result.isEmpty())
				return null;
			resultVars.addAll(getBoundVars(best));
		}
		// different combi matches can consist of exactly the same binding sets, which
		// then give the same bindings that were already added to the result.
		if (!completedCombinations.add(key))
			return null;
		return result;
	}

	private static boolean isSmaller(TripleVarBindingSet a, TripleVarBindingSet b, Map<TripleVarBindingSet, Integer> ids) {
		int sizeA = a.getBindings().size();
		int sizeB = b.getBindings().size();
		return sizeA < sizeB || (sizeA == sizeB && ids.get(a) < ids.get(b));
	}

	/**
	 * @return the variables that are actually bound in the first binding of the
	 *         given set (the graph pattern of a binding set usually has many more
	 *         variables).
	 */
	private static Set<Var> getBoundVars(TripleVarBindingSet aBindingSet) {
		return aBindingSet.getBindings().iterator().next().getVars();
	}

	/**
	 * Sets the combi matches for this binding set store. Combi matches contain a
	 * combination of matches with neighboring rules that together form a single
	 * match for the rule node of which this bindingset store is parts.
	 * 
	 * @param someCombiMatches The combi matches for this store.
	 */
	public void setCombiMatches(Set<CombiMatch> someCombiMatches) {
		this.combiMatches = someCombiMatches;
	}

	/**
	 * @return the bindingset with the combined bindingset of all neighbors.
	 */
	public TripleVarBindingSet get() {

		if (this.cache != null) {
			return this.cache;
		}

		// unfortunately, due to the asymmetry introduced with combi matches (i.e. combi
		// matches are only available at the antecedent/consequent neighbours, but not
		// at the consequent/antecedent neighbors depending on backward/forward
		// reasoning) we use the older (slower) method when there are no combi matches.
		if (this.combiMatches != null)
			this.cache = this.combineWithCombiMatches(this.graphPattern, this.combiMatches, this.neighborBindingSet);
		else {
			LOG.trace("Ignoring combi matches for binding set construction in {}.", this.graphPattern);
			TripleVarBindingSet combinedBS = new TripleVarBindingSet(graphPattern);

			for (TripleVarBindingSet bs : this.neighborBindingSet.values().stream().map(x -> x.values())
					.flatMap(x -> x.stream()).collect(Collectors.toSet())) {
				combinedBS.addAll(bs.getBindings());
			}

			// NOTE: we merge the bindings with themselves here (when the bindings
			// 'leave' the store), but it may be better to do it when they enter the
			// store, or when they get translated/matched.
			this.cache = combinedBS;// .merge(combinedBS);
		}

		return this.cache;
	}

	@Override
	public String toString() {
		return "BindingSetStore [neighborBindingSet=" + neighborBindingSet + "]";
	}

	private String getName(BaseRule r) {
		if (r.getName().isEmpty()) {
			return r.toString();
		} else {
			return "<span title=\"" + r.toString() + "\">" + r.getName() + "</span>";
		}
	}

	/**
	 * Prints a Markdown table to the console. Each triple pattern in the relevant
	 * graph pattern of this rule is respresented by a row in the table, while each
	 * neighbor's bindingset represents a column within the table.
	 * 
	 * Use the following website to visualize the markdown table output:
	 * https://markdownlivepreview.com/
	 */
	public void printDebuggingTable() {
		StringBuilder table = new StringBuilder();

		List<BaseRule> allNeighbors = new ArrayList<>(
				neighbors.stream().map(x -> x.getRule()).collect(Collectors.toSet()));

		// header row
		int count = 0;
		table.append("| Graph Pattern |");
		count++;
		for (BaseRule neighbor : allNeighbors) {

			if (this.neighborBindingSet.containsKey(neighbor)) {
				for (int i = 0; i < combine(this.neighborBindingSet.get(neighbor)).getBindings().size(); i++) {
					table.append(this.getName(neighbor) + "-" + i).append(" | ");
					count++;
				}
			} else {
				table.append(this.getName(neighbor)).append(" | ");
				count++;
			}
		}

		table.append("\n");

		// separator row
		table.append("|");
		for (int i = 0; i < count; i++) {
			table.append("-------|");
		}
		table.append("\n");

		// content rows
		for (TriplePattern tp : this.graphPattern) {
			// triple pattern
			table.append(" | ").append("<span style=\"white-space: nowrap;\">").append(tp.toString()).append("</span>")
					.append(" | ");

			// bindings
			for (BaseRule neigh : allNeighbors) {

				// TODO: we lose bindings with the following combine, maybe just generate
				// multiple spans?
				TripleVarBindingSet tvbs = combine(this.neighborBindingSet.get(neigh));

				if (tvbs != null) {

					for (TripleVarBinding tvb : tvbs.getBindings()) {
						Set<TripleNode> nodes = tvb.getTripleNodes(tp);
						if (!nodes.isEmpty()) {

							Node subject = null;
							Node predicate = null;
							Node object = null;

							for (TripleNode tn : nodes) {
								if (tn.nodeIdx == 0) {
									subject = tvb.get(tn);
								} else if (tn.nodeIdx == 1)
									predicate = tvb.get(tn);
								else if (tn.nodeIdx == 2)
									object = tvb.get(tn);
							}

							table.append("<span style=\"white-space: nowrap;\">");
							table.append(
									subject != null ? formatNode(subject, true) : formatNode(tp.getSubject(), false))
									.append(" ");
							table.append(predicate != null ? formatNode(predicate, true)
									: formatNode(tp.getPredicate(), false)).append(" ");
							table.append(object != null ? formatNode(object, true) : formatNode(tp.getObject(), false))
									.append(" ");
							table.append("</span>");

						} else {
							table.append("");
						}
						table.append(" | ");
					}

				} else {
					table.append("|");
				}
			}
			table.append("\n");
		}
		System.out.println(table.toString());
	}

	private String formatNode(Node n, boolean includeFormatting) {

		String color;
		if (n.isVariable())
			color = "red";
		else
			color = "green";

		String before = "<span style=\"color:" + color + "\">";
		String after = "</span>";

		return includeFormatting | n.isVariable() ? before + TriplePattern.trunc(n) + after : TriplePattern.trunc(n);
	}

	private TripleVarBindingSet combine(Map<Match, TripleVarBindingSet> someBindingSets) {
		var resultBS = new TripleVarBindingSet(this.graphPattern);
		for (TripleVarBindingSet bs : someBindingSets.values()) {
			resultBS.addAll(bs.getBindings());
		}
		return resultBS;
	}
}
