package eu.knowledge.engine.smartconnector.impl;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.MessageFormatter;

import eu.knowledge.engine.reasoner.AntSide;
import eu.knowledge.engine.reasoner.BaseRule;
import eu.knowledge.engine.reasoner.BindingSetHandler;
import eu.knowledge.engine.reasoner.ProactiveRule;
import eu.knowledge.engine.reasoner.ReasonerPlan;
import eu.knowledge.engine.reasoner.Rule;
import eu.knowledge.engine.reasoner.SinkBindingSetHandler;
import eu.knowledge.engine.reasoner.TaskBoard;
import eu.knowledge.engine.reasoner.TransformBindingSetHandler;
import eu.knowledge.engine.reasoner.api.BindingSet;
import eu.knowledge.engine.reasoner.api.TripleNode;
import eu.knowledge.engine.reasoner.api.TriplePattern;
import eu.knowledge.engine.reasoner.rulenode.RuleNode;
import eu.knowledge.engine.reasoner.rulestore.RuleStore;
import eu.knowledge.engine.smartconnector.api.AnswerKnowledgeInteraction;
import eu.knowledge.engine.smartconnector.api.AskExchangeInfo;
import eu.knowledge.engine.smartconnector.api.AskKnowledgeInteraction;
import eu.knowledge.engine.smartconnector.api.AskResult;
import eu.knowledge.engine.smartconnector.api.ExchangeInfo;
import eu.knowledge.engine.smartconnector.api.ExchangeInfo.Initiator;
import eu.knowledge.engine.smartconnector.api.ExchangeInfo.Status;
import eu.knowledge.engine.smartconnector.api.GraphPattern;
import eu.knowledge.engine.smartconnector.api.KnowledgeGap;
import eu.knowledge.engine.smartconnector.api.KnowledgeInteraction;
import eu.knowledge.engine.smartconnector.api.MatchStrategy;
import eu.knowledge.engine.smartconnector.api.PostExchangeInfo;
import eu.knowledge.engine.smartconnector.api.PostKnowledgeInteraction;
import eu.knowledge.engine.smartconnector.api.PostResult;
import eu.knowledge.engine.smartconnector.api.ReactKnowledgeInteraction;
import eu.knowledge.engine.smartconnector.impl.KnowledgeInteractionInfo.Type;
import eu.knowledge.engine.smartconnector.messaging.AnswerMessage;
import eu.knowledge.engine.smartconnector.messaging.AskMessage;
import eu.knowledge.engine.smartconnector.messaging.KnowledgeMessage;
import eu.knowledge.engine.smartconnector.messaging.PostMessage;
import eu.knowledge.engine.smartconnector.messaging.ReactMessage;

/**
 * The Knowledge Engine reasoner processor class. It uses the independent
 * reasoner (which does not know anything about KE concepts like Knowledge
 * Interactions and Knowledge Bases) and makes sure all KE related concepts are
 * automatically and correctly translated into the reasoner concepts like
 * BindingSetHandler, Rule, etc.
 * 
 * @author nouwtb
 *
 */
public class ReasonerProcessor extends SingleInteractionProcessor {

	private static final Logger LOG = LoggerFactory.getLogger(ReasonerProcessor.class);

	private RuleStore store;
	private MyKnowledgeInteractionInfo myKnowledgeInteraction;
	private final Set<ExchangeInfo> exchangeInfos;
	private Set<Rule> additionalDomainKnowledge;
	private ReasonerPlan reasonerPlan;
	private Set<KnowledgeGap> knowledgeGaps;

	private MatchStrategy matchStrategy = MatchStrategy.NORMAL_LEVEL;

	/**
	 * These two bindingset handler are a bit dodgy. We need them to make the post
	 * interactions work correctly in the reasoner.
	 */
	private CaptureBindingSetHandler captureResultBindingSetHandler;

	/**
	 * The future returned to the caller of this class which keeps track of when all
	 * the futures of outstanding messages are completed.
	 */
	private CompletableFuture<BindingSet> finalBindingSetFuture;

	public ReasonerProcessor(Set<KnowledgeInteractionInfo> knowledgeInteractions, MessageRouter messageRouter,
			Set<Rule> someDomainKnowledge) {
		super(knowledgeInteractions, messageRouter);

		this.additionalDomainKnowledge = someDomainKnowledge;

		store = new RuleStore();

		for (BaseRule r : this.additionalDomainKnowledge) {
			store.addRule(r);
		}

		this.exchangeInfos = Collections.newSetFromMap(new ConcurrentHashMap<ExchangeInfo, Boolean>());

		for (KnowledgeInteractionInfo kii : knowledgeInteractions) {
			String ruleName = kii.getKnowledgeInteraction().getName() != null ? kii.getKnowledgeInteraction().getName()
					: kii.getId().toString();
			KnowledgeInteraction ki = kii.getKnowledgeInteraction();
			if (kii.getType().equals(Type.ANSWER)) {
				AnswerKnowledgeInteraction aki = (AnswerKnowledgeInteraction) ki;
				GraphPattern gp = aki.getPattern();
				Rule aRule = new Rule(ruleName, new HashSet<>(Util.translateGraphPatternTo(gp)),
						new AnswerBindingSetHandler(kii));
				store.addRule(aRule);
				LOG.trace("Adding ANSWER to store: {}", aRule);
			} else if (kii.getType().equals(Type.REACT)) {
				ReactKnowledgeInteraction rki = (ReactKnowledgeInteraction) ki;
				GraphPattern argGp = rki.getArgument();
				GraphPattern resGp = rki.getResult();

				Set<TriplePattern> resPattern;
				Rule aRule;
				if (resGp == null) {
					aRule = new Rule(ruleName, Util.translateGraphPatternTo(argGp),
							new ReactVoidBindingSetHandler(kii));
				} else {
					resPattern = new HashSet<>(Util.translateGraphPatternTo(resGp));
					aRule = new Rule(ruleName, Util.translateGraphPatternTo(argGp), resPattern,
							new ReactBindingSetHandler(kii));
				}
				store.addRule(aRule);
				LOG.trace("Adding REACT to store: {}", aRule);
			}
		}
	}

	@Override
	public void planAskInteraction(MyKnowledgeInteractionInfo aAKI) {
		this.myKnowledgeInteraction = aAKI;
		KnowledgeInteraction ki = this.myKnowledgeInteraction.getKnowledgeInteraction();
		if (this.myKnowledgeInteraction.getType().equals(Type.ASK)) {
			AskKnowledgeInteraction aki = (AskKnowledgeInteraction) ki;

			String ruleName = aAKI.getKnowledgeInteraction().getName() != null
					? aAKI.getKnowledgeInteraction().getName()
					: aAKI.getId().toString();

			ProactiveRule aRule = new ProactiveRule(ruleName, Util.translateGraphPatternTo(aki.getPattern()),
					new HashSet<>());
			this.store.addRule(aRule);
			MatchStrategy aStrategy;
			if (aAKI.getKnowledgeInteraction().getMatchStrategy() == null)
				aStrategy = this.matchStrategy;
			else
				aStrategy = aki.getMatchStrategy();

			LOG.trace("Creating reasoner plan with strategy: {}", aStrategy);
			this.reasonerPlan = new ReasonerPlan(this.store, aRule, aStrategy.toConfig(true));
		} else {
			LOG.warn("Type should be Ask, not {}", this.myKnowledgeInteraction.getType());
			this.finalBindingSetFuture.complete(new BindingSet());
		}
	}

	/**
	 * In this ask operation that smart connector should do the following: 1: first,
	 * make a plan for executing the ask using the planAsk method in this smart
	 * connector this will return an object of type AskPlan. 2: second, execute the
	 * plan on the knowledge network to potentially get bindings for the pattern in
	 * the ask. 3: third, as part of the execution also find knowledge gaps in the
	 * reasoner plan when the resulting binding set is empty. This will result in an
	 * object of type AskResult that contains the resulting bindings, exchange info
	 * and optionally the reasoner plan plus knowledge gaps.
	 * 
	 * This can lead to the following situations: 1: a plan, a non-empty binding set
	 * and no gaps => ask has a result 2: a plan, an empty binding set and no gaps
	 * => ask has an empty result 3: a plan, an empty binding set with gaps => ask
	 * has no result and gaps are found
	 * 
	 */
	@Override
	public CompletableFuture<AskResult> executeAskInteraction(BindingSet someBindings) {

		this.finalBindingSetFuture = new CompletableFuture<BindingSet>();
//		this.reasonerPlan.optimize();

		if (this.myKnowledgeInteraction.isMeta())
			LOG.trace("Ask: {}", this.reasonerPlan);
		else
			LOG.debug("Ask: {}", this.reasonerPlan);

		continueReasoningBackward(someBindings);

		return this.finalBindingSetFuture.thenApply((bs) -> {
			if (myKnowledgeInteraction.getKnowledgeInteraction().knowledgeGapsEnabled()) {
				this.knowledgeGaps = bs.isEmpty() ? getKnowledgeGaps(this.reasonerPlan.getStartNode(), new HashSet<>())
						: new HashSet<KnowledgeGap>();
			}

			// extract succeeded nr of exchange infos and nr of failed exchange infos
			List<String> succeededKIs = new ArrayList<String>(), failedKIs = new ArrayList<String>();
			for (ExchangeInfo aei : this.exchangeInfos) {
				if (aei.getStatus().equals(Status.SUCCEEDED)) {
					succeededKIs.add(aei.getKnowledgeInteractionId().toString());
				} else if (aei.getStatus().equals(Status.FAILED)) {
					failedKIs.add(aei.getKnowledgeInteractionId().toString());
				}
			}

			String logStatement = "Finished ask for KI <{}> with {} result bindings involving {} KI(s) (of which {} failed: {})";
			if (this.myKnowledgeInteraction.isMeta())
				LOG.trace(logStatement, this.myKnowledgeInteraction.getId(), bs.size(),
						succeededKIs.size() + failedKIs.size(), failedKIs.size(), failedKIs);
			else
				LOG.info(logStatement, this.myKnowledgeInteraction.getId(), bs.size(),
						succeededKIs.size() + failedKIs.size(), failedKIs.size(), failedKIs);

			return new AskResult(Util.translateToApiBindingSet(bs), this.exchangeInfos, this.reasonerPlan,
					this.knowledgeGaps);
		});
	}

	private void continueReasoningBackward(BindingSet incomingBS) {

		boolean isComplete;
		TaskBoard taskboard;
		final String msg = "Executing (scheduled) tasks for the reasoner should not result in problems.";
		taskboard = this.reasonerPlan.execute(incomingBS);
		isComplete = !taskboard.hasTasks();
		taskboard.executeScheduledTasks().thenAccept(_ -> {
			LOG.trace("All ask tasks finished.");
			if (isComplete) {
				BindingSet bs = this.reasonerPlan.getResults();
				this.finalBindingSetFuture.complete(bs);
			} else
				continueReasoningBackward(incomingBS);
		}).exceptionally((Throwable t) -> {
			LOG.error(msg, t);
			this.finalBindingSetFuture.completeExceptionally(t);
			return null;
		});

	}

	@Override
	public void planPostInteraction(MyKnowledgeInteractionInfo aPKI) {
		this.myKnowledgeInteraction = aPKI;
		KnowledgeInteraction ki = this.myKnowledgeInteraction.getKnowledgeInteraction();

		if (this.myKnowledgeInteraction.getType().equals(Type.POST)) {

			PostKnowledgeInteraction pki = (PostKnowledgeInteraction) ki;
			String ruleName = aPKI.getKnowledgeInteraction().getName() != null
					? aPKI.getKnowledgeInteraction().getName()
					: aPKI.getId().toString();

			if (pki.getResult() != null) {
				this.captureResultBindingSetHandler = new CaptureBindingSetHandler();

				store.addRule(new Rule(ruleName, Util.translateGraphPatternTo(pki.getResult()),
						this.captureResultBindingSetHandler));
			}

			Set<TriplePattern> translatedGraphPattern = Util.translateGraphPatternTo(pki.getArgument());

			ProactiveRule aRule = new ProactiveRule(ruleName, new HashSet<>(), new HashSet<>(translatedGraphPattern));
			store.addRule(aRule);

			MatchStrategy aStrategy;
			if (pki.getMatchStrategy() == null)
				aStrategy = this.matchStrategy;
			else
				aStrategy = pki.getMatchStrategy();

			LOG.trace("Creating reasoner plan with strategy: {}", aStrategy);
			this.reasonerPlan = new ReasonerPlan(this.store, aRule, aStrategy.toConfig(false));

		} else {
			LOG.warn("Type should be Post, not {}", this.myKnowledgeInteraction.getType());
			this.finalBindingSetFuture.complete(new BindingSet());
		}
	}

	@Override
	public CompletableFuture<PostResult> executePostInteraction(BindingSet someBindings) {

		this.finalBindingSetFuture = new CompletableFuture<BindingSet>();
//		this.reasonerPlan.optimize();

		if (this.myKnowledgeInteraction.isMeta())
			LOG.trace("Post: {}", this.reasonerPlan);
		else
			LOG.debug("Post: {}", this.reasonerPlan);

		continueReasoningForward(someBindings, this.captureResultBindingSetHandler);

		return this.finalBindingSetFuture.thenApply((bs) -> {

			// extract succeeded nr of exchange infos and nr of failed exchange infos
			List<String> succeededKIs = new ArrayList<>(), failedKIs = new ArrayList<>();
			for (ExchangeInfo aei : this.exchangeInfos) {
				if (aei.getStatus().equals(Status.SUCCEEDED)) {
					succeededKIs.add(aei.getKnowledgeInteractionId().toString());
				} else if (aei.getStatus().equals(Status.FAILED)) {
					failedKIs.add(aei.getKnowledgeInteractionId().toString());
				}
			}

			String logMessage = "Finished post for KI <{}> with {} result bindings involving {} KI(s) (of which {} failed: {})";
			if (this.myKnowledgeInteraction.isMeta())
				LOG.trace(logMessage, this.myKnowledgeInteraction.getId(), bs.size(),
						succeededKIs.size() + failedKIs.size(), failedKIs.size(), failedKIs);
			else
				LOG.info(logMessage, this.myKnowledgeInteraction.getId(), bs.size(),
						succeededKIs.size() + failedKIs.size(), failedKIs.size(), failedKIs);

			return new PostResult(Util.translateToApiBindingSet(bs), this.exchangeInfos, this.reasonerPlan);
		});
	}

	private void continueReasoningForward(BindingSet incomingBS, CaptureBindingSetHandler aBindingSetHandler) {

		String msg = "Executing (scheduled) tasks for the reasoner should not result in errors.";
		boolean isComplete;
		TaskBoard taskboard;
		taskboard = this.reasonerPlan.execute(incomingBS);
		isComplete = !taskboard.hasTasks();
		taskboard.executeScheduledTasks().thenAccept(_ -> {
			LOG.trace("All post tasks finished.");
			if (isComplete) {
				BindingSet resultBS = new BindingSet();
				if (aBindingSetHandler != null && aBindingSetHandler.getBindingSet() != null) {
					resultBS = aBindingSetHandler.getBindingSet();
				}

				this.finalBindingSetFuture.complete(resultBS);
			} else {
				continueReasoningForward(incomingBS, aBindingSetHandler);
			}

		}).exceptionally((Throwable t) -> {
			LOG.error(msg, t);
			this.finalBindingSetFuture.completeExceptionally(t);
			return null;
		});

	}

	public static class CaptureBindingSetHandler implements SinkBindingSetHandler {

		private BindingSet bs;

		@Override
		public CompletableFuture<Void> handle(BindingSet bs) {

			this.bs = bs;
			var future = new CompletableFuture<Void>();

			future.handle((r, e) -> {

				if (e != null) {
					LOG.error("An exception has occured while capturing binding set", e);
					return null;
				} else {
					return r;
				}
			});
			future.complete((Void) null);
			return future;
		}

		public BindingSet getBindingSet() {
			return bs;
		}

	}

	private AskExchangeInfo convertMessageToExchangeInfo(BindingSet someBindings, AnswerMessage aMessage,
			Instant aPreviousSend) {
		Status status = Status.SUCCEEDED;
		String failedMessage = aMessage.getFailedMessage();

		if (failedMessage != null) {
			status = Status.FAILED;
		}

		return new AskExchangeInfo(Initiator.KNOWLEDGEBASE, aMessage.getFromKnowledgeBase(),
				aMessage.getFromKnowledgeInteraction(), Util.translateToApiBindingSet(someBindings), aPreviousSend,
				Instant.now(), status, failedMessage);
	}

	private PostExchangeInfo convertMessageToExchangeInfo(BindingSet someArgumentBindings,
			BindingSet someResultBindings, ReactMessage aMessage, Instant aPreviousSend) {
		Status status = Status.SUCCEEDED;
		String failedMessage = aMessage.getFailedMessage();

		if (failedMessage != null) {
			status = Status.FAILED;
		}

		return new PostExchangeInfo(Initiator.KNOWLEDGEBASE, aMessage.getFromKnowledgeBase(),
				aMessage.getFromKnowledgeInteraction(), Util.translateToApiBindingSet(someArgumentBindings),
				Util.translateToApiBindingSet(someResultBindings), aPreviousSend, Instant.now(), status, failedMessage);
	}

	/**
	 * A binding set handler to send an ask message to a particular knowledge base.
	 * 
	 * @author nouwtb
	 *
	 */
	public class AnswerBindingSetHandler implements TransformBindingSetHandler {

		private KnowledgeInteractionInfo kii;

		public AnswerBindingSetHandler(KnowledgeInteractionInfo aKii) {
			this.kii = aKii;
		}

		public KnowledgeInteractionInfo getKnowledgeInteractionInfo() {
			return this.kii;
		}

		@Override
		public CompletableFuture<BindingSet> handle(BindingSet bs) {
			CompletableFuture<BindingSet> bsFuture;

			AskMessage askMessage = new AskMessage(ReasonerProcessor.this.myKnowledgeInteraction.getKnowledgeBaseId(),
					ReasonerProcessor.this.myKnowledgeInteraction.getId(), this.kii.getKnowledgeBaseId(),
					this.kii.getId(), bs);

			try {
				String logMessage = "Contacting KI <{}> while executing <{}>";
				if (!ReasonerProcessor.this.myKnowledgeInteraction.isMeta())
					LOG.debug(logMessage, askMessage.getToKnowledgeInteraction(),
							askMessage.getFromKnowledgeInteraction());
				else
					LOG.trace(logMessage, askMessage.getToKnowledgeInteraction(),
							askMessage.getFromKnowledgeInteraction());

				CompletableFuture<AnswerMessage> sendAskMessage = ReasonerProcessor.this.messageRouter
						.sendAskMessage(askMessage);
				Instant aPreviousSend = Instant.now();

				bsFuture = sendAskMessage.exceptionally((Throwable t) -> {

					String failedMessage = MessageFormatter
							.basicArrayFormat("Error '{}' occurred while waiting for response to message: {}",
									new String[] {
											t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(),
											askMessage.getMessageId().toString() });

					LOG.warn(failedMessage);
					LOG.trace("", t);
					return ReasonerProcessor.this
							.<AskMessage, AnswerMessage>createFailedResponseMessageFromRequestMessage(askMessage,
									failedMessage);
				}).thenApply((answerMessage) -> {
					assert answerMessage != null;
					LOG.trace("Received ANSWER message from KI '{}'", answerMessage.getFromKnowledgeInteraction());
					BindingSet resultBindingSet = answerMessage.getBindings();

					ReasonerProcessor.this.exchangeInfos
							.add(convertMessageToExchangeInfo(resultBindingSet, answerMessage, aPreviousSend));

					return resultBindingSet;
				});

			} catch (IOException e) {
				LOG.warn(
						"Error '{}' should not occur while sending an AskMessage from KB '{}' to KB '{}'. The latter might have been stopped.",
						e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
						ReasonerProcessor.this.myKnowledgeInteraction.getKnowledgeBaseId(),
						this.kii.getKnowledgeBaseId());
				LOG.trace("Detailed error information.", e);
				bsFuture = new CompletableFuture<BindingSet>();
				bsFuture.complete(new BindingSet());
			}
			return bsFuture;
		}

	}

	@SuppressWarnings("unchecked")
	private <T extends KnowledgeMessage, S extends KnowledgeMessage> S createFailedResponseMessageFromRequestMessage(
			T incomingMessage, String failedMessage) {

		S outgoingMessage = null;
		if (incomingMessage instanceof AskMessage) {

			outgoingMessage = (S) new AnswerMessage(incomingMessage.getToKnowledgeBase(),
					incomingMessage.getToKnowledgeInteraction(), incomingMessage.getFromKnowledgeBase(),
					incomingMessage.getFromKnowledgeInteraction(), incomingMessage.getMessageId(), failedMessage);

		} else if (incomingMessage instanceof PostMessage) {
			outgoingMessage = (S) new ReactMessage(incomingMessage.getToKnowledgeBase(),
					incomingMessage.getToKnowledgeInteraction(), incomingMessage.getFromKnowledgeBase(),
					incomingMessage.getFromKnowledgeInteraction(), incomingMessage.getMessageId(), failedMessage);
		}

		assert outgoingMessage != null;
		return outgoingMessage;
	}

	/**
	 * A bindingsethandler to send a post message to a particular knowledge base.
	 * 
	 * @author nouwtb
	 *
	 */
	public class ReactBindingSetHandler implements TransformBindingSetHandler {

		private KnowledgeInteractionInfo kii;

		public ReactBindingSetHandler(KnowledgeInteractionInfo aKii) {
			this.kii = aKii;
		}

		public KnowledgeInteractionInfo getKnowledgeInteractionInfo() {
			return this.kii;
		}

		@Override
		public CompletableFuture<BindingSet> handle(BindingSet bs) {

			CompletableFuture<BindingSet> bsFuture;

			PostMessage postMessage = new PostMessage(
					ReasonerProcessor.this.myKnowledgeInteraction.getKnowledgeBaseId(),
					ReasonerProcessor.this.myKnowledgeInteraction.getId(), kii.getKnowledgeBaseId(), kii.getId(), bs);

			try {
				String logMessage = "Contacting KI <{}> while executing <{}>";
				if (!ReasonerProcessor.this.myKnowledgeInteraction.isMeta())
					LOG.debug(logMessage, postMessage.getToKnowledgeInteraction(),
							postMessage.getFromKnowledgeInteraction());
				else
					LOG.trace(logMessage, postMessage.getToKnowledgeInteraction(),
							postMessage.getFromKnowledgeInteraction());
				CompletableFuture<ReactMessage> sendPostMessage = ReasonerProcessor.this.messageRouter
						.sendPostMessage(postMessage);
				Instant aPreviousSend = Instant.now();
				bsFuture = sendPostMessage.exceptionally((Throwable t) -> {
					String failedMessage = MessageFormatter
							.basicArrayFormat("Error '{}' occurred while waiting for response to message: {}",
									new String[] {
											t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(),
											postMessage.getMessageId().toString() });
					LOG.warn(failedMessage);
					LOG.trace("", t);
					return ReasonerProcessor.this
							.<PostMessage, ReactMessage>createFailedResponseMessageFromRequestMessage(postMessage,
									failedMessage);
				}).thenApply((reactMessage) -> {
					assert reactMessage != null;
					BindingSet resultBindingSet = reactMessage.getResult();

					ReasonerProcessor.this.exchangeInfos
							.add(convertMessageToExchangeInfo(bs, resultBindingSet, reactMessage, aPreviousSend));

					return resultBindingSet;
				});

			} catch (IOException e) {
				LOG.warn(
						"Error '{}' should not occur while sending an PostMessage from KB '{}' to KB '{}'. The latter might have been stopped.",
						e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
						ReasonerProcessor.this.myKnowledgeInteraction.getKnowledgeBaseId(),
						this.kii.getKnowledgeBaseId());
				LOG.trace("Detailed error information.", e);
				bsFuture = new CompletableFuture<BindingSet>();
				bsFuture.complete(new BindingSet());
			}
			return bsFuture;
		}

	}

	/**
	 * A bindingsethandler to send a post message to a particular knowledge base.
	 * 
	 * @author nouwtb
	 *
	 */
	public class ReactVoidBindingSetHandler implements SinkBindingSetHandler {

		private KnowledgeInteractionInfo kii;

		public ReactVoidBindingSetHandler(KnowledgeInteractionInfo aKii) {
			this.kii = aKii;
		}

		public KnowledgeInteractionInfo getKnowledgeInteractionInfo() {
			return this.kii;
		}

		@Override
		public CompletableFuture<Void> handle(BindingSet bs) {

			CompletableFuture<Void> bsFuture;

			PostMessage postMessage = new PostMessage(
					ReasonerProcessor.this.myKnowledgeInteraction.getKnowledgeBaseId(),
					ReasonerProcessor.this.myKnowledgeInteraction.getId(), kii.getKnowledgeBaseId(), kii.getId(), bs);

			try {
				String logMessage = "Contacting KI <{}> while executing <{}>";
				if (!ReasonerProcessor.this.myKnowledgeInteraction.isMeta())
					LOG.debug(logMessage, postMessage.getToKnowledgeInteraction(),
							postMessage.getFromKnowledgeInteraction());
				else
					LOG.trace(logMessage, postMessage.getToKnowledgeInteraction(),
							postMessage.getFromKnowledgeInteraction());

				CompletableFuture<ReactMessage> sendPostMessage = ReasonerProcessor.this.messageRouter
						.sendPostMessage(postMessage);
				Instant aPreviousSend = Instant.now();
				bsFuture = sendPostMessage.exceptionally((Throwable t) -> {
					String failedMessage = MessageFormatter
							.basicArrayFormat("Error '{}' occurred while waiting for response to message: {}",
									new String[] {
											t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(),
											postMessage.getMessageId().toString() });
					LOG.warn(failedMessage);
					LOG.trace("", t);
					return ReasonerProcessor.this
							.<PostMessage, ReactMessage>createFailedResponseMessageFromRequestMessage(postMessage,
									failedMessage);
				}).thenApply((reactMessage) -> {
					assert reactMessage != null;
					ReasonerProcessor.this.exchangeInfos.add(
							convertMessageToExchangeInfo(bs, reactMessage.getResult(), reactMessage, aPreviousSend));

					return (Void) null;
				});

			} catch (IOException e) {
				LOG.warn(
						"Error '{}' should not occur while sending an PostMessage from KB '{}' to KB '{}'. The latter might have been stopped.",
						e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
						ReasonerProcessor.this.myKnowledgeInteraction.getKnowledgeBaseId(),
						this.kii.getKnowledgeBaseId());
				LOG.trace("Detailed error information.", e);
				bsFuture = new CompletableFuture<Void>();
				bsFuture.complete((Void) null);
			}
			return bsFuture;
		}

	}

	public ReasonerPlan getReasonerPlan() {
		return this.reasonerPlan;
	}

	/**
	 * Returns the knowledge gaps of this reasoning node. A knowledge gap is a
	 * subset of this node's antecedent triple patterns that do not match any
	 * neighbor that has no knowledge gaps.
	 * 
	 * @return returns all triples that have no matching nodes (and for which there
	 *         are no alternatives). Note that it returns a set of sets. Where every
	 *         set in this set represents a single way to resolve the knowledge gaps
	 *         present in this reasoning graph. So, {@code [[A],[B]]} means either
	 *         triple {@code A} <i><b>OR</b></i> triple {@code B} needs be added to
	 *         solve the gap or both, while {@code [[A,B]]} means that both
	 *         {@code A} <i><b>AND</b></i> {@code B} need to be added to solve the
	 *         gap.
	 */
	public Set<KnowledgeGap> getKnowledgeGaps(RuleNode node, Set<RuleNode> someVisitedNodes) {

		assert node instanceof AntSide;

		Set<KnowledgeGap> existingOrGaps = new HashSet<>();

		someVisitedNodes.add(node);

		// TODO do we need to include the parent if we are not backward chaining?
		Map<TriplePattern, Set<RuleNode>> nodeCoverage = node
				.findAntecedentCoverage(((AntSide) node).getAntecedentNeighbours());

		// collect triple patterns that have an empty set
		Set<KnowledgeGap> collectedOrGaps, someGaps = new HashSet<>();

		for (Entry<TriplePattern, Set<RuleNode>> entry : nodeCoverage.entrySet()) {

			LOG.trace("Entry key is {}", entry.getKey());
			LOG.trace("Entry value is {}", entry.getValue());

			collectedOrGaps = new HashSet<>();
			boolean foundNeighborWithoutGap = false;
			for (RuleNode neighbor : entry.getValue()) {
				LOG.trace("Neighbor is {}", neighbor);

				if (!someVisitedNodes.contains(neighbor) && !neighbor.getRule().getAntecedent().isEmpty()) {
					// make sure neighbor has no knowledge gaps
					LOG.trace("Neighbor has antecedents, so check if the neighbor has gaps");

					// knowledge engine specific code. We ignore meta knowledge interactions when
					// looking for knowledge gaps, because they are very generic and make finding
					// knowledge gaps nearly impossible.
					boolean isMeta = isMetaKI(neighbor);

					// TODO what if the graph contains loops?
					if (!isMeta && (someGaps = getKnowledgeGaps(neighbor, someVisitedNodes)).isEmpty()) {
						// found neighbor without knowledge gaps for the current triple, so current
						// triple is covered.
						LOG.trace("Neighbor has no gaps");
						foundNeighborWithoutGap = true;
						break;
					}
					LOG.trace("Neighbor has someGaps {}", someGaps);
					collectedOrGaps.addAll(someGaps);
				} else
					foundNeighborWithoutGap = true;
			}
			LOG.trace("Found a neighbor without gaps is {}", foundNeighborWithoutGap);

			if (foundNeighborWithoutGap)
				continue;

			// there is a gap here, either in the current node or in a neighbor

			if (collectedOrGaps.isEmpty()) {
				KnowledgeGap kg = new KnowledgeGap();
				kg.add(entry.getKey());
				collectedOrGaps.add(kg);
			}
			LOG.trace("CollectedOrGaps is {}", collectedOrGaps);

			existingOrGaps = mergeGaps(existingOrGaps, collectedOrGaps);
		}
		LOG.trace("Found existingOrGaps {}", existingOrGaps);
		return existingOrGaps;
	}

	/**
	 * Given two triples, decides how they should be combined into a (single)
	 * knowledge gap
	 *
	 * @param existingTriple First triple
	 * @param newTriple      Second triple
	 * @return Action that should be taken when merging these two triples in a
	 *         knowledge gap
	 */
	private static TripleMatchType getTripleMatchType(TriplePattern existingTriple, TriplePattern newTriple) {
		Map<TripleNode, TripleNode> matches = existingTriple.findMatches(newTriple);
		if (matches == null) {
			return TripleMatchType.ADD_TRIPLE;
		}

		ArrayList<TripleMatchType> matchType = new ArrayList<>();
		for (Entry<TripleNode, TripleNode> match : matches.entrySet()) {
			if (match.getKey().node.isVariable() && match.getValue().node.isConcrete()) {
				matchType.add(TripleMatchType.REPLACE_TRIPLE);
			} else if (match.getKey().node.isConcrete() && match.getValue().node.isVariable()) {
				matchType.add(TripleMatchType.IGNORE_TRIPLE);
			}
		}

		TripleMatchType result;
		if (matchType.isEmpty()) {
			result = TripleMatchType.IGNORE_TRIPLE;
		} else if (matchType.stream().allMatch(m -> m.equals(matchType.get(0)))) {
			result = matchType.get(0);
		} else {
			result = TripleMatchType.ADD_TRIPLE;
		}
		return result;
	}

	/**
	 * Merges two Knowledge Gaps into one Knowledge Gap
	 * 
	 * @param gap      First knowledge gap
	 * @param gapToAdd Knowledge gap that should be added/merged into the first
	 *                 knowledge gap
	 * @return one Knowledge Gap containing triples from both provided knowledge
	 *         gaps, ignoring triples that are duplicates or more generic (e.g.
	 *         {@code ?id hasCountry ?c} is ignored if there is already
	 *         {@code ?id hasCountry Ireland})
	 */
	private static KnowledgeGap mergeGap(KnowledgeGap gap, KnowledgeGap gapToAdd) {
		KnowledgeGap result = new KnowledgeGap(gap);
		for (TriplePattern tripleToAdd : gapToAdd) {
			Map<TriplePattern, TripleMatchType> tripleActions = new HashMap<>();
			for (TriplePattern existingTriple : gap) {
				TripleMatchType tripleAction = getTripleMatchType(existingTriple, tripleToAdd);
				tripleActions.put(existingTriple, tripleAction);
			}
			Set<TriplePattern> replaces = tripleActions.entrySet().stream()
					.filter(t -> t.getValue() == TripleMatchType.REPLACE_TRIPLE).map(Map.Entry::getKey)
					.collect(Collectors.toSet());

			if (replaces.size() == 1) {
				TriplePattern toReplace = replaces.iterator().next();
				result.remove(toReplace);
				result.add(tripleToAdd);
			} else if (!tripleActions.containsValue(TripleMatchType.IGNORE_TRIPLE)) {
				result.add(tripleToAdd);
			}
		}
		return result;
	}

	/**
	 * Given multiple knowledge gaps, adds the gaps in gapstoAdd to all knowledge
	 * gaps in listOfGaps
	 * 
	 * @param listOfGaps list of knowledge gaps to which new knowledge gaps should
	 *                   be added
	 * @param gapsToAdd  knowledge gaps that should be added to the gaps in
	 *                   listOfGaps
	 * @return Set of KnowledgeGaps where knowledge gaps in gapsToAdd have been
	 *         merged/added to the gaps in listOfGaps
	 */
	private static Set<KnowledgeGap> mergeGaps(Set<KnowledgeGap> listOfGaps, Set<KnowledgeGap> gapsToAdd) {
		if (listOfGaps.isEmpty()) {
			return gapsToAdd;
		} else if (gapsToAdd.isEmpty()) {
			return listOfGaps;
		}

		Set<KnowledgeGap> knowledgeGaps = new HashSet<>();
		for (KnowledgeGap existingGap : listOfGaps) {
			for (KnowledgeGap gapToAdd : gapsToAdd) {
				KnowledgeGap g = mergeGap(existingGap, gapToAdd);
				knowledgeGaps.add(g);
			}
		}

		return knowledgeGaps;
	}

	private boolean isMetaKI(RuleNode neighbor) {

		assert neighbor.getRule() instanceof Rule;

		BindingSetHandler bsh = ((Rule) neighbor.getRule()).getBindingSetHandler();

		if (bsh instanceof ReactBindingSetHandler) {
			ReactBindingSetHandler rbsh = (ReactBindingSetHandler) bsh;
			return rbsh.getKnowledgeInteractionInfo().isMeta();
		} else if (bsh instanceof AnswerBindingSetHandler) {
			AnswerBindingSetHandler absh = (AnswerBindingSetHandler) bsh;
			return absh.getKnowledgeInteractionInfo().isMeta();
		}

		return false;
	}

	public void setMatchStrategy(MatchStrategy aStrategy) {
		this.matchStrategy = aStrategy;
	}

	/**
	 * Enum that represents which action to take for a triple when merging two
	 * knowledge gaps Given a triple, compared to another triple, the first triple
	 * can either be (1) Added to the Knowledge Gap, (2) Ignored, or (3) Replace the
	 * other triple
	 */
	private enum TripleMatchType {
		ADD_TRIPLE, IGNORE_TRIPLE, REPLACE_TRIPLE
	}
}
