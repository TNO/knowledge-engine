package eu.knowledge.engine.reasoner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import eu.knowledge.engine.reasoner.BaseRule.MatchFlag;
import eu.knowledge.engine.reasoner.api.Binding;
import eu.knowledge.engine.reasoner.api.BindingSet;
import eu.knowledge.engine.reasoner.api.TriplePattern;
import eu.knowledge.engine.reasoner.rulestore.RuleStore;
import eu.knowledge.engine.reasoner.util.DataBindingSetHandler;
import eu.knowledge.engine.reasoner.util.Table;

/**
 * Tests that a backward plan over a chain of triple patterns gives the same
 * results with and without bind join execution, and that bind join execution
 * makes the knowledge bases return less data.
 */
public class BindJoinTest {

	private static final int NR_OF_PEOPLE = 200;

	/**
	 * Wraps a data handler and counts the number of rows it hands out.
	 */
	private static class CountingHandler implements TransformBindingSetHandler {
		private final DataBindingSetHandler delegate;
		final AtomicInteger returnedRows = new AtomicInteger();

		CountingHandler(Table aTable) {
			this.delegate = new DataBindingSetHandler(aTable);
		}

		@Override
		public CompletableFuture<BindingSet> handle(BindingSet bs) {
			return this.delegate.handle(bs).thenApply(r -> {
				this.returnedRows.addAndGet(r.size());
				return r;
			});
		}
	}

	private static Table table(String[] vars, List<String> rows) {
		return new Table(vars, rows.toArray(new String[0]));
	}

	/**
	 * Holds the outcome of one run.
	 */
	private static class Result {
		BindingSet bindings;
		int knowsRows;
		int nameRows;
	}

	private Result run(boolean bindJoin, boolean viaRule, EnumSetHolder config) throws Exception {
		System.setProperty("ke.reasoner.bindjoin", Boolean.toString(bindJoin));
		try {
			List<String> root = new ArrayList<>();
			root.add("<p0>");
			root.add("<p1>");
			List<String> knows = new ArrayList<>();
			List<String> names = new ArrayList<>();
			for (int i = 0; i < NR_OF_PEOPLE; i++) {
				knows.add("<p" + i + ">,<p" + (i + 1) + ">");
				names.add("<p" + i + ">,\"name" + i + "\"");
			}

			CountingHandler knowsHandler = new CountingHandler(table(new String[] { "x", "y" }, knows));
			CountingHandler nameHandler = new CountingHandler(table(new String[] { "x", "n" }, names));

			RuleStore store = new RuleStore();
			store.addRule(new Rule(new HashSet<>(),
					new HashSet<>(Arrays.asList(new TriplePattern("<root> <knows> ?a"))),
					new DataBindingSetHandler(table(new String[] { "a" }, root))));
			if (viaRule) {
				// the knowledge base only offers <acquaintedWith>, a rule turns it into <knows>.
				store.addRule(new Rule(new HashSet<>(Arrays.asList(new TriplePattern("?x <acquaintedWith> ?y"))),
						new HashSet<>(Arrays.asList(new TriplePattern("?x <knows> ?y")))));
				store.addRule(new Rule(new HashSet<>(),
						new HashSet<>(Arrays.asList(new TriplePattern("?x <acquaintedWith> ?y"))), knowsHandler));
			} else {
				store.addRule(new Rule(new HashSet<>(),
						new HashSet<>(Arrays.asList(new TriplePattern("?x <knows> ?y"))), knowsHandler));
			}
			store.addRule(new Rule(new HashSet<>(),
					new HashSet<>(Arrays.asList(new TriplePattern("?x <name> ?n"))), nameHandler));

			ProactiveRule ask = new ProactiveRule(
					new HashSet<>(Arrays.asList(new TriplePattern("<root> <knows> ?a"),
							new TriplePattern("?a <knows> ?b"), new TriplePattern("?b <name> ?n"))),
					new HashSet<>());
			store.addRule(ask);

			ReasonerPlan plan = new ReasonerPlan(store, ask, config.flags);
			TaskBoard tb;
			while ((tb = plan.execute(new BindingSet(new Binding()))).hasTasks())
				tb.executeScheduledTasks().get();

			Result r = new Result();
			r.bindings = plan.getResults();
			r.knowsRows = knowsHandler.returnedRows.get();
			r.nameRows = nameHandler.returnedRows.get();
			return r;
		} finally {
			System.clearProperty("ke.reasoner.bindjoin");
		}
	}

	private static class EnumSetHolder {
		final java.util.EnumSet<MatchFlag> flags;

		EnumSetHolder(MatchFlag... someFlags) {
			this.flags = java.util.EnumSet.noneOf(MatchFlag.class);
			this.flags.addAll(Arrays.asList(someFlags));
		}
	}

	private void check(boolean viaRule, EnumSetHolder config) throws Exception {
		Result legacy = run(false, viaRule, config);
		Result bj = run(true, viaRule, config);

		Set<String> expected = new HashSet<>(Arrays.asList("p0|p1|\"name1\"", "p1|p2|\"name2\""));
		assertEquals(2, legacy.bindings.size());
		assertEquals(expected, flatten(legacy.bindings));
		assertEquals(expected, flatten(bj.bindings));

		// without bind join the name knowledge base returns all its rows.
		assertEquals(NR_OF_PEOPLE, legacy.nameRows);
		assertTrue(bj.nameRows < 10, "bind join should limit the rows, but got " + bj.nameRows);
		assertTrue(bj.knowsRows < 10, "bind join should limit the rows, but got " + bj.knowsRows);
	}

	private static Set<String> flatten(BindingSet bs) {
		Set<String> result = new HashSet<>();
		for (Binding b : bs)
			result.add(b.get("a") + "|" + b.get("b") + "|" + b.get("n"));
		return result;
	}

	@Test
	public void testChainDirectlyOnKnowledgeBases() throws Exception {
		check(false, new EnumSetHolder(MatchFlag.ONE_TO_ONE, MatchFlag.ONLY_BIGGEST, MatchFlag.FULLY_COVERED));
	}

	@Test
	public void testChainWithRuleInBetween() throws Exception {
		check(true, new EnumSetHolder(MatchFlag.ONE_TO_ONE, MatchFlag.ONLY_BIGGEST, MatchFlag.FULLY_COVERED));
	}

	@Test
	public void testChainWithoutFullyCovered() throws Exception {
		check(false, new EnumSetHolder(MatchFlag.ONE_TO_ONE, MatchFlag.ONLY_BIGGEST));
		check(true, new EnumSetHolder(MatchFlag.ONE_TO_ONE, MatchFlag.ONLY_BIGGEST));
	}
}
