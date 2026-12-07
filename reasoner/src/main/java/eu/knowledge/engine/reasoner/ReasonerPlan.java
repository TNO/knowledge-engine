package eu.knowledge.engine.reasoner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

import org.apache.jena.sparql.core.Var;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import eu.knowledge.engine.reasoner.BaseRule.CombiMatch;
import eu.knowledge.engine.reasoner.BaseRule.MatchFlag;
import eu.knowledge.engine.reasoner.api.Binding;
import eu.knowledge.engine.reasoner.api.BindingSet;
import eu.knowledge.engine.reasoner.api.TriplePattern;
import eu.knowledge.engine.reasoner.api.TripleVarBindingSet;
import eu.knowledge.engine.reasoner.rulenode.ActiveAntRuleNode;
import eu.knowledge.engine.reasoner.rulenode.ActiveConsRuleNode;
import eu.knowledge.engine.reasoner.rulenode.FullRuleNode;
import eu.knowledge.engine.reasoner.rulenode.PassiveAntRuleNode;
import eu.knowledge.engine.reasoner.rulenode.PassiveConsRuleNode;
import eu.knowledge.engine.reasoner.rulenode.RuleNode;
import eu.knowledge.engine.reasoner.rulestore.RuleStore;

/**
 * Decision: BindingSets relating to the start node are handled via the
 * {@link #getResults()} and {@link #execute(BindingSet)} methods. Non-startnode
 * binding sets should be retrieved by the caller. See
 * {@link ForwardTest#test()} for an example.
 * 
 */
public class ReasonerPlan {

	private static final Logger LOG = LoggerFactory.getLogger(ReasonerPlan.class);
	private final RuleStore store;
	private final ProactiveRule start;
	private final Map<BaseRule, RuleNode> ruleToRuleNode;
	private boolean done;
	private EnumSet<MatchFlag> matchConfig = EnumSet.noneOf(MatchFlag.class);
	private boolean useTaskBoard = true;

	// state for bind-join style execution, see initBindJoin.
	private boolean bindJoinInitialized = false;
	private boolean bindJoinActive = false;
	private Map<TriplePattern, Integer> bindJoinLevels;
	private int bindJoinStage = 0;
	private int bindJoinMaxLevel = 0;
	private BindingSet bindJoinFilter;
	private final Map<RuleNode, Map<Match, TripleVarBindingSet>> bindJoinDelivered = new HashMap<>();

	/**
	 * @see ReasonerPlan#ReasonerPlan(RuleStore, ProactiveRule, EnumSet)
	 */
	public ReasonerPlan(RuleStore aStore, ProactiveRule aStartRule) {
		this.store = aStore;
		this.start = aStartRule;
		this.ruleToRuleNode = new HashMap<>();
		createOrGetRuleNode(this.start);
	}

	/**
	 * Create a new reasoner plan with the given {@link RuleStore},
	 * {@link ProactiveRule} and {@link MatchFlag}s.
	 * 
	 * @param aStore     The store into which all the rules are available to use for
	 *                   the plan.
	 * @param aStartRule The Proactive rule (should be available in {@code aStore})
	 *                   to start the plan with.
	 * @param aConfig    The configuration to use for creating the plan.
	 */
	public ReasonerPlan(RuleStore aStore, ProactiveRule aStartRule, EnumSet<MatchFlag> aConfig) {
		this.store = aStore;
		this.start = aStartRule;
		this.ruleToRuleNode = new HashMap<>();
		this.matchConfig = aConfig;
		createOrGetRuleNode(this.start);
	}

	/**
	 * Creates (or gets) a {@link RuleNode} for the given {@link BaseRule}. It
	 * recursively creates {@link RuleNode}'s for any neighbors encountered.
	 * 
	 * @param aRule The {@link BaseRule} for which to create (or get) the
	 *              {@link RuleNode}.
	 * @return The {@link RuleNode} belonging with the given {@link BaseRule}
	 */
	private RuleNode createOrGetRuleNode(BaseRule aRule) {

		final RuleNode currentRuleNode;
		if (this.ruleToRuleNode.containsKey(aRule))
			return this.ruleToRuleNode.get(aRule);
		else {
			currentRuleNode = this.newNode(aRule);
		}

		// build the reasoner node graph
		this.ruleToRuleNode.put(aRule, currentRuleNode);

		LOG.trace("Creating RuleNode for: {}", aRule);

		if (isBackward()) {
			// we are only interested in antecedent neighbors.
			this.store.getAntecedentNeighbors(aRule, this.matchConfig).forEach((rule, matches) -> {
				if (!(rule instanceof ProactiveRule)) {
					assert currentRuleNode instanceof AntSide;
					var newNode = createOrGetRuleNode(rule);
					assert newNode instanceof ConsSide;
					((AntSide) currentRuleNode).addAntecedentNeighbour(newNode, matches);

					var inverseMatches = Match.invertAll(matches);
					((ConsSide) newNode).addConsequentNeighbour(currentRuleNode, inverseMatches);
				} else {
					LOG.trace("Skipped proactive rule1: {}", rule);
				}
			});

			// store the combi matches when there are any antecedents.
			if (!currentRuleNode.getRule().getAntecedent().isEmpty())
				((AntSide) currentRuleNode)
						.setAntecedentCombiMatches(this.store.getAntecedentCombiMatches(currentRuleNode.getRule()));
		} else {
			// interested in both consequent and antecedent neighbors

			EnumSet<MatchFlag> modMatchConfig = EnumSet.copyOf(this.matchConfig);
			modMatchConfig.add(MatchFlag.SINGLE_RULE);

			Map<BaseRule, Set<Match>> consequentNeighbors = this.store.getConsequentNeighbors(aRule, this.matchConfig);

			consequentNeighbors.forEach((rule, matches) -> {
				if (!(rule instanceof ProactiveRule)) {
					assert currentRuleNode instanceof ConsSide;
					var newNode = createOrGetRuleNode(rule);
					((ConsSide) currentRuleNode).addConsequentNeighbour(newNode, matches);

					Set<CombiMatch> antCombiMatches = filterAndInvertCombiMatches(rule, aRule,
							this.store.getConsequentCombiMatches(currentRuleNode.getRule()));

					var existing = ((AntSide) newNode).getAntecedentCombiMatches();

					if (existing == null)
						((AntSide) newNode).setAntecedentCombiMatches(antCombiMatches);
					else
						existing.addAll(antCombiMatches);

					var inverseMatches = Match.invertAll(matches);
					((AntSide) newNode).addAntecedentNeighbour(currentRuleNode, inverseMatches);
				} else {
					LOG.trace("Skipped proactive rule2: {}", rule);
				}
			});

			// store the combi matches when there are any consequents.
			if (!currentRuleNode.getRule().getConsequent().isEmpty()) {
				Set<CombiMatch> existing = ((ConsSide) currentRuleNode).getConsequentCombiMatches();
				Set<CombiMatch> consequentCombiMatches = this.store
						.getConsequentCombiMatches(currentRuleNode.getRule());

				if (existing == null) {
					((ConsSide) currentRuleNode).setConsequentCombiMatches(consequentCombiMatches);
				} else
					existing.addAll(consequentCombiMatches);
			}
			// antecedent neighbors to propagate bindings further via backward chaining

			// determine whether our parent matches us partially
			boolean ourAntecedentFullyMatchesAllParentConsequents = false;

			boolean allMatch = true;
			int count = 0;
			Map<BaseRule, Set<Match>> antecedentNeighbors = this.store.getAntecedentNeighbors(aRule, this.matchConfig);
			for (BaseRule neighborRule : antecedentNeighbors.keySet()) {
				if (this.isAncestorOfStartNode(neighborRule)) {
					allMatch &= antecedentFullyMatchesConsequent(aRule, neighborRule,
							antecedentNeighbors.get(neighborRule));
					count++;
				}
			}

			if (count > 0 && allMatch)
				ourAntecedentFullyMatchesAllParentConsequents = true;

			if (!ourAntecedentFullyMatchesAllParentConsequents) {
				antecedentNeighbors.forEach((rule, matches) -> {
					assert currentRuleNode instanceof AntSide;
					var newNode = createOrGetRuleNode(rule);
					assert newNode instanceof ConsSide;
					((AntSide) currentRuleNode).addAntecedentNeighbour(newNode, matches);

					var inverseMatches = Match.invertAll(matches);
					((ConsSide) newNode).addConsequentNeighbour(currentRuleNode, inverseMatches);
				});

				if (!currentRuleNode.getRule().getAntecedent().isEmpty()) {
					var existing = ((AntSide) currentRuleNode).getAntecedentCombiMatches();
					Set<CombiMatch> antecedentCombiMatches = this.store
							.getAntecedentCombiMatches(currentRuleNode.getRule());
					if (existing == null) {
						((AntSide) currentRuleNode).setAntecedentCombiMatches(antecedentCombiMatches);
					} else
						existing.addAll(antecedentCombiMatches);
				}
			}
		}

		return currentRuleNode;
	}

	/**
	 * Checks if the given rule is an ancestor of the Proactive start node of this
	 * reasoner plan. With ancestor we mean whether starting from the proactive node
	 * we can reach the given node following arrows in the same direction.
	 * 
	 * @param aRule The rule to check.
	 * @return Whether the given rule is an ancestor.
	 */
	private boolean isAncestorOfStartNode(BaseRule aRule) {
		return isAncestorOfStartNode(aRule, new ArrayList<BaseRule>());
	}

	/**
	 * Check whether the given BaseRule is an ancestor of the start node of this
	 * reasoning plan.
	 * 
	 * @param aRule The rule to check whether it is an ancestor.
	 * @return {@code true} when {@code aRule} is an ancestor, {@code false}
	 *         otherwise.
	 */
	private boolean isAncestorOfStartNode(BaseRule aRule, List<BaseRule> visited) {

		if (visited.contains(aRule))
			return false;

		visited.add(aRule);

		boolean isAncestor = false;

		if (this.getStartNode().getRule().equals(aRule)) {
			isAncestor = true;
		} else {
			Map<BaseRule, Set<Match>> antecedentNeighbors = this.store.getAntecedentNeighbors(aRule);

			for (BaseRule antecedentNeighbor : antecedentNeighbors.keySet()) {
				isAncestor |= isAncestorOfStartNode(antecedentNeighbor, visited);
			}
		}
		return isAncestor;
	}

	/**
	 * Filters and inverts the given set of combi matches that connect the given
	 * {@code antRule} and {@code consRule}.
	 * 
	 * @param antRule                The antecedent rule for which the given combi
	 *                               matches were created.
	 * @param consRule               The consequent rule for which the given combi
	 *                               matches are being inversed.
	 * @param consequentCombiMatches The combi matches to filter and invert.
	 * @return Only those combimatches that contain antRule and contain the same
	 *         triple patterns as the antecedent of antRule.
	 */
	private Set<CombiMatch> filterAndInvertCombiMatches(BaseRule antRule, BaseRule consRule,
			Set<CombiMatch> consequentCombiMatches) {

		Set<CombiMatch> filteredAndInvertedCombiMatches = new HashSet<CombiMatch>();

		CombiMatch newCm;
		for (CombiMatch cm : consequentCombiMatches) {
			if (cm.containsKey(antRule)) {
				newCm = new CombiMatch();
				Set<Match> matches = cm.get(antRule);
				Set<Match> newMatches = new HashSet<Match>();
				for (Match m : matches) {

					if (m.getMatchingPatterns().size() > 0
							&& m.getMatchingPatterns().size() == antRule.getAntecedent().size()) {
						newMatches.add(m.inverse());
					}
				}
				if (!newMatches.isEmpty()) {
					newCm.put(consRule, newMatches);
					filteredAndInvertedCombiMatches.add(newCm);
				}
			}
		}

		return filteredAndInvertedCombiMatches;
	}

	/**
	 * Enable (default) or disable the {@link TaskBoard}. When it is disabled, all
	 * tasks will be executed as they occur in the algorithm, and an EMPTY task
	 * board is returned in {@link #execute}, which means that a single call to
	 * {@link #execute} suffices to terminate the algorithm. When it is enabled (the
	 * default), deferrable tasks will be put on the {@link TaskBoard}, and the
	 * caller of {@link #execute} is responsible to complete them at their leisure
	 * before calling {@link #execute} again.
	 * 
	 * @param aUseTaskBoard
	 */
	public void setUseTaskBoard(boolean aUseTaskBoard) {
		this.useTaskBoard = aUseTaskBoard;
	}

	public RuleNode getStartNode() {
		return this.ruleToRuleNode.get(this.start);
	}

	public RuleNode getRuleNodeForRule(BaseRule rule) {
		return this.ruleToRuleNode.get(rule);
	}

	public TaskBoard execute(BindingSet bindingSet) {

		if (bindingSet.isEmpty())
			bindingSet.add(new Binding());

		RuleNode startNode = this.getStartNode();
		TaskBoard taskBoard = new TaskBoard();

		if (this.isBackward()) {
			assert startNode instanceof PassiveAntRuleNode;
			if (!this.bindJoinInitialized)
				this.initBindJoin(bindingSet);
			// once the bind join narrowed the filter, we keep using that one
			((PassiveAntRuleNode) startNode)
					.setFilterBindingSetOutput(this.bindJoinActive && this.bindJoinStage > 0 ? this.bindJoinFilter : bindingSet);
		} else {
			assert startNode instanceof PassiveConsRuleNode;
			((PassiveConsRuleNode) startNode).setResultBindingOutput(bindingSet);
		}

		Deque<RuleNode> stack = new ArrayDeque<>();
		Set<RuleNode> visited = new HashSet<>();
		Set<RuleNode> changed = new HashSet<>();

		for (;;) {
		do {
			stack.clear();
			visited.clear();
			changed.clear();

			stack.push(startNode);

			while (!stack.isEmpty()) {
				final RuleNode current = stack.pop();
				LOG.trace("Processing {}", current);

				current.getAllNeighbours().stream().filter(n -> !stack.contains(n)).filter(n -> !visited.contains(n))
						.filter(n -> !n.equals(current)).forEach(n -> stack.push(n));

				if (current.readyForTransformFilter()) {
					current.transformFilterBS();
				}

				// Ready, and current version of input has not been scheduled on taskboard? ->
				// Add to taskboard otherwise -> Do not add to taskboard
				if (current.readyForApplyRule() && !current.isResultBindingSetInputAlreadyScheduledOrDone()) {
					this.scheduleOrDoTask(current, taskBoard);
					current.setResultBindingSetInputAlreadyScheduledOrDone(true);
				}

				if (current.shouldPropagateFilterBindingSetOutput()) {
					TripleVarBindingSet toBeFilterPropagated = current.getFilterBindingSetOutput();
					assert current instanceof AntSide;
					((AntSide) current).getAntecedentNeighbours().forEach((n, matches) -> {
						Set<Match> selected = matches;
						if (this.bindJoinActive && current == startNode) {
							selected = matches.stream().filter(m -> this.bindJoinLevel(m) == this.bindJoinStage)
									.collect(Collectors.toSet());
							if (selected.isEmpty())
								return;
						}

						var translated = toBeFilterPropagated.translate(n.getRule().getConsequent(),
								Match.invertAll(selected));

						if (this.bindJoinActive && current == startNode) {
							translated = this.dropUnconstrainedBindings(translated);
							// keep what was delivered in earlier stages for this neighbour.
							var merged = new HashMap<>(this.bindJoinDelivered.getOrDefault(n, Map.of()));
							merged.putAll(translated);
							this.bindJoinDelivered.put(n, merged);
							translated = merged;
						}

						boolean itChanged = ((ConsSide) n).addFilterBindingSetInput(current, translated);
						if (itChanged) {
							changed.add(n);
							// with a narrower or different filter, the node should be applied again.
							if (this.bindJoinActive)
								n.setResultBindingSetInputAlreadyScheduledOrDone(false);
						}
					});
					current.setFilterBindingSetOutputPropagated();
				}

				if (current.shouldPropagateResultBindingSetOutput()) {
					TripleVarBindingSet toBeResultPropagated = current.getResultBindingSetOutput();
					assert current instanceof ConsSide;
					((ConsSide) current).getConsequentNeighbours().forEach((n, matches) -> {
						var translated = toBeResultPropagated.translate(n.getRule().getAntecedent(),
								Match.invertAll(matches));

						TripleVarBindingSet beforeBindingSet = n.getResultBindingSetInput();
						boolean itChanged = ((AntSide) n).addResultBindingSetInput(current, translated);
						TripleVarBindingSet afterBindingSet = n.getResultBindingSetInput();
						if (itChanged) {
							changed.add(n);

							// We should only set this to false if the actual binding set of the
							// BindngSetStore.get() method changes. Otherwise rules get applied multiple
							// times with the same binding set.
							if (!beforeBindingSet.equals(afterBindingSet))
								n.setResultBindingSetInputAlreadyScheduledOrDone(false);
						}
					});
					current.setResultBindingSetOutputPropagated();
				}

				visited.add(current);
			}
		} while (!changed.isEmpty());

			// nothing left to ask with the current filter: continue with the next stage.
			if (this.bindJoinActive && !taskBoard.hasTasks() && this.bindJoinStage < this.bindJoinMaxLevel) {
				this.bindJoinStage++;
				this.bindJoinFilter = this.createBindJoinFilter((PassiveAntRuleNode) startNode);
				((PassiveAntRuleNode) startNode).setFilterBindingSetOutput(this.bindJoinFilter);
				continue;
			}
			break;
		}

		LOG.trace("Finished reasoning round with {} tasks.", taskBoard.getNrOfTasks());
		
		this.done = !taskBoard.hasTasks();
		return taskBoard;
	}

	/**
	 * Bind-join style execution for backward plans. Instead of asking all
	 * neighbours of the start rule for everything at once, its triple patterns are
	 * ordered: those with a constant first, then those sharing a variable with an
	 * earlier one, etc. A neighbour only receives a filter for the triple patterns
	 * of the current stage, and from the second stage on, this filter holds the
	 * values found for the variables of the earlier stages. These values are
	 * necessary conditions for the final result, so the result is the same, but
	 * knowledge bases (and rules) only have to produce (and we only have to join)
	 * what could actually contribute to it. Everything below the neighbours (rules,
	 * knowledge bases) simply follows the filter that is passed to them.
	 */
	private void initBindJoin(BindingSet aBindingSet) {
		this.bindJoinInitialized = true;

		if (!Boolean.parseBoolean(System.getProperty("ke.reasoner.bindjoin", "false")) || !this.useTaskBoard)
			return;

		boolean noIncomingFilter = aBindingSet.isEmpty()
				|| (aBindingSet.size() == 1 && aBindingSet.iterator().next().isEmpty());
		RuleNode startNode = this.getStartNode();
		Set<TriplePattern> pattern = startNode.getRule().getAntecedent();
		if (!noIncomingFilter || pattern.size() < 2)
			return;

		Map<RuleNode, Set<Match>> neighbours = ((AntSide) startNode).getAntecedentNeighbours();

		// without FULLY_COVERED, results may stem from matches that skip a triple
		// pattern, so only continue if every triple pattern can be answered.
		if (!this.matchConfig.contains(MatchFlag.FULLY_COVERED)) {
			Set<TriplePattern> covered = new HashSet<>();
			neighbours.values().forEach(ms -> ms.forEach(m -> covered.addAll(m.getMatchingPatterns().values())));
			if (!covered.containsAll(pattern))
				return;
		}

		Map<TriplePattern, Integer> levels = new HashMap<>();
		for (TriplePattern tp : pattern)
			if (!tp.getSubject().isVariable() || !tp.getObject().isVariable())
				levels.put(tp, 0);
		if (levels.isEmpty())
			return;

		int level = 0;
		boolean added = true;
		while (added) {
			added = false;
			Set<Var> known = new HashSet<>();
			for (var e : levels.entrySet())
				if (e.getValue() == level)
					known.addAll(e.getKey().getVariables());
			for (TriplePattern tp : pattern)
				if (!levels.containsKey(tp) && !Collections.disjoint(tp.getVariables(), known)) {
					levels.put(tp, level + 1);
					added = true;
				}
			level++;
		}
		// a triple pattern is anchored when its subject or object is a constant.
		// triple patterns that are not connected to the rest are asked in the first stage.
		for (TriplePattern tp : pattern)
			levels.putIfAbsent(tp, 0);

		this.bindJoinMaxLevel = levels.values().stream().mapToInt(Integer::intValue).max().orElse(0);
		if (this.bindJoinMaxLevel == 0)
			return;

		this.bindJoinLevels = levels;
		this.bindJoinActive = true;
		LOG.trace("Bind join levels {}", levels);
	}

	/**
	 * @return the stage in which the given match of the start rule should be asked:
	 *         the lowest level of the triple patterns it matches.
	 */
	private int bindJoinLevel(Match aMatch) {
		return aMatch.getMatchingPatterns().values().stream().mapToInt(tp -> this.bindJoinLevels.getOrDefault(tp, 0))
				.min().orElse(0);
	}

	/**
	 * A filter binding that does not mention any variable of a match means
	 * 'anything', but a variable without known values is simply unconstrained. So,
	 * when there are other filter bindings, we drop the empty ones.
	 */
	private Map<Match, TripleVarBindingSet> dropUnconstrainedBindings(Map<Match, TripleVarBindingSet> someFilters) {
		Map<Match, TripleVarBindingSet> result = new HashMap<>();
		for (var e : someFilters.entrySet()) {
			TripleVarBindingSet bs = e.getValue();
			boolean hasEmpty = false, hasNonEmpty = false;
			for (var b : bs.getBindings()) {
				if (b.isEmpty())
					hasEmpty = true;
				else
					hasNonEmpty = true;
			}
			if (hasEmpty && hasNonEmpty) {
				TripleVarBindingSet filtered = new TripleVarBindingSet(bs.getGraphPattern());
				for (var b : bs.getBindings())
					if (!b.isEmpty())
						filtered.add(b);
				bs = filtered;
			}
			result.put(e.getKey(), bs);
		}
		return result;
	}

	/**
	 * Creates the filter for the current stage: the values found so far for the
	 * variables of the triple patterns from earlier stages. An empty binding set
	 * is returned when one of those triple patterns did not give any results and
	 * all matches need to cover the whole pattern, because then nothing can match.
	 */
	private BindingSet createBindJoinFilter(PassiveAntRuleNode aStartNode) {
		Map<TriplePattern, Map<Var, Set<org.apache.jena.graph.Node>>> values = new HashMap<>();
		for (TripleVarBindingSet tvbs : aStartNode.getAllResultBindingSets()) {
			for (var tvb : tvbs.getBindings()) {
				for (var tn : tvb.keySet()) {
					if (tn.node.isVariable() && this.bindJoinLevels.containsKey(tn.tp))
						values.computeIfAbsent(tn.tp, k -> new HashMap<>())
								.computeIfAbsent((Var) tn.node, k -> new HashSet<>()).add(tvb.get(tn));
				}
			}
		}

		Map<Var, Set<org.apache.jena.graph.Node>> domains = new HashMap<>();
		for (var e : this.bindJoinLevels.entrySet()) {
			if (e.getValue() >= this.bindJoinStage)
				continue;
			TriplePattern tp = e.getKey();
			for (Var v : tp.getVariables()) {
				Set<org.apache.jena.graph.Node> found = values.getOrDefault(tp, Map.of()).get(v);
				if (found == null || found.isEmpty()) {
					if (this.matchConfig.contains(MatchFlag.FULLY_COVERED))
						return new BindingSet();
					continue;
				}
				domains.merge(v, found, (a, b) -> {
					Set<org.apache.jena.graph.Node> intersection = new HashSet<>(a);
					intersection.retainAll(b);
					return intersection;
				});
			}
		}

		BindingSet filter = new BindingSet();
		for (var e : domains.entrySet()) {
			if (e.getValue().isEmpty())
				return new BindingSet();
			for (var value : e.getValue()) {
				Binding b = new Binding();
				b.put(e.getKey(), value);
				filter.add(b);
			}
		}
		LOG.trace("Bind join stage {} filter {} bindings, domains {}", this.bindJoinStage, filter.size(), domains.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue().size()).toList());
		return filter;
	}

	public boolean isDone() {
		return this.done;
	}

	public BindingSet getResults() {
		if (this.isBackward()) {
			if (this.isDone()) {
				return ((PassiveAntRuleNode) this.getStartNode()).getResultBindingSetInput().getFullBindingSet()
						.toBindingSet();
			} else {
				throw new RuntimeException("`execute` should be finished before getting results.");
			}
		} else {
			throw new RuntimeException("Results should only be read for backward reasoning plans");
		}
	}

	public RuleNode newNode(BaseRule rule) {
		// based on the rule properties, return the appropriate rulenode
		if (!rule.getAntecedent().isEmpty()) {
			if (!rule.getConsequent().isEmpty()) {
				return new FullRuleNode(rule);
			} else {
				// no consequent, yes antecedent
				if (rule.isProactive()) {
					return new PassiveAntRuleNode(rule);
				} else {
					return new ActiveAntRuleNode(rule);
				}
			}
		} else {
			assert !rule.getConsequent().isEmpty();
			// no antecedent, yes consequent
			if (rule.isProactive()) {
				return new PassiveConsRuleNode(rule);
			} else {
				return new ActiveConsRuleNode(rule);
			}
		}
	}

	public boolean isBackward() {
		return !this.start.getAntecedent().isEmpty() && this.start.getConsequent().isEmpty();
	}

	private void scheduleOrDoTask(RuleNode current, TaskBoard taskBoard) {
		if (this.useTaskBoard) {
			taskBoard.addTask(current);
		} else {
			try {
				current.applyRule().get();
			} catch (InterruptedException | ExecutionException e) {
				e.printStackTrace();
				// since we only disable the taskboard when debugging, it is fine to
				// throw a RuntimeException here.
				throw new RuntimeException(String.format("Interrupted while processing node %s", current));
			}
		}
	}

	/**
	 * Checks whether the given antecedent fully matches the given consequent. Note
	 * that if the antecedent is a subset of the consequent this method also return
	 * true.
	 * 
	 * @param consequentRule
	 * @param antecedentRule
	 * @return
	 */
	private boolean antecedentFullyMatchesConsequent(BaseRule antecedentRule, BaseRule consequentRule,
			Set<Match> someMatches) {

		var antecedent = antecedentRule.getAntecedent();
		var consequent = consequentRule.getConsequent();

		assert !antecedent.isEmpty();
		assert !consequent.isEmpty();

		if (antecedent.size() > consequent.size())
			return false;

		for (Match m : someMatches) {
			// check if there is a match that is full
			boolean allFound = true;
			for (TriplePattern tp : antecedent) {
				boolean foundOne = false;
				for (Map.Entry<TriplePattern, TriplePattern> entry : m.getMatchingPatterns().entrySet()) {
					if (entry.getValue().findMatches(tp) != null) {
						foundOne = true;
					}
				}
				allFound &= foundOne;
			}

			if (allFound)
				return true;
		}

		return false;
	}

	public EnumSet<MatchFlag> getMatchConfig() {
		return this.matchConfig;
	}

	public RuleStore getStore() {
		return this.store;
	}

	@Override
	public String toString() {
		return "ReasonerPlan [link=" + this.store.getGraphVizCode(this, true) + "]";
	}

}
