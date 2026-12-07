package eu.knowledge.engine.reasoner.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.apache.jena.graph.Node;
import org.apache.jena.sparql.core.Var;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import eu.knowledge.engine.reasoner.Match;

public class TripleVarBindingSet {

	private static final int LARGE_BS_SIZE = 300000;
	private static final int PARALLEL_THRESHOLD = 5000;
	private Set<TriplePattern> graphPattern;
	private Set<TripleVarBinding> bindings;
	private Set<TripleNode> tripleVarsCache;
	private Set<Var> varsCache;

	private static final Logger LOG = LoggerFactory.getLogger(TripleVarBindingSet.class);

	public TripleVarBindingSet(Set<TriplePattern> aGraphPattern) {

		this(aGraphPattern, 16);
	}

	public TripleVarBindingSet(Set<TriplePattern> aGraphPattern, int initialCapacity) {

		this.graphPattern = aGraphPattern;
		bindings = ConcurrentHashMap.newKeySet(initialCapacity);
	}

	public TripleVarBindingSet(Set<TriplePattern> aGraphPattern, BindingSet aBindingSet) {

		this(aGraphPattern, aBindingSet.size());

		for (Binding b : aBindingSet) {
			this.add(new TripleVarBinding(this.graphPattern, b));
		}
	}

	public Set<TriplePattern> getGraphPattern() {
		return graphPattern;
	}

	public Set<TripleVarBinding> getBindings() {
		return bindings;
	}

	public BindingSet toBindingSet() {
		BindingSet bs = new BindingSet();
		for (TripleVarBinding tvb : this.bindings) {
			bs.add(tvb.toBinding());
		}
		return bs;
	}

	public void add(TripleVarBinding aTripleVarBinding) {
		// TODO check if the triple pattern in the triplevar is actually present in our
		// graph pattern.
		this.bindings.add(aTripleVarBinding);
	}

	public Set<TripleNode> getTripleVars() {
		if (tripleVarsCache == null) {
			tripleVarsCache = new HashSet<>();
			for (TriplePattern tp : graphPattern) {

				if (tp.getSubject().isVariable()) {
					tripleVarsCache.add(new TripleNode(tp, tp.getSubject(), 0));
				}
				if (tp.getPredicate().isVariable()) {
					tripleVarsCache.add(new TripleNode(tp, tp.getPredicate(), 1));
				}
				if (tp.getObject().isVariable()) {
					tripleVarsCache.add(new TripleNode(tp, tp.getObject(), 2));
				}
			}
		}
		return tripleVarsCache;
	}

	/**
	 * @return bindings in which not all variable instances are present.
	 */
	public TripleVarBindingSet getPartialBindingSet() {
		TripleVarBindingSet gbs = new TripleVarBindingSet(this.graphPattern);
		Set<TripleNode> vars = this.getTripleVars();
		int nrOfVars = vars.size();
		for (TripleVarBinding tvb : bindings) {
			if (tvb.keySet().size() < nrOfVars) {
				gbs.add(tvb);
			}
		}
		return gbs;
	}

	/**
	 * @return bindings in which all variable instances are present.
	 */
	public TripleVarBindingSet getFullBindingSet() {
		TripleVarBindingSet gbs = new TripleVarBindingSet(this.graphPattern);
		Set<TripleNode> vars = this.getTripleVars();
		int nrOfVars = vars.size();
		for (TripleVarBinding tvb : bindings) {
			if (tvb.keySet().size() == nrOfVars) {
				assert tvb.getTripleVars().equals(this.getTripleVars());
				gbs.add(tvb);
			}
		}
		return gbs;
	}

	@Override
	public int hashCode() {
		final int prime = 31;
		int result = 1;
		result = prime * result + ((bindings == null) ? 0 : bindings.hashCode());
		result = prime * result + ((graphPattern == null) ? 0 : graphPattern.hashCode());
		return result;
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj) {
			return true;
		}
		if (!(obj instanceof TripleVarBindingSet)) {
			return false;
		}
		TripleVarBindingSet other = (TripleVarBindingSet) obj;
		if (bindings == null) {
			if (other.bindings != null) {
				return false;
			}
		} else if (!bindings.equals(other.bindings)) {
			return false;
		}
		if (graphPattern == null) {
			if (other.graphPattern != null) {
				return false;
			}
		} else if (!graphPattern.equals(other.graphPattern)) {
			return false;
		}
		return true;
	}

	@Override
	public String toString() {
		return bindings.toString();
	}

	/**
	 * A merge between two bindingsets. Includes both the combination of bindings
	 * from the two input binding sets as well as those bindings separately.
	 * 
	 * @param aBindingSet
	 * @return a NEW (!) binding set with the merged binding sets.
	 * @apiNote Note that this method does not modify the original (this) binding
	 *          set.
	 */
	public TripleVarBindingSet merge(TripleVarBindingSet aBindingSet) {

		TripleVarBindingSet gbs = combine(aBindingSet);
		gbs.addAll(aBindingSet.getBindings());
		gbs.addAll(this.bindings);

		return gbs;
	}

	public Set<Var> getVariables() {
		if (this.varsCache == null) {
			this.varsCache = new HashSet<Var>();
			for (TriplePattern tp : this.graphPattern)
				this.varsCache.addAll(tp.getVariables());
		}
		return this.varsCache;
	}

	/**
	 * Special merge that only combines the current bindings with the given
	 * bindings. It only adds bindings that are a combination of two input bindings
	 * from the input binding sets and does not add the input bindings separately
	 * (see {@link #merge(TripleVarBindingSet)} for that).
	 * 
	 * @param aBindingSet
	 * @return a NEW (!) binding set with the merged binding sets.
	 * @apiNote Note that this method does not modify the original (this) binding
	 *          set.
	 */
	public TripleVarBindingSet combine(TripleVarBindingSet aBindingSet) {

		LOG.trace("Merging {} bindings with our {} bindings.", aBindingSet.getBindings().size(),
				this.getBindings().size());

		final int otherBindingSetSize = aBindingSet.getBindings().size();
		final long totalCount = (long) otherBindingSetSize * (long) this.getBindings().size();
		if (totalCount > LARGE_BS_SIZE)
			LOG.warn("Merging 2 large BindingSets ({} * {} = {}). This can take some time.",
					aBindingSet.getBindings().size(), this.getBindings().size(), totalCount);
		// do not pre-size on the cross product size, the join result is usually much
		// smaller.
		TripleVarBindingSet gbs = new TripleVarBindingSet(this.graphPattern);
		List<Var> joinVars = List.of();

		if (this.bindings.isEmpty()) {
			gbs.addAll(aBindingSet.getBindings());
		} else if (!aBindingSet.getBindings().isEmpty()) {

			// The graph pattern of a binding set often has many more variables than are
			// actually bound in its bindings, so look at the variables that really occur.
			Set<Var> boundInAllThis = new HashSet<>();
			Set<Var> boundInSomeThis = new HashSet<>();
			boundVars(this.bindings, boundInAllThis, boundInSomeThis);
			Set<Var> boundInAllOther = new HashSet<>();
			Set<Var> boundInSomeOther = new HashSet<>();
			boundVars(aBindingSet.getBindings(), boundInAllOther, boundInSomeOther);

			// variables that must be checked for conflicts
			final Set<Var> overlappingVars = new HashSet<>(boundInSomeThis);
			overlappingVars.retainAll(boundInSomeOther);

			// variables that are bound in all bindings of both sides, so we can hash on them.
			boundInAllThis.retainAll(boundInAllOther);
			joinVars = new ArrayList<>(boundInAllThis);
			final List<Var> keyVars = joinVars;

			final Map<List<Object>, List<TripleVarBinding>> index = new HashMap<>();
			for (TripleVarBinding otherB : aBindingSet.getBindings())
				index.computeIfAbsent(joinKey(otherB, keyVars), k -> new ArrayList<>()).add(otherB);

			// hash join: only combine bindings that agree on the join variables. Without
			// join variables the key is the empty list and this becomes the cartesian
			// product.
			Stream<TripleVarBinding> thisStream = this.bindings.stream();
			if (this.bindings.size() > PARALLEL_THRESHOLD)
				thisStream = thisStream.parallel();
			thisStream.forEach(tvb1 -> {
				List<TripleVarBinding> candidates = index.get(joinKey(tvb1, keyVars));
				if (candidates != null)
					for (TripleVarBinding otherB : candidates)
						addIfCompatible(gbs, tvb1, otherB, overlappingVars);
			});
		}

		if (totalCount > LARGE_BS_SIZE)
			LOG.warn("Merged large BindingSets on {} into {} bindings.", joinVars, gbs.getBindings().size());

		return gbs;
	}

	private static void boundVars(Set<TripleVarBinding> someBindings, Set<Var> inAll, Set<Var> inSome) {
		boolean first = true;
		for (TripleVarBinding b : someBindings) {
			Set<Var> vars = b.getVars();
			inSome.addAll(vars);
			if (first) {
				inAll.addAll(vars);
				first = false;
			} else {
				inAll.retainAll(vars);
			}
		}
	}

	private static void addIfCompatible(TripleVarBindingSet aResult, TripleVarBinding b1, TripleVarBinding b2,
			Set<Var> overlappingVars) {
		if (!b1.isConflicting2(b2, overlappingVars))
			aResult.add(b1.merge(b2));
	}

	/**
	 * @return the values of the given variables in a form that is equal for values
	 *         that are {@link Node#sameValueAs(Node)}. The binding must contain all
	 *         the given variables.
	 */
	private static List<Object> joinKey(TripleVarBinding aBinding, List<Var> someVars) {
		List<Object> key = new ArrayList<>(someVars.size());
		for (Var v : someVars) {
			key.add(hashableValue(aBinding.getVarValue(v)));
		}
		return key;
	}

	private static Object hashableValue(Node aNode) {
		if (!aNode.isLiteral())
			return aNode;
		try {
			Object value = aNode.getLiteralValue();
			if (value instanceof Number)
				return ((Number) value).doubleValue();
			if (value instanceof String)
				return value;
		} catch (RuntimeException e) {
			// ill-formed literal, use the catch-all key below.
		}
		// value equality of other datatypes is not reflected by their lexical form, so
		// they share a single bucket and are compared with sameValueAs afterwards.
		return Boolean.TRUE;
	}

	public boolean isEmpty() {

		return this.bindings.isEmpty();

	}

	/**
	 * Translate this bindingset using the given matches. The variable names will be
	 * changed and variables not relevant in the match will be removed.
	 * 
	 * The format of the mapping is expected to be translate <from triple pattern>,
	 * <to triple pattern>.
	 * 
	 * It also filters bindings that are incompatible with the match.
	 * 
	 * The resulting TripleVarBindingSets are stored per match to allow follow-up
	 * computation to be more efficient.
	 * 
	 * @param someMatches The matches to use for this translation.
	 * @return A mapping from each match to a triplevarbindingset.
	 */
	public Map<Match, TripleVarBindingSet> translate(Set<TriplePattern> aGraphPattern, Set<Match> someMatches) {
		LOG.trace("Translating binding set with '{}' bindings and '{}' matches.", this.bindings.size(),
				someMatches.size());

		long start = System.currentTimeMillis();
		Map<Match, TripleVarBindingSet> bsPerMatch = new HashMap<>();
		TripleVarBinding toB;
		for (TripleVarBinding fromB : this.bindings) {
			for (Match aMatch : someMatches) {

				TripleVarBindingSet matchBS = bsPerMatch.get(aMatch);
				if (matchBS == null) {
					matchBS = new TripleVarBindingSet(aGraphPattern);
					bsPerMatch.put(aMatch, matchBS);
				}

				boolean skip = false;
				toB = new TripleVarBinding();
				for (Map.Entry<TriplePattern, TriplePattern> keyValue : aMatch.getMatchingPatterns().entrySet()) {
					TriplePattern fromTriple = keyValue.getKey();
					TriplePattern toTriple = keyValue.getValue();
					Map<TripleNode, TripleNode> mapping = fromTriple.findMatches(toTriple);
					for (Map.Entry<TripleNode, TripleNode> singleMap : mapping.entrySet()) {
						TripleNode toTNode = singleMap.getValue();
						TripleNode fromTNode = singleMap.getKey();

						// first consider all possible combinations of concrete and variable nodes.
						// note that there are slight variations in how we want to translate filter
						// and result bindingsets
						if (fromTNode.node instanceof Var && toTNode.node instanceof Var) {
							var fromTVar = new TripleNode(fromTriple, (Var) fromTNode.node, fromTNode.nodeIdx);
							var toTVar = new TripleNode(toTriple, (Var) toTNode.node, toTNode.nodeIdx);
							var toBVarValue = toB.getVarValue((Var) toTVar.node);
							if (fromB.containsKey(fromTVar) && !toB.containsKey(toTVar)
									&& (toBVarValue == null || toBVarValue.sameValueAs(fromB.get(fromTVar)))) {
								toB.put(toTVar, fromB.get(fromTVar));
							} else if (fromB.containsKey(fromTVar) && toB.containsVar((Var) toTVar.node)
									&& !fromB.get(fromTVar).sameValueAs(toBVarValue)) {
								skip = true; // conflict, so skip
							}
						} else if (fromTNode.node instanceof Var && toTNode.node.isConcrete()) {
							var fromTVar = new TripleNode(fromTriple, (Var) fromTNode.node, fromTNode.nodeIdx);
							if (fromB.containsKey(fromTVar) && !fromB.get(fromTVar).sameValueAs(toTNode.node)) {
								skip = true; // conflict, so skip
							}
						} else if (fromTNode.node.isConcrete() && toTNode.node instanceof Var) {
							var toTVar = new TripleNode(toTriple, (Var) toTNode.node, toTNode.nodeIdx);
							if (toB.containsVar((Var) toTVar.node)
									&& !toB.getVarValue((Var) toTVar.node).sameValueAs(fromTNode.node)) {
								skip = true;
							} else
								toB.put(toTVar, fromTNode.node);
						}
					}
				}
				if (!skip)
					matchBS.add(toB);
			}
		}

		LOG.trace("Translated binding set with '{}' bindings and '{}' matches in '{}ms'.", this.bindings.size(),
				someMatches.size(), System.currentTimeMillis() - start);
		return bsPerMatch;

	}

	public void addAll(Set<TripleVarBinding> permutatedTVBs) {
		this.bindings.addAll(permutatedTVBs);
	}

	/**
	 * Only keep those bindings in {@code this} bindingset that are compatible with
	 * the bindings in the given {@code bindingSet}.
	 * 
	 * @param bindingSet
	 * @return A new binding set that only contains the compatible bindings.
	 */
	public TripleVarBindingSet keepCompatible(TripleVarBindingSet bindingSet) {

		TripleVarBindingSet newBS = new TripleVarBindingSet(this.getGraphPattern());

		for (TripleVarBinding b : this.getBindings()) {

			if (!bindingSet.isEmpty()) {
				for (TripleVarBinding b2 : bindingSet.getBindings()) {

					if (!b2.isEmpty()) {

						if (!b.isConflicting(b2)) {
							newBS.add(b);
						}
					} else {
						newBS.add(b);
					}
				}
			} else {
				newBS.add(b);
			}
		}

		return newBS;
	}

	/**
	 * Prints the debugging table of this triple Var binding set
	 */
	public void printDebuggingTable() {
		StringBuilder table = new StringBuilder();

		// header row
		int count = 0;
		table.append("| Graph Pattern |");
		count++;

		List<TripleVarBinding> tvbindings = new ArrayList<>(this.getBindings());

		for (int i = 0; i < tvbindings.size(); i++) {
			table.append("Binding-" + i).append(" | ");
			count++;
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
			table.append(" | ").append(tp.toString()).append(" | ");

			// bindings

			for (TripleVarBinding tvb : tvbindings) {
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

					table.append(subject != null ? subject : formatNode(tp.getSubject())).append(" ");
					table.append(predicate != null ? predicate : formatNode(tp.getPredicate())).append(" ");
					table.append(object != null ? object : formatNode(tp.getObject())).append(" ");

				} else {
					table.append("");
				}

				table.append(" | ");
			}

			table.append("\n");
		}
		LOG.info("{}", table.toString());
	}

	private String formatNode(Node n) {

		String before = "<span style=\"color:red\">";
		String after = "</span>";

		return n.isVariable() ? before + TriplePattern.trunc(n) + after : TriplePattern.trunc(n);
	}
}
