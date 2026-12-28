package ch.fmartin.symphony.trello.tracker;

import static ch.fmartin.symphony.trello.TextCharacterMatchers.SLASHES;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import ch.fmartin.symphony.trello.SingleLineText;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.config.StateNames;
import ch.fmartin.symphony.trello.config.WholeNumbers;
import ch.fmartin.symphony.trello.config.WholeNumbers.Classified;
import ch.fmartin.symphony.trello.config.WholeNumbers.Kind;
import ch.fmartin.symphony.trello.domain.BlockerRef;
import ch.fmartin.symphony.trello.domain.Card;
import ch.fmartin.symphony.trello.time.ApplicationClock;
import ch.fmartin.symphony.trello.tracker.PrerequisiteStatusCommentMemo.CardKey;
import ch.fmartin.symphony.trello.tracker.PrerequisiteStatusCommentMemo.CommentActivity;
import com.google.common.base.Strings;
import com.google.common.collect.Comparators;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response.Status;
import jakarta.ws.rs.core.Response.Status.Family;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jboss.logging.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@ApplicationScoped
public class TrelloClient implements TrackerClient {
    private static final Logger LOG = Logger.getLogger(TrelloClient.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<JsonNode> JSON_TYPE = new TypeReference<>() {};
    private static final String CARD_FIELDS =
            "id,name,desc,idList,idBoard,closed,idShort,shortLink,shortUrl,url,labels,dateLastActivity,due,dueComplete,pos,badges";
    private static final String COMMENT_ACTION_FIELDS = "data,date,memberCreator";
    private static final String COMMENT_ACTION_FIELDS_WITH_ID = "id,data,date,memberCreator";
    public static final String WORKPAD_MARKER = "## Codex Workpad";
    public static final String WAITING_COMMENT_MARKER = "## Symphony Waiting for Prerequisites";
    public static final String PREREQUISITE_STATUS_COMMENT_MARKER = "## Symphony Prerequisite Status";
    public static final int RECENT_COMMENT_ACTION_LIMIT = 20;
    public static final int WORKPAD_COMMENT_ACTION_LIMIT = 1000;
    private static final int BOARD_LABEL_LIMIT = 1000;
    private static final String BOARD_CARD_FIELDS = "id,name,desc,shortLink,idList,idLabels";

    private final ObjectMapper json;
    private final Transport transport;
    private final Clock clock;
    private final RateLimitPressureRecorder rateLimitPressure;
    private final PrerequisiteStatusCommentMemo prerequisiteStatusMemo = new PrerequisiteStatusCommentMemo();

    public TrelloClient(ObjectMapper json) {
        this(json, ApplicationClock.systemUtc());
    }

    @Inject
    public TrelloClient(ObjectMapper json, Clock clock) {
        this(
                json,
                new HttpTransport(HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .build()),
                clock);
    }

    /// Lets a test in this package answer Trello requests from memory, so a fuzz target can drive the
    /// whole client per execution without opening a socket.
    TrelloClient(ObjectMapper json, Transport transport) {
        this(json, transport, ApplicationClock.systemUtc());
    }

    private TrelloClient(ObjectMapper json, Transport transport, Clock clock) {
        this.json = json;
        this.transport = transport;
        this.clock = clock;
        this.rateLimitPressure = new RateLimitPressureRecorder();
    }

    @Override
    public RateLimitPressure drainRateLimitPressure() {
        return rateLimitPressure.drain();
    }

    @Override
    public String resolveBoardId(EffectiveConfig config) {
        Map<String, Object> board = getMap(
                config, "boards/" + encodeSegment(config.tracker().boardId()), Map.of("fields", "id,name,closed"));
        if (bool(board.get("closed"))) {
            throw new TrelloException("trello_board_closed", "Configured Trello board is archived");
        }
        return requiredString(board, "id", "trello_unknown_payload");
    }

    @Override
    public List<Card> fetchCandidateCards(EffectiveConfig config) {
        BoardContext context = boardContext(config);
        List<Map<String, Object>> payload = getList(
                config,
                "boards/" + encodeSegment(context.boardId()) + "/cards/open",
                Map.of("fields", CARD_FIELDS, "filter", "open"));
        List<Card> candidates = new ArrayList<>();
        Map<String, CommentActivity> commentActivity = new HashMap<>();
        for (Map<String, Object> cardPayload : payload) {
            normalizeOrSkip(cardPayload, context, config).ifPresent(card -> {
                if (!isActive(card, config) || isTerminal(card, config)) {
                    return;
                }
                if (hasComments(cardPayload)) {
                    commentActivity.put(card.id(), commentActivity(cardPayload));
                }
                candidates.add(
                        hasChecklistItems(cardPayload)
                                ? card.withChecklists(fetchChecklists(config, card.id()))
                                : card);
            });
        }
        prerequisiteStatusMemo.retainOnly(candidates.stream()
                .map(card -> prerequisiteStatusKey(config, card))
                .collect(toImmutableSet()));
        return enrichPrerequisites(config, candidates, false, CommentHints.fromCommentBadges(commentActivity));
    }

    @Override
    public List<Card> fetchTerminalCards(EffectiveConfig config) {
        BoardContext context = boardContext(config);
        List<Map<String, Object>> boardCards = getList(
                config,
                "boards/" + encodeSegment(context.boardId()) + "/cards/all",
                Map.of("fields", CARD_FIELDS, "filter", "all"));
        List<Card> normalized = boardCards.stream()
                .map(card -> normalizeOrSkip(card, context, config))
                .flatMap(Optional::stream)
                .filter(card -> isTerminal(card, config))
                // Keep this mutable: archived terminal cards are appended below before de-duplication.
                .collect(Collectors.toCollection(ArrayList::new));

        Set<String> archivedListIds = context.lists().values().stream()
                .filter(BoardList::closed)
                .map(BoardList::id)
                .collect(toImmutableSet());
        for (String listId : archivedListIds) {
            List<Map<String, Object>> listCards = getList(
                    config,
                    "lists/" + encodeSegment(listId) + "/cards",
                    Map.of("fields", CARD_FIELDS, "filter", "all"));
            appendTerminalCards(normalized, listCards, context, config);
        }

        // Preserve Trello encounter order while de-duplicating cards returned by board and archived-list endpoints.
        return normalized.stream()
                .collect(Collectors.toMap(Card::id, Function.identity(), (left, right) -> left, LinkedHashMap::new))
                .values()
                .stream()
                .toList();
    }

    private void appendTerminalCards(
            List<Card> cards, List<Map<String, Object>> payloads, BoardContext context, EffectiveConfig config) {
        for (Map<String, Object> payload : payloads) {
            normalizeOrSkip(payload, context, config)
                    .filter(card -> isTerminal(card, config))
                    .ifPresent(cards::add);
        }
    }

    @Override
    public Map<String, CardLookupResult> fetchCardStatesByIds(EffectiveConfig config, List<String> cardIds) {
        return fetchCardStatesByIds(config, cardIds, false);
    }

    @Override
    public Map<String, CardLookupResult> fetchCardStatesForPromptByIds(EffectiveConfig config, List<String> cardIds) {
        Map<String, CardLookupResult> results = fetchCardStatesByIds(config, cardIds, true);
        List<Card> foundCards = results.values().stream()
                .filter(CardLookupResult.Found.class::isInstance)
                .map(CardLookupResult.Found.class::cast)
                .map(CardLookupResult.Found::card)
                .toList();
        Map<String, Card> enriched =
                enrichPrerequisites(config, foundCards, true, CommentHints.fromLoadedComments(foundCards)).stream()
                        .collect(Collectors.toMap(
                                Card::id, Function.identity(), (left, right) -> left, LinkedHashMap::new));
        Map<String, CardLookupResult> updated = new LinkedHashMap<>();
        results.forEach((cardId, result) -> {
            if (result instanceof CardLookupResult.Found found) {
                updated.put(
                        cardId,
                        new CardLookupResult.Found(
                                enriched.getOrDefault(found.card().id(), found.card())));
            } else {
                updated.put(cardId, result);
            }
        });
        return updated;
    }

    @Override
    public Card prepareForDispatch(EffectiveConfig config, Card card) {
        String inProgressState = config.tracker().inProgressState();
        if (blank(inProgressState)
                || StateNames.normalize(inProgressState).equals(StateNames.normalize(card.state()))) {
            return card;
        }

        List<BoardList> matches = openInProgressLists(boardContext(config), inProgressState);
        // Duplicate names matter only for a card that has to move.
        if (matches.stream().noneMatch(list -> shouldMoveBeforeDispatch(config, card, list))) {
            return card;
        }

        BoardList targetList = pickupTarget(config, matches, inProgressState);
        moveCardToList(config, card.id(), targetList.id());
        CardLookupResult refreshed =
                fetchCardStatesForPromptByIds(config, List.of(card.id())).get(card.id());
        if (refreshed instanceof CardLookupResult.Found found) {
            if (!targetList.id().equals(found.card().listId())) {
                throw new TrelloException(
                        "trello_in_progress_move_not_visible",
                        "Card was not visible in the configured in-progress list after Trello accepted the move");
            }
            return found.card();
        }
        if (refreshed instanceof CardLookupResult.Failed failed) {
            throw new TrelloException(failed.code(), failed.message());
        }
        throw new TrelloException("trello_card_missing", "Card disappeared after moving to in-progress list");
    }

    @Override
    public void releaseFromDispatch(EffectiveConfig config, Card card) {
        releaseFromDispatch(config, card, card);
    }

    @Override
    public void releaseFromDispatch(EffectiveConfig config, Card card, Card dispatchSource) {
        String inProgressState = config.tracker().inProgressState();
        if (blank(inProgressState)
                || !StateNames.normalize(inProgressState).equals(StateNames.normalize(card.state()))) {
            return;
        }

        BoardContext context = boardContext(config);
        releaseTarget(config, card, dispatchSource, context)
                .ifPresent(target -> moveCardToList(config, card.id(), target.id()));
    }

    private Map<String, CardLookupResult> fetchCardStatesByIds(
            EffectiveConfig config, List<String> cardIds, boolean includeOlderWorkpad) {
        BoardContext context = boardContext(config);
        Map<String, CardLookupResult> results = new LinkedHashMap<>();
        for (String cardId : cardIds) {
            try {
                Map<String, Object> payload =
                        cardWithComments(config, cardId, RECENT_COMMENT_ACTION_LIMIT, includeOlderWorkpad);
                if (includeOlderWorkpad) {
                    payload = includeOlderWorkpadComment(config, cardId, payload);
                }
                Optional<Card> card = normalize(payload, context, config);
                results.put(
                        cardId,
                        card.<CardLookupResult>map(CardLookupResult.Found::new)
                                .orElseGet(() -> new CardLookupResult.Failed(
                                        cardId, "trello_unknown_payload", "Card payload could not be normalized")));
            } catch (TrelloException e) {
                if (isNotFound(e)) {
                    results.put(cardId, new CardLookupResult.Missing(cardId));
                } else {
                    results.put(cardId, new CardLookupResult.Failed(cardId, e.code(), e.getMessage()));
                }
            }
        }
        return results;
    }

    public CardLookupResult fetchCardStateForWorkpad(EffectiveConfig config, String cardId) {
        BoardContext context = boardContext(config);
        try {
            Map<String, Object> payload = cardWithComments(config, cardId, WORKPAD_COMMENT_ACTION_LIMIT);
            Optional<Card> card = normalize(payload, context, config);
            return card.<CardLookupResult>map(CardLookupResult.Found::new)
                    .orElseGet(() -> new CardLookupResult.Failed(
                            cardId, "trello_unknown_payload", "Card payload could not be normalized"));
        } catch (TrelloException e) {
            if (isNotFound(e)) {
                return new CardLookupResult.Missing(cardId);
            }
            return new CardLookupResult.Failed(cardId, e.code(), e.getMessage());
        }
    }

    private Map<String, Object> cardWithComments(EffectiveConfig config, String cardId, int actionLimit) {
        return cardWithComments(config, cardId, actionLimit, false);
    }

    private Map<String, Object> cardWithComments(
            EffectiveConfig config, String cardId, int actionLimit, boolean includePromptContext) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("fields", CARD_FIELDS);
        query.put("attachments", includePromptContext ? "true" : "false");
        if (includePromptContext) {
            query.put("attachment_fields", "name,url");
            query.put("checklists", "all");
            query.put("checklist_fields", "id,name");
            query.put("checkItem_fields", "id,name,state");
        }
        query.put("actions", "commentCard");
        query.put("actions_limit", Integer.toString(actionLimit));
        query.put(
                "action_fields",
                actionLimit == WORKPAD_COMMENT_ACTION_LIMIT ? COMMENT_ACTION_FIELDS_WITH_ID : COMMENT_ACTION_FIELDS);
        return getMap(config, "cards/" + encodeSegment(cardId), query);
    }

    private List<Card.Checklist> fetchChecklists(EffectiveConfig config, String cardId) {
        List<Map<String, Object>> payload = getList(
                config,
                "cards/" + encodeSegment(cardId) + "/checklists",
                Map.of("fields", "id,name", "checkItem_fields", "id,name,state"));
        return payload.stream().map(TrelloClient::checklist).toList();
    }

    private Map<String, Object> includeOlderWorkpadComment(
            EffectiveConfig config, String cardId, Map<String, Object> recentPayload) {
        List<Map<String, Object>> recentActions = actionMaps(recentPayload);
        if (hasWorkpadComment(recentActions) || recentActions.size() < RECENT_COMMENT_ACTION_LIMIT) {
            return recentPayload;
        }

        Map<String, Object> deepPayload;
        try {
            deepPayload = cardWithComments(config, cardId, WORKPAD_COMMENT_ACTION_LIMIT);
        } catch (TrelloException e) {
            if (isNotFound(e)) {
                throw e;
            }
            return recentPayload;
        }
        Optional<Map<String, Object>> workpad = actionMaps(deepPayload).stream()
                .filter(action -> commentText(action).startsWith(WORKPAD_MARKER))
                .findFirst();
        return workpad.map(existingWorkpad -> payloadWithWorkpadAction(recentPayload, recentActions, existingWorkpad))
                .orElse(recentPayload);
    }

    private static Map<String, Object> payloadWithWorkpadAction(
            Map<String, Object> recentPayload,
            List<Map<String, Object>> recentActions,
            Map<String, Object> existingWorkpad) {
        List<Map<String, Object>> mergedActions = new ArrayList<>();
        mergedActions.add(existingWorkpad);
        mergedActions.addAll(recentActions);
        Map<String, Object> mergedPayload = new LinkedHashMap<>(recentPayload);
        mergedPayload.put("actions", mergedActions);
        return mergedPayload;
    }

    private List<Card> enrichPrerequisites(
            EffectiveConfig config, List<Card> cards, boolean includeReferenceContext, CommentHints commentHints) {
        if (cards.isEmpty()) {
            return List.of();
        }
        List<PrerequisiteAnalysis> analyses = cards.stream()
                .map(card -> analyzePrerequisites(card, includeReferenceContext))
                .toList();
        Map<String, CardLookupResult> lookupResults = lookupReferencedCards(config, analyses);
        List<Card> enriched = new ArrayList<>();
        for (PrerequisiteAnalysis analysis : analyses) {
            String cardId = analysis.card().id();
            enriched.add(enrichPrerequisiteCard(
                    config,
                    analysis,
                    lookupResults,
                    commentHints.hasComments(cardId),
                    commentHints.rememberableActivity(cardId)));
        }
        return enriched;
    }

    private static PrerequisiteAnalysis analyzePrerequisites(Card card, boolean includeReferenceContext) {
        PrerequisitePlan plan = prerequisitePlan(card);
        Map<String, ReferencedText> promptReferences =
                includeReferenceContext ? promptReferenceTexts(card, plan) : Map.of();
        return new PrerequisiteAnalysis(card, plan, promptReferences);
    }

    private Map<String, CardLookupResult> lookupReferencedCards(
            EffectiveConfig config, List<PrerequisiteAnalysis> analyses) {
        List<String> lookupIds =
                analyses.stream().flatMap(TrelloClient::lookupIds).distinct().toList();
        return lookupIds.isEmpty() ? Map.of() : fetchCardStatesByIds(config, lookupIds);
    }

    private static Stream<String> lookupIds(PrerequisiteAnalysis analysis) {
        Stream<String> prerequisiteLookupIds = analysis.plan().items().stream()
                .map(TrelloChecklistClassifier.PrerequisiteItem::reference)
                .map(TrelloCardReference::lookupId);
        Stream<String> promptLookupIds = analysis.promptReferences().values().stream()
                .map(ReferencedText::reference)
                .map(TrelloCardReference::lookupId);
        return Stream.concat(prerequisiteLookupIds, promptLookupIds);
    }

    private Card enrichPrerequisiteCard(
            EffectiveConfig config,
            PrerequisiteAnalysis analysis,
            Map<String, CardLookupResult> lookupResults,
            boolean hasComments,
            @Nullable CommentActivity commentActivity) {
        Card card = analysis.card();
        ResolvedPrerequisites resolved = resolvePrerequisites(config, card, analysis.plan(), lookupResults);
        List<Card.TrelloReference> references = promptReferences(config, analysis.promptReferences(), lookupResults);
        Card enriched = card.withRelationships(card.checklists(), references, resolved.problems(), resolved.blockers());
        syncPrerequisiteWaitingFeedback(config, enriched, hasComments, commentActivity);
        return enriched;
    }

    private static PrerequisitePlan prerequisitePlan(Card card) {
        List<TrelloChecklistClassifier.PrerequisiteItem> items = new ArrayList<>();
        List<Card.PrerequisiteProblem> problems = new ArrayList<>();
        for (Card.Checklist checklist : card.checklists()) {
            TrelloChecklistClassifier.ChecklistAnalysis analysis = TrelloChecklistClassifier.analyze(checklist);
            items.addAll(analysis.prerequisites());
            problems.addAll(analysis.problems());
        }
        return new PrerequisitePlan(List.copyOf(items), List.copyOf(problems));
    }

    private ResolvedPrerequisites resolvePrerequisites(
            EffectiveConfig config, Card card, PrerequisitePlan plan, Map<String, CardLookupResult> lookupResults) {
        List<Card.PrerequisiteProblem> problems = new ArrayList<>(plan.problems());
        // Preserve prerequisite checklist order so generated blockers follow the operator-authored checklist.
        Map<String, BlockerRef> blockers = LinkedHashMap.newLinkedHashMap(
                plan.items().size() + (plan.problems().isEmpty() ? 0 : 1));
        boolean continueChecklistSync = true;
        for (TrelloChecklistClassifier.PrerequisiteItem item : plan.items()) {
            TrelloCardReference reference = item.reference();
            CardLookupResult result = lookupResults.get(reference.lookupId());
            BlockerRef blocker = blockerRef(config, card, reference, result, problems);
            blockers.putIfAbsent(blocker.id() == null ? reference.key() : blocker.id(), blocker);
            if (continueChecklistSync) {
                continueChecklistSync = syncPrerequisiteItem(config, card, item, result, problems);
            }
        }
        if (!plan.problems().isEmpty()) {
            String blockerId = "ambiguous-prerequisite:" + card.id();
            blockers.putIfAbsent(
                    blockerId, new BlockerRef(blockerId, "Ambiguous prerequisite checklist", null, card.cardUrl()));
        }
        return new ResolvedPrerequisites(List.copyOf(problems), List.copyOf(blockers.values()));
    }

    private BlockerRef blockerRef(
            EffectiveConfig config,
            Card card,
            TrelloCardReference reference,
            CardLookupResult result,
            List<Card.PrerequisiteProblem> problems) {
        if (result instanceof CardLookupResult.Found found) {
            Card blocker = found.card();
            if (Objects.equals(card.id(), blocker.id())) {
                problems.add(new Card.PrerequisiteProblem(
                        "trello_prerequisite_self_reference",
                        "A Trello card cannot use itself as a prerequisite.",
                        null));
                return unresolvedBlocker(reference, "Self prerequisite");
            }
            if (isCrossBoard(config, blocker)) {
                problems.add(new Card.PrerequisiteProblem(
                        "trello_prerequisite_cross_board",
                        "A prerequisite card is outside the configured Trello board.",
                        null));
                return unresolvedBlocker(reference, "Unsupported cross-board prerequisite");
            }
            return new BlockerRef(blocker.id(), blocker.identifier(), blocker.state(), blocker.cardUrl());
        }
        if (result instanceof CardLookupResult.Failed failed) {
            problems.add(
                    new Card.PrerequisiteProblem(failed.code(), "Could not resolve a prerequisite Trello card.", null));
            return unresolvedBlocker(reference, "Unresolved prerequisite");
        }
        problems.add(new Card.PrerequisiteProblem(
                "trello_prerequisite_missing", "A prerequisite Trello card is missing or inaccessible.", null));
        return unresolvedBlocker(reference, "Missing prerequisite");
    }

    private static BlockerRef unresolvedBlocker(TrelloCardReference reference, String identifier) {
        return new BlockerRef(reference.lookupId(), identifier, null, reference.url());
    }

    private boolean syncPrerequisiteItem(
            EffectiveConfig config,
            Card card,
            TrelloChecklistClassifier.PrerequisiteItem item,
            CardLookupResult result,
            List<Card.PrerequisiteProblem> problems) {
        if (blank(item.item().id())) {
            return true;
        }
        boolean targetComplete = isResolvedTerminal(config, card, result);
        if (item.item().complete() == targetComplete) {
            return true;
        }
        try {
            updateCheckItemState(config, card.id(), item.item().id(), targetComplete);
            return true;
        } catch (RuntimeException e) {
            problems.add(new Card.PrerequisiteProblem(
                    "trello_prerequisite_checklist_sync_failed",
                    "Could not update a prerequisite checklist item.",
                    item.checklist().name()));
            LOG.warnf(
                    "card_id=%s checklist_id=%s check_item_id=%s prerequisite_sync=failed reason=%s",
                    card.id(), item.checklist().id(), item.item().id(), e.getMessage());
            return false;
        }
    }

    private boolean isResolvedTerminal(EffectiveConfig config, Card currentCard, CardLookupResult result) {
        if (!(result instanceof CardLookupResult.Found found)) {
            return false;
        }
        Card prerequisite = found.card();
        return isSupportedPrerequisite(config, currentCard, prerequisite) && isTerminal(prerequisite, config);
    }

    private static boolean isSupportedPrerequisite(EffectiveConfig config, Card currentCard, Card prerequisite) {
        return !Objects.equals(currentCard.id(), prerequisite.id()) && isOnConfiguredBoard(config, prerequisite);
    }

    private static boolean isOnConfiguredBoard(EffectiveConfig config, Card card) {
        return card.boardId() == null
                || Objects.equals(card.boardId(), config.tracker().resolvedBoardId());
    }

    private static boolean isCrossBoard(EffectiveConfig config, Card card) {
        return card.boardId() != null
                && !Objects.equals(card.boardId(), config.tracker().resolvedBoardId());
    }

    private List<Card.TrelloReference> promptReferences(
            EffectiveConfig config,
            Map<String, ReferencedText> references,
            Map<String, CardLookupResult> lookupResults) {
        if (references.isEmpty()) {
            return List.of();
        }
        return references.values().stream()
                .map(reference -> promptReference(
                        config,
                        reference,
                        lookupResults.get(reference.reference().lookupId())))
                .toList();
    }

    private static Map<String, ReferencedText> promptReferenceTexts(Card card, PrerequisitePlan plan) {
        var references = new ReferenceAccumulator();
        references.add("title", card.title());
        references.add("description", card.description());
        for (Card.Checklist checklist : card.checklists()) {
            references.addChecklist(checklist);
        }
        for (Card.Comment comment : card.comments()) {
            references.add("comment", comment.text());
        }
        for (Card.Attachment attachment : card.attachments()) {
            references.addAttachment(attachment);
        }
        for (TrelloChecklistClassifier.PrerequisiteItem item : plan.items()) {
            references.addPrerequisite(item.reference());
        }
        return references.asMap();
    }

    private static Card.TrelloReference promptReference(
            EffectiveConfig config, ReferencedText reference, CardLookupResult result) {
        if (result instanceof CardLookupResult.Found found) {
            Card card = found.card();
            boolean crossBoard = card.boardId() != null
                    && !Objects.equals(card.boardId(), config.tracker().resolvedBoardId());
            Boolean terminal = crossBoard ? null : isTerminal(card, config);
            String status = terminal == null ? "unsupported_cross_board" : "found";
            return new Card.TrelloReference(
                    reference.source(),
                    reference.text(),
                    reference.reference().lookupId(),
                    card.identifier(),
                    card.title(),
                    card.state(),
                    card.cardUrl(),
                    status,
                    terminal);
        }
        if (result instanceof CardLookupResult.Failed failed) {
            return new Card.TrelloReference(
                    reference.source(),
                    reference.text(),
                    reference.reference().lookupId(),
                    null,
                    null,
                    null,
                    reference.reference().url(),
                    failed.code(),
                    null);
        }
        return new Card.TrelloReference(
                reference.source(),
                reference.text(),
                reference.reference().lookupId(),
                null,
                null,
                null,
                reference.reference().url(),
                "missing",
                null);
    }

    private void syncPrerequisiteWaitingFeedback(
            EffectiveConfig config, Card card, boolean hasComments, @Nullable CommentActivity commentActivity) {
        if (!config.tracker().blockerEnforcedStates().contains(StateNames.normalize(card.state()))) {
            return;
        }
        boolean waiting = card.blockedBy().stream()
                .anyMatch(blocker -> blocker.state() == null
                        || !config.tracker().terminalStates().contains(StateNames.normalize(blocker.state())));
        if (!waiting && card.prerequisiteProblems().isEmpty()) {
            // A card without comments cannot carry a managed status comment to clear.
            if (hasComments) {
                clearPrerequisiteWaitingComment(config, card, commentActivity);
            }
        } else if (waiting || !card.prerequisiteProblems().isEmpty()) {
            upsertPrerequisiteWaitingComment(config, card, commentActivity, prerequisiteWaitingText(card));
        }
    }

    private void upsertPrerequisiteWaitingComment(
            EffectiveConfig config, Card card, @Nullable CommentActivity commentActivity, String text) {
        try {
            prerequisiteWaitingComment(config, card, commentActivity)
                    .ifPresentOrElse(
                            comment -> updateOrCreatePrerequisiteWaitingComment(config, card, comment, text),
                            () -> writePrerequisiteStatus(config, card, () -> addComment(config, card.id(), text)));
        } catch (RuntimeException e) {
            LOG.warnf("card_id=%s prerequisite_waiting_comment=failed reason=%s", card.id(), e.getMessage());
        }
    }

    private void updateOrCreatePrerequisiteWaitingComment(
            EffectiveConfig config, Card card, Card.Comment existing, String text) {
        // Ignoring the footer keeps an unchanged legacy status from being rewritten on every poll.
        if (SymphonyCommentFooter.sameBody(text, existing.text())) {
            return;
        }
        if (blank(existing.id())) {
            writePrerequisiteStatus(config, card, () -> addComment(config, card.id(), text));
            return;
        }
        writePrerequisiteStatus(config, card, () -> updateComment(config, existing.id(), text));
    }

    private void clearPrerequisiteWaitingComment(
            EffectiveConfig config, Card card, @Nullable CommentActivity commentActivity) {
        try {
            Optional<Card.Comment> existing = prerequisiteWaitingComment(config, card, commentActivity);
            String text = resolvedPrerequisiteStatusText();
            existing.filter(comment -> !blank(comment.id()))
                    // Ignoring the footer keeps an unchanged legacy status from being rewritten on every poll.
                    .filter(comment -> !SymphonyCommentFooter.sameBody(text, comment.text()))
                    .ifPresent(comment ->
                            writePrerequisiteStatus(config, card, () -> updateComment(config, comment.id(), text)));
        } catch (RuntimeException e) {
            LOG.warnf("card_id=%s prerequisite_waiting_comment_clear=failed reason=%s", card.id(), e.getMessage());
        }
    }

    /// Forgets the remembered status lookup before the write, so a failed or partial write also
    /// makes the next poll read the comment again.
    private void writePrerequisiteStatus(EffectiveConfig config, Card card, Runnable write) {
        prerequisiteStatusMemo.forget(prerequisiteStatusKey(config, card));
        write.run();
    }

    private Optional<Card.Comment> prerequisiteWaitingComment(
            EffectiveConfig config, Card card, @Nullable CommentActivity commentActivity) {
        return prerequisiteStatusMemo.find(
                prerequisiteStatusKey(config, card),
                commentActivity,
                () -> fetchPrerequisiteWaitingComment(config, card.id()));
    }

    private static CardKey prerequisiteStatusKey(EffectiveConfig config, Card card) {
        // Normalization requires the payload's resolved board ID, including after a target reload.
        TrackerTarget target = TrackerTarget.from(
                config.tracker().kind(), config.tracker().endpoint(), Objects.requireNonNull(card.boardId()));
        return new CardKey(target, card.id());
    }

    private Optional<Card.Comment> fetchPrerequisiteWaitingComment(EffectiveConfig config, String cardId) {
        Map<String, Object> payload = getMap(
                config,
                "cards/" + encodeSegment(cardId),
                Map.of(
                        "fields",
                        CARD_FIELDS,
                        "attachments",
                        "false",
                        "actions",
                        "commentCard",
                        "actions_limit",
                        Integer.toString(WORKPAD_COMMENT_ACTION_LIMIT),
                        "action_fields",
                        COMMENT_ACTION_FIELDS_WITH_ID));
        return comments(payload).stream()
                .filter(comment -> isManagedPrerequisiteStatusComment(comment.text()))
                .findFirst();
    }

    private static boolean isManagedPrerequisiteStatusComment(String text) {
        return text != null
                && (text.startsWith(PREREQUISITE_STATUS_COMMENT_MARKER) || text.startsWith(WAITING_COMMENT_MARKER));
    }

    private static String prerequisiteWaitingText(Card card) {
        List<String> lines = new ArrayList<>(List.of(
                PREREQUISITE_STATUS_COMMENT_MARKER,
                "",
                "Status: waiting for prerequisites.",
                "",
                "Symphony has not started this Trello card because prerequisite checklists are not resolved."));
        if (!card.blockedBy().isEmpty()) {
            lines.add("");
            lines.add("Waiting for:");
            for (BlockerRef blocker : card.blockedBy()) {
                lines.add("- " + waitingBlockerText(blocker));
            }
        }
        if (!card.prerequisiteProblems().isEmpty()) {
            lines.add("");
            lines.add("Checklist cleanup needed:");
            for (Card.PrerequisiteProblem problem : card.prerequisiteProblems()) {
                lines.add("- " + problem.message()
                        + (blank(problem.checklist()) ? "" : " Checklist: " + problem.checklist() + "."));
            }
        }
        lines.add("");
        lines.add(
                "Fix by making prerequisite checklist items exactly one bare Trello card reference each, moving notes to a separate checklist, or writing non-prerequisite Trello references as Markdown links.");
        return SymphonyCommentFooter.append(String.join("\n", lines));
    }

    private static String resolvedPrerequisiteStatusText() {
        return SymphonyCommentFooter.append(String.join(
                "\n",
                PREREQUISITE_STATUS_COMMENT_MARKER,
                "",
                "Status: prerequisites resolved.",
                "",
                "Symphony may start this Trello card when other dispatch rules allow."));
    }

    private static String waitingBlockerText(BlockerRef blocker) {
        String identifier = blank(blocker.identifier()) ? blocker.id() : blocker.identifier();
        String state = blank(blocker.state()) ? "unresolved" : blocker.state();
        return identifier + " (" + state + ")";
    }

    private Map<String, Object> updateCheckItemState(
            EffectiveConfig config, String cardId, String checkItemId, boolean complete) {
        return putMap(
                config,
                "cards/" + encodeSegment(cardId) + "/checkItem/" + encodeSegment(checkItemId),
                Map.of("state", complete ? "complete" : "incomplete"));
    }

    private static boolean hasWorkpadComment(List<Map<String, Object>> actions) {
        return actions.stream().anyMatch(action -> commentText(action).startsWith(WORKPAD_MARKER));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> actionMaps(Map<String, Object> payload) {
        Object actions = payload.get("actions");
        if (!(actions instanceof List<?> actionList)) {
            return List.of();
        }
        return actionList.stream()
                .filter(Map.class::isInstance)
                .map(action -> (Map<String, Object>) action)
                .toList();
    }

    public static boolean isActive(Card card, EffectiveConfig config) {
        if (card.closed() || Boolean.TRUE.equals(card.listClosed()) || Boolean.TRUE.equals(card.boardClosed())) {
            return false;
        }
        if (card.boardId() != null
                && !Objects.equals(card.boardId(), config.tracker().resolvedBoardId())) {
            return false;
        }
        return isActiveList(config, card.listId(), card.state());
    }

    /// Whether Symphony dispatches cards from this open board list under the tracker configuration.
    public static boolean isActiveList(EffectiveConfig config, BoardList list) {
        return isActiveList(config, list.id(), list.name());
    }

    private static boolean isActiveList(EffectiveConfig config, @Nullable String listId, String state) {
        if (listId != null && !config.tracker().activeListIds().isEmpty()) {
            return config.tracker().activeListIds().contains(listId);
        }
        return config.tracker().activeStates().stream()
                .map(StateNames::normalize)
                .anyMatch(StateNames.normalize(state)::equals);
    }

    public static boolean isTerminal(Card card, EffectiveConfig config) {
        return isTerminalList(config, isOpenListBacked(card) ? card.listId() : null, card.state());
    }

    /// Whether cards in this open board list count as finished under the tracker configuration.
    public static boolean isTerminalList(EffectiveConfig config, BoardList list) {
        return isTerminalList(config, list.id(), list.name());
    }

    private static boolean isTerminalList(EffectiveConfig config, @Nullable String listId, String state) {
        if (listId != null && !config.tracker().terminalListIds().isEmpty()) {
            return config.tracker().terminalListIds().contains(listId);
        }
        return config.tracker().terminalStates().contains(StateNames.normalize(state));
    }

    private static boolean isOpenListBacked(Card card) {
        return "list".equals(card.stateSource())
                && !card.closed()
                && !Boolean.TRUE.equals(card.listClosed())
                && !Boolean.TRUE.equals(card.boardClosed());
    }

    public static Comparator<Card> dispatchComparator(EffectiveConfig config) {
        return dispatchComparator(config, Map.of());
    }

    public static Comparator<Card> dispatchComparator(EffectiveConfig config, Map<String, Integer> priorityOverrides) {
        return Comparator.comparingInt((Card card) -> activeOrder(card, config))
                .thenComparingInt(card -> dispatchPriority(priorityOverrides, card))
                .thenComparing(card -> card.position() == null ? BigDecimal.valueOf(Long.MAX_VALUE) : card.position())
                .thenComparing(card -> card.createdAt() == null ? Instant.MAX : card.createdAt())
                .thenComparing(Card::identifier);
    }

    private static int dispatchPriority(Map<String, Integer> priorityOverrides, Card card) {
        Integer override = priorityOverrides.get(card.id());
        if (override != null) {
            return override;
        }
        Integer priority = card.priority();
        return priority == null ? Integer.MAX_VALUE : priority;
    }

    private static int activeOrder(Card card, EffectiveConfig config) {
        if (card.listId() != null && !config.tracker().activeListIds().isEmpty()) {
            int index = config.tracker().activeListIds().indexOf(card.listId());
            return index < 0
                    ? Integer.MAX_VALUE
                    : config.tracker().activeListIds().size() - 1 - index;
        }
        List<String> active = config.tracker().activeStates().stream()
                .map(StateNames::normalize)
                .toList();
        int index = active.indexOf(StateNames.normalize(card.state()));
        return index < 0 ? Integer.MAX_VALUE : active.size() - 1 - index;
    }

    private BoardContext boardContext(EffectiveConfig config) {
        Map<String, Object> board = getMap(
                config, "boards/" + encodeSegment(config.tracker().boardId()), Map.of("fields", "id,name,closed"));
        String boardId = requiredString(board, "id", "trello_unknown_payload");
        boolean boardClosed = bool(board.get("closed"));
        return BoardContext.of(boardId, boardClosed, fetchBoardLists(config.withResolvedBoardId(boardId)));
    }

    public List<BoardList> fetchBoardLists(EffectiveConfig config) {
        String boardId = config.tracker().resolvedBoardId();
        return getList(
                        config,
                        "boards/" + encodeSegment(boardId) + "/lists",
                        Map.of("filter", "all", "fields", "id,name,closed,pos"))
                .stream()
                .map(this::toList)
                .toList();
    }

    /// One card, looked up by id or short link, with its recent comments, checklists, and URL
    /// attachments. The card keeps its own board id, so a caller can refuse a card that belongs to
    /// another board.
    public CardLookupResult fetchCardDetails(EffectiveConfig config, String cardIdOrShortLink) {
        return fetchCardStatesByIds(config, List.of(cardIdOrShortLink), true).get(cardIdOrShortLink);
    }

    /// Archives a card. Trello keeps archived cards and can restore them, so this is not a delete.
    public Map<String, Object> archiveCard(EffectiveConfig config, String cardId) {
        return putMap(config, "cards/" + encodeSegment(cardId), Map.of("closed", "true"));
    }

    public Map<String, Object> addComment(EffectiveConfig config, String cardId, String text) {
        return postMap(config, "cards/" + encodeSegment(cardId) + "/actions/comments", Map.of("text", text));
    }

    public Map<String, Object> updateComment(EffectiveConfig config, String actionId, String text) {
        return putMap(config, "actions/" + encodeSegment(actionId) + "/text", Map.of("value", text));
    }

    public Map<String, Object> deleteComment(EffectiveConfig config, String actionId) {
        return request("DELETE", config, "actions/" + encodeSegment(actionId), Map.of(), MAP_TYPE, false);
    }

    public Map<String, Object> moveCardToList(EffectiveConfig config, String cardId, String listId) {
        return putMap(config, "cards/" + encodeSegment(cardId) + "/idList", Map.of("value", listId));
    }

    public ChecklistItemWrite upsertChecklistItem(
            EffectiveConfig config, String cardId, String checklistName, String itemName, boolean complete) {
        Card.Checklist checklist = singleChecklistByName(fetchChecklists(config, cardId), checklistName);
        if (checklist == null) {
            checklist = createChecklist(config, cardId, checklistName);
        }

        Card.ChecklistItem item = singleCheckItemByName(checklist, itemName);
        if (item == null) {
            return createCheckItem(config, checklist, itemName, complete);
        }
        if (item.complete() == complete) {
            return new ChecklistItemWrite(checklist.id(), item.id(), complete, ChecklistItemWrite.Status.UNCHANGED);
        }
        updateCheckItemState(config, cardId, item.id(), complete);
        return new ChecklistItemWrite(checklist.id(), item.id(), complete, ChecklistItemWrite.Status.UPDATED);
    }

    /// Adds an unchecked item when the named checklist does not hold it yet. An existing item keeps
    /// its state, because prerequisite sync owns the checkmark of a prerequisite item.
    public ChecklistItemWrite addChecklistItemIfMissing(
            EffectiveConfig config, String cardId, String checklistName, String itemName) {
        Card.Checklist checklist = singleChecklistByName(fetchChecklists(config, cardId), checklistName);
        if (checklist == null) {
            checklist = createChecklist(config, cardId, checklistName);
        }
        Card.ChecklistItem item = singleCheckItemByName(checklist, itemName);
        if (item != null) {
            return new ChecklistItemWrite(
                    checklist.id(), item.id(), item.complete(), ChecklistItemWrite.Status.UNCHANGED);
        }
        return createCheckItem(config, checklist, itemName, false);
    }

    private ChecklistItemWrite createCheckItem(
            EffectiveConfig config, Card.Checklist checklist, String itemName, boolean complete) {
        // Preserve query parameter order for deterministic request logs and tests.
        Map<String, String> query = new LinkedHashMap<>();
        query.put("name", itemName);
        query.put("checked", Boolean.toString(complete));
        Map<String, Object> created =
                postMap(config, "checklists/" + encodeSegment(checklist.id()) + "/checkItems", query);
        return new ChecklistItemWrite(
                checklist.id(),
                requiredString(created, "id", "trello_unknown_payload"),
                complete,
                ChecklistItemWrite.Status.CREATED);
    }

    public UrlAttachmentWrite addUrlAttachment(EffectiveConfig config, String cardId, String url, String name) {
        // Keep the URL first so request logs mirror the documented Trello attachment call.
        Map<String, String> query = new LinkedHashMap<>();
        query.put("url", url);
        if (!blank(name)) {
            query.put("name", name);
        }
        JsonNode created = postJson(config, "cards/" + encodeSegment(cardId) + "/attachments", query);
        return new UrlAttachmentWrite(attachmentId(created));
    }

    /// Open cards on the configured board with the fields the follow-up card tool needs to find
    /// cards it created earlier. One request covers the whole board.
    public List<BoardCard> fetchOpenBoardCards(EffectiveConfig config) {
        return getList(
                        config,
                        "boards/" + encodeSegment(config.tracker().resolvedBoardId()) + "/cards/open",
                        Map.of("fields", BOARD_CARD_FIELDS))
                .stream()
                .map(TrelloClient::boardCard)
                .toList();
    }

    /// The archived card on the configured board that a card link names. Returns empty for an open
    /// card, a card on another board, and a card that is deleted or that the token cannot read. Any
    /// other failure is thrown, because the card may still exist.
    public Optional<BoardCard> fetchArchivedBoardCard(EffectiveConfig config, String linkedCardId) {
        Map<String, Object> payload;
        try {
            payload = getMap(
                    config,
                    "cards/" + encodeSegment(linkedCardId),
                    Map.of("fields", BOARD_CARD_FIELDS + ",idBoard,closed"));
        } catch (TrelloException e) {
            if (isNotReadable(e)) {
                return Optional.empty();
            }
            throw e;
        }
        boolean archivedOnBoard = bool(payload.get("closed"))
                && Objects.equals(
                        string(payload.get("idBoard")), config.tracker().resolvedBoardId());
        return archivedOnBoard ? Optional.of(boardCard(payload)) : Optional.empty();
    }

    private static BoardCard boardCard(Map<String, Object> payload) {
        return new BoardCard(
                requiredString(payload, "id", "trello_unknown_payload"),
                Strings.nullToEmpty(string(payload.get("shortLink"))),
                Strings.nullToEmpty(string(payload.get("name"))),
                Strings.nullToEmpty(string(payload.get("desc"))),
                string(payload.get("idList")),
                stringList(payload.get("idLabels")));
    }

    public List<BoardLabel> fetchBoardLabels(EffectiveConfig config) {
        return getList(
                        config,
                        "boards/" + encodeSegment(config.tracker().resolvedBoardId()) + "/labels",
                        Map.of("fields", "id,name", "limit", Integer.toString(BOARD_LABEL_LIMIT)))
                .stream()
                .map(payload -> new BoardLabel(
                        requiredString(payload, "id", "trello_unknown_payload"),
                        Strings.nullToEmpty(string(payload.get("name")))))
                .toList();
    }

    public BoardLabel createBoardLabel(EffectiveConfig config, String name, String color) {
        // Preserve query parameter order for deterministic request logs and tests.
        Map<String, String> query = new LinkedHashMap<>();
        query.put("idBoard", config.tracker().resolvedBoardId());
        query.put("name", name);
        query.put("color", color);
        Map<String, Object> created = postMap(config, "labels", query);
        return new BoardLabel(requiredString(created, "id", "trello_unknown_payload"), name);
    }

    public void addLabelToCard(EffectiveConfig config, String cardId, String labelId) {
        requestBody("POST", config, "cards/" + encodeSegment(cardId) + "/idLabels", Map.of("value", labelId), false);
    }

    public CreatedCard createCard(
            EffectiveConfig config, String listId, String name, String description, List<String> labelIds) {
        // Preserve query parameter order for deterministic request logs and tests.
        Map<String, String> query = new LinkedHashMap<>();
        query.put("idList", listId);
        query.put("name", name);
        query.put("desc", description);
        query.put("pos", "bottom");
        if (!labelIds.isEmpty()) {
            query.put("idLabels", String.join(",", labelIds));
        }
        Map<String, Object> created = postMap(config, "cards", query);
        return new CreatedCard(
                requiredString(created, "id", "trello_unknown_payload"),
                requiredString(created, "shortLink", "trello_unknown_payload"));
    }

    public List<LinkAttachment> fetchLinkAttachments(EffectiveConfig config, String cardId) {
        return getList(config, "cards/" + encodeSegment(cardId) + "/attachments", Map.of("fields", "name,url")).stream()
                .map(payload -> new LinkAttachment(
                        Strings.nullToEmpty(string(payload.get("name"))),
                        Strings.nullToEmpty(string(payload.get("url")))))
                .filter(attachment -> !attachment.url().isBlank())
                .toList();
    }

    /// Explains why adding an exact card reference to the named checklist would break the
    /// prerequisite checklist convention, or returns empty when the checklist is missing, empty,
    /// or already holds only exact prerequisite references. `cardRole` names the checked card in
    /// the message, such as `current card`.
    public Optional<String> prerequisiteChecklistConflict(
            EffectiveConfig config, String cardId, String cardRole, String checklistName) {
        List<Card.Checklist> matches = fetchChecklists(config, cardId).stream()
                .filter(checklist -> Objects.equals(checklist.name(), checklistName))
                .toList();
        if (matches.size() > 1) {
            return Optional.of("More than one checklist on the " + cardRole + " is named " + checklistName + ".");
        }
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        Card.Checklist checklist = matches.getFirst();
        TrelloChecklistClassifier.ChecklistAnalysis analysis = TrelloChecklistClassifier.analyze(checklist);
        boolean hasNonBlankItem = checklist.items().stream()
                .anyMatch(item -> !Strings.nullToEmpty(item.text()).isBlank());
        boolean onlyExactReferences = analysis.problems().isEmpty()
                && (!hasNonBlankItem || !analysis.prerequisites().isEmpty());
        return onlyExactReferences
                ? Optional.empty()
                : Optional.of("The " + cardRole + "'s " + checklistName
                        + " checklist holds notes or links that are not exact card references, so adding a"
                        + " prerequisite to it would make it ambiguous.");
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .map(TrelloClient::string)
                .filter(item -> !blank(item))
                .toList();
    }

    private Card.Checklist createChecklist(EffectiveConfig config, String cardId, String checklistName) {
        Map<String, Object> created =
                postMap(config, "cards/" + encodeSegment(cardId) + "/checklists", Map.of("name", checklistName));
        return new Card.Checklist(requiredString(created, "id", "trello_unknown_payload"), checklistName, List.of());
    }

    private static Card.Checklist singleChecklistByName(List<Card.Checklist> checklists, String checklistName) {
        return singleMatching(
                checklists,
                checklist -> Objects.equals(checklist.name(), checklistName),
                "trello_checklist_ambiguous",
                "Multiple Trello checklists match the requested checklist_name.");
    }

    private static Card.ChecklistItem singleCheckItemByName(Card.Checklist checklist, String itemName) {
        return singleMatching(
                checklist.items(),
                item -> Objects.equals(item.text(), itemName),
                "trello_check_item_ambiguous",
                "Multiple Trello checklist items match the requested item_name.");
    }

    private static <T> T singleMatching(
            List<T> values, Predicate<? super T> predicate, String duplicateCode, String duplicateMessage) {
        List<T> matches = values.stream().filter(predicate).limit(2).toList();
        return switch (matches.size()) {
            case 0 -> null;
            case 1 -> matches.getFirst();
            default -> throw new TrelloException(duplicateCode, duplicateMessage);
        };
    }

    private static List<BoardList> openInProgressLists(BoardContext context, String inProgressState) {
        String normalizedName = StateNames.normalize(inProgressState);
        List<BoardList> matches = context.lists().values().stream()
                .filter(list -> !list.closed())
                .filter(list -> StateNames.normalize(list.name()).equals(normalizedName))
                .toList();
        if (matches.isEmpty()) {
            throw new TrelloException(
                    "trello_in_progress_list_not_found",
                    "Configured in-progress list was not found on the Trello board");
        }
        return matches;
    }

    private static BoardList pickupTarget(EffectiveConfig config, List<BoardList> matches, String inProgressState) {
        if (matches.size() == 1) {
            return matches.getFirst();
        }
        List<BoardList> activeMatches = matches.stream()
                .filter(list -> config.tracker().activeListIds().contains(list.id()))
                .toList();
        if (activeMatches.size() == 1) {
            return activeMatches.getFirst();
        }
        throw new TrelloException(
                "trello_in_progress_list_ambiguous",
                "Configured in-progress list '" + inProgressState
                        + "' matches multiple open Trello lists. Rename the duplicate lists or configure exactly one matching ID in tracker.active_list_ids.");
    }

    private static boolean shouldMoveBeforeDispatch(EffectiveConfig config, Card card, BoardList target) {
        if (card.listId() != null && !config.tracker().activeListIds().isEmpty()) {
            int currentIndex = config.tracker().activeListIds().indexOf(card.listId());
            int targetIndex = config.tracker().activeListIds().indexOf(target.id());
            return currentIndex >= 0 && targetIndex >= 0 && currentIndex < targetIndex;
        }
        List<String> active = config.tracker().activeStates().stream()
                .map(StateNames::normalize)
                .toList();
        int currentIndex = active.indexOf(StateNames.normalize(card.state()));
        int targetIndex = active.indexOf(StateNames.normalize(target.name()));
        return currentIndex >= 0 && targetIndex >= 0 && currentIndex < targetIndex;
    }

    private static Optional<BoardList> releaseTarget(
            EffectiveConfig config, Card card, Card dispatchSource, BoardContext context) {
        if (hasDispatchSource(config, dispatchSource)) {
            return releaseTargetFromDispatchSource(config, card, dispatchSource, context);
        }
        return releaseTarget(config, card, context);
    }

    private static Optional<BoardList> releaseTargetFromDispatchSource(
            EffectiveConfig config, Card card, Card dispatchSource, BoardContext context) {
        if (dispatchSource.listId() != null) {
            return Optional.ofNullable(context.lists().get(dispatchSource.listId()))
                    .filter(list -> !list.closed())
                    .filter(list -> !Objects.equals(list.id(), card.listId()))
                    .filter(list -> isDispatchSourceList(config, dispatchSource, list));
        }
        String sourceState = StateNames.normalize(dispatchSource.state());
        if (!isActiveState(config, sourceState)) {
            return Optional.empty();
        }
        return context.lists().values().stream()
                .filter(list -> !list.closed())
                .filter(list -> sourceState.equals(StateNames.normalize(list.name())))
                .findAny();
    }

    private static boolean hasDispatchSource(EffectiveConfig config, Card dispatchSource) {
        String sourceState = StateNames.normalize(dispatchSource.state());
        if (StateNames.normalize(config.tracker().inProgressState()).equals(sourceState)) {
            return false;
        }
        return config.tracker().activeListIds().contains(dispatchSource.listId()) || isActiveState(config, sourceState);
    }

    private static boolean isDispatchSourceList(EffectiveConfig config, Card dispatchSource, BoardList list) {
        if (!config.tracker().activeListIds().isEmpty()) {
            return config.tracker().activeListIds().contains(list.id());
        }
        return isActiveState(config, StateNames.normalize(dispatchSource.state()));
    }

    private static boolean isActiveState(EffectiveConfig config, String normalizedState) {
        return config.tracker().activeStates().stream()
                .map(StateNames::normalize)
                .anyMatch(normalizedState::equals);
    }

    private static Optional<BoardList> releaseTarget(EffectiveConfig config, Card card, BoardContext context) {
        if (card.listId() != null && !config.tracker().activeListIds().isEmpty()) {
            int currentIndex = config.tracker().activeListIds().indexOf(card.listId());
            if (currentIndex > 0) {
                return Optional.ofNullable(context.lists()
                                .get(config.tracker().activeListIds().get(currentIndex - 1)))
                        .filter(list -> !list.closed());
            }
        }

        List<String> active = config.tracker().activeStates().stream()
                .map(StateNames::normalize)
                .toList();
        int inProgressIndex =
                active.indexOf(StateNames.normalize(config.tracker().inProgressState()));
        if (inProgressIndex <= 0) {
            return Optional.empty();
        }
        Set<String> targetNames = Set.of(active.get(inProgressIndex - 1));
        return context.lists().values().stream()
                .filter(list -> !list.closed())
                .filter(list -> targetNames.contains(StateNames.normalize(list.name())))
                .findAny();
    }

    /// Maps one card of a board fetch and skips it when its payload is malformed, so one card cannot stop
    /// the fetch for the whole board. It covers no request, so a failed request still fails the fetch.
    private static Optional<Card> normalizeOrSkip(
            Map<String, Object> payload, BoardContext context, EffectiveConfig config) {
        try {
            return normalize(payload, context, config);
        } catch (TrelloException e) {
            if (!"trello_unknown_payload".equals(e.code())) {
                throw e;
            }
            LOG.warnf("trello_card outcome=skipped reason=%s card_id=%s", e.code(), string(payload.get("id")));
            return Optional.empty();
        }
    }

    /// Maps one Trello card payload, as Jackson parses it from a card response, to a [Card]. It sends no
    /// request, so a test in this package can map a parsed payload without HTTP.
    static Optional<Card> normalize(Map<String, Object> payload, BoardContext context, EffectiveConfig config) {
        String id = string(payload.get("id"));
        String name = string(payload.get("name"));
        String boardId = string(payload.get("idBoard"));
        String listId = string(payload.get("idList"));
        if (blank(id) || blank(name) || blank(boardId)) {
            LOG.warnf("trello_card outcome=skipped reason=missing_required_fields card_id=%s", id);
            return Optional.empty();
        }
        BoardList list = listId == null ? null : context.lists().get(listId);
        boolean cardClosed = bool(payload.get("closed"));
        String state;
        String source;
        if (context.boardClosed()) {
            state = "ArchivedBoard";
            source = "board_closed";
        } else if (cardClosed) {
            state = "Archived";
            source = "card_closed";
        } else if (list != null && list.closed()) {
            state = "ArchivedList";
            source = "list_closed";
        } else if (list != null) {
            state = list.name();
            source = "list";
        } else {
            state = "Unknown";
            source = "unknown";
        }

        List<String> labels = labels(payload);
        Integer priority = labels.stream()
                .map(label -> config.tracker().priorityLabels().get(StateNames.normalize(label)))
                .filter(Objects::nonNull)
                .min(Integer::compareTo)
                .orElse(null);

        return Optional.of(new Card(
                id,
                identifier(config, payload),
                name,
                string(payload.get("desc")),
                priority,
                state,
                source,
                listId,
                list == null ? null : list.name(),
                list == null ? null : list.closed(),
                boardId,
                context.boardClosed(),
                cardClosed,
                integer(payload.get("idShort"), "idShort"),
                string(payload.get("shortLink")),
                string(payload.get("shortUrl")),
                null,
                string(payload.get("url")),
                labels,
                labelIds(payload),
                List.of(),
                checklists(payload),
                attachments(payload),
                List.of(),
                List.of(),
                List.<BlockerRef>of(),
                comments(payload),
                createdAtFromObjectId(id),
                instant(payload.get("dateLastActivity"), "dateLastActivity"),
                instant(payload.get("due"), "due"),
                nullableBool(payload.get("dueComplete")),
                decimal(payload.get("pos"), "pos")));
    }

    private static List<Card.Comment> comments(Map<String, Object> payload) {
        Object actions = payload.get("actions");
        if (!(actions instanceof List<?> actionList)) {
            return List.of();
        }
        return actionList.stream()
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .map(TrelloClient::comment)
                .flatMap(Optional::stream)
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static List<Card.Checklist> checklists(Map<String, Object> payload) {
        Object checklists = payload.get("checklists");
        if (!(checklists instanceof List<?> checklistList)) {
            return List.of();
        }
        return checklistList.stream()
                .filter(Map.class::isInstance)
                .map(checklist -> checklist((Map<String, Object>) checklist))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static Card.Checklist checklist(Map<String, Object> payload) {
        Object checkItems = payload.get("checkItems");
        List<Card.ChecklistItem> items = checkItems instanceof List<?> itemList
                ? itemList.stream()
                        .filter(Map.class::isInstance)
                        .map(item -> checklistItem((Map<String, Object>) item))
                        .toList()
                : List.of();
        return new Card.Checklist(string(payload.get("id")), string(payload.get("name")), items);
    }

    private static Card.ChecklistItem checklistItem(Map<String, Object> payload) {
        return new Card.ChecklistItem(
                string(payload.get("id")),
                string(payload.get("name")),
                "complete".equalsIgnoreCase(string(payload.get("state"))));
    }

    @SuppressWarnings("unchecked")
    private static List<Card.Attachment> attachments(Map<String, Object> payload) {
        Object attachments = payload.get("attachments");
        if (!(attachments instanceof List<?> attachmentList)) {
            return List.of();
        }
        return attachmentList.stream()
                .filter(Map.class::isInstance)
                .map(attachment -> attachment((Map<String, Object>) attachment))
                .toList();
    }

    private static Card.Attachment attachment(Map<String, Object> payload) {
        return new Card.Attachment(string(payload.get("id")), string(payload.get("name")), string(payload.get("url")));
    }

    private static Optional<Card.Comment> comment(Map<?, ?> action) {
        String text = commentText(action);
        if (blank(text)) {
            return Optional.empty();
        }
        return Optional.of(new Card.Comment(
                string(action.get("id")),
                text,
                commentAuthor(action.get("memberCreator")),
                instant(action.get("date"), "actions.date")));
    }

    private static String commentText(Map<?, ?> action) {
        Object data = action.get("data");
        if (!(data instanceof Map<?, ?> dataMap)) {
            return "";
        }
        String text = string(dataMap.get("text"));
        return Strings.nullToEmpty(text);
    }

    private static String commentAuthor(Object memberCreator) {
        if (!(memberCreator instanceof Map<?, ?> member)) {
            return null;
        }
        String fullName = string(member.get("fullName"));
        return blank(fullName) ? string(member.get("username")) : fullName;
    }

    private Map<String, Object> getMap(EffectiveConfig config, String path, Map<String, String> query) {
        return request("GET", config, path, query, MAP_TYPE, true);
    }

    private List<Map<String, Object>> getList(EffectiveConfig config, String path, Map<String, String> query) {
        List<Map<String, Object>> payload = request("GET", config, path, query, LIST_MAP_TYPE, true);
        if (payload.contains(null)) {
            throw new TrelloException(
                    "trello_unknown_payload", "cannot read Trello response list: expected non-null elements");
        }
        return payload;
    }

    private Map<String, Object> postMap(EffectiveConfig config, String path, Map<String, String> query) {
        // Do not automatically retry writes; a network failure after Trello applied a comment could duplicate it.
        return request("POST", config, path, query, MAP_TYPE, false);
    }

    private JsonNode postJson(EffectiveConfig config, String path, Map<String, String> query) {
        // Do not automatically retry writes; a network failure after Trello applied a write could duplicate it.
        String body = requestBody("POST", config, path, query, false);
        if (blank(body)) {
            throw new TrelloException("trello_unknown_payload", "Trello attachment payload is empty");
        }
        try {
            return json.readValue(body, JSON_TYPE);
        } catch (JacksonException e) {
            throw new TrelloException("trello_unknown_payload", "Trello attachment payload could not be parsed", e);
        }
    }

    private Map<String, Object> putMap(EffectiveConfig config, String path, Map<String, String> query) {
        return request("PUT", config, path, query, MAP_TYPE, false);
    }

    private <T> T request(
            String method,
            EffectiveConfig config,
            String path,
            Map<String, String> query,
            TypeReference<T> type,
            boolean retry) {
        String body = requestBody(method, config, path, query, retry);
        try {
            T payload = json.readValue(body, type);
            if (payload == null) {
                throw new TrelloException(
                        "trello_unknown_payload", "cannot read Trello response: expected a non-null object or list");
            }
            return payload;
        } catch (JacksonException e) {
            throw new TrelloException("trello_api_request", "Trello request failed", e);
        }
    }

    private String requestBody(
            String method, EffectiveConfig config, String path, Map<String, String> query, boolean retry) {
        URI uri = uri(config, path, query);
        int maxAttempts = retry ? Math.max(1, config.tracker().maxApiRetries() + 1) : 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                        .timeout(config.tracker().requestTimeout())
                        .header("Accept", "application/json")
                        .header("Authorization", authorization(config));
                HttpRequest request = switch (method) {
                    case "GET" -> builder.GET().build();
                    case "POST" ->
                        builder.POST(HttpRequest.BodyPublishers.noBody()).build();
                    case "PUT" ->
                        builder.PUT(HttpRequest.BodyPublishers.noBody()).build();
                    case "DELETE" -> builder.DELETE().build();
                    default -> throw new IllegalArgumentException("Unsupported Trello method: " + method);
                };
                HttpResponse<String> response = transport.send(request);
                if (isSuccessfulStatus(response.statusCode())) {
                    return response.body();
                }
                if (isRateLimited(response.statusCode())) {
                    Instant observedAt = clock.instant();
                    Optional<Duration> retryAfter = retryAfter(response, observedAt);
                    rateLimitPressure.record(observedAt, retryAfter);
                    LOG.warn(rateLimitWarning(config));
                    if (attempt < maxAttempts) {
                        sleep(backoff(config, attempt, retryAfter));
                        continue;
                    }
                }
                throw statusException(response.statusCode());
            } catch (IOException e) {
                if (attempt == maxAttempts) {
                    throw new TrelloException("trello_api_request", "Trello request failed", e);
                }
                sleep(backoff(config, attempt, Optional.empty()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TrelloException("trello_api_request", "Trello request interrupted", e);
            }
        }
        throw new TrelloException("trello_api_request", "Trello request failed after retries");
    }

    private static TrelloException statusException(int statusCode) {
        if (isRateLimited(statusCode)) {
            return new TrelloException("trello_api_rate_limited", "Trello rate limit exceeded", statusCode);
        }
        Status status = Status.fromStatusCode(statusCode);
        if (status == null) {
            return new TrelloException("trello_api_status", "Trello returned HTTP " + statusCode, statusCode);
        }
        return switch (status) {
            case UNAUTHORIZED -> new TrelloException("trello_auth_failed", "Trello authentication failed", statusCode);
            case FORBIDDEN -> new TrelloException("trello_permission_denied", "Trello permission denied", statusCode);
            case NOT_FOUND -> new TrelloException("trello_card_not_found", "Trello resource not found", statusCode);
            default -> new TrelloException("trello_api_status", "Trello returned HTTP " + statusCode, statusCode);
        };
    }

    private static boolean isRateLimited(int statusCode) {
        return statusCode == Status.TOO_MANY_REQUESTS.getStatusCode();
    }

    private static boolean isNotFound(TrelloException exception) {
        return exception.statusCode() == Status.NOT_FOUND.getStatusCode();
    }

    /// Trello answers 401 or 403 for one card that the token has no access to, not only for a bad token.
    private static boolean isNotReadable(TrelloException exception) {
        return isNotFound(exception)
                || exception.statusCode() == Status.UNAUTHORIZED.getStatusCode()
                || exception.statusCode() == Status.FORBIDDEN.getStatusCode();
    }

    private static boolean isSuccessfulStatus(int statusCode) {
        return Family.SUCCESSFUL == Family.familyOf(statusCode);
    }

    static String rateLimitWarning(EffectiveConfig config) {
        return "Trello rate limit reached. Current polling.interval_ms is %d in %s. If this happens often, increase polling.interval_ms, especially when running more than 5-10 boards with the same Trello token."
                .formatted(config.polling().interval().toMillis(), config.workflowPath());
    }

    static Duration backoff(EffectiveConfig config, int attempt, Optional<Duration> retryAfter) {
        return retryAfter.orElseGet(() -> exponentialBackoffWithJitter(config, attempt));
    }

    /// The `Retry-After` wait, given in seconds or as an HTTP date, bounded by
    /// [RateLimitPressure#MAX_WAIT]. Trello's rate-limit windows last 10 seconds, so a longer value
    /// most likely comes from a proxy; waiting it out in full would block the poll tick and
    /// shutdown for that long.
    static Optional<Duration> retryAfter(HttpResponse<?> response, Instant now) {
        return response.headers()
                .firstValue("Retry-After")
                .flatMap(value -> parseRetryAfterSeconds(value).or(() -> parseRetryAfterDate(value, now)))
                .map(retryAfter -> Comparators.min(retryAfter, RateLimitPressure.MAX_WAIT));
    }

    private static Duration exponentialBackoffWithJitter(EffectiveConfig config, int attempt) {
        long base = config.tracker().apiRetryBaseDelay().toMillis();
        long jitter = ThreadLocalRandom.current().nextLong(Math.max(1L, base));
        return Duration.ofMillis((base * (1L << Math.min(attempt - 1, 8))) + jitter);
    }

    private static Optional<Duration> parseRetryAfterSeconds(String value) {
        try {
            return Optional.of(Duration.ofSeconds(Long.parseLong(value))).filter(duration -> !duration.isNegative());
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /// A date in the past means Trello allows the retry now. A value that is neither a number nor
    /// an HTTP date is ignored like a missing header, so the exponential backoff applies.
    private static Optional<Duration> parseRetryAfterDate(String value, Instant now) {
        try {
            Instant retryAt = DateTimeFormatter.RFC_1123_DATE_TIME.parse(value, Instant::from);
            return Optional.of(retryAt.isAfter(now) ? Duration.between(now, retryAt) : Duration.ZERO);
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    // Blocking out the retry window is inherent: Trello publishes no event when a rate-limit
    // window or outage ends, so the only choices are honoring Retry-After/backoff or failing
    // the request (see docs/adr/0053-sleep-based-waits-kept-as-polling-boundaries.md). The loop
    // stays hand-rolled instead of using a retry library; see
    // docs/adr/0097-keep-hand-rolled-trello-retry-backoff.md.
    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TrelloException("trello_api_request", "Trello retry sleep interrupted", e);
        }
    }

    private static boolean hasChecklistItems(Map<String, Object> payload) {
        return badgeCount(payload, "checkItems") > 0;
    }

    private static boolean hasComments(Map<String, Object> payload) {
        return badgeCount(payload, "comments") > 0;
    }

    private static CommentActivity commentActivity(Map<String, Object> payload) {
        return new CommentActivity(badgeCount(payload, "comments"), string(payload.get("dateLastActivity")));
    }

    private static int badgeCount(Map<String, Object> payload, String name) {
        Object badges = payload.get("badges");
        if (!(badges instanceof Map<?, ?> badgeMap)) {
            return 0;
        }
        Object value = badgeMap.get(name);
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static URI uri(EffectiveConfig config, String path, Map<String, String> query) {
        String normalizedPath = path.startsWith("/") ? path.substring(1) : path;
        if (normalizedPath.contains("..") || normalizedPath.contains("?") || normalizedPath.contains("#")) {
            throw new TrelloException("trello_unsupported_operation", "Invalid Trello API path");
        }
        String queryString = query.entrySet().stream()
                .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                .collect(Collectors.joining("&"));
        String endpoint = SLASHES.trimTrailingFrom(config.tracker().endpoint());
        return URI.create(endpoint + "/" + normalizedPath + (queryString.isBlank() ? "" : "?" + queryString));
    }

    private static String authorization(EffectiveConfig config) {
        return authorization(config.tracker().apiKey(), config.tracker().apiToken());
    }

    public static String authorization(String apiKey, String apiToken) {
        return "OAuth oauth_consumer_key=\"%s\", oauth_token=\"%s\"".formatted(apiKey, apiToken);
    }

    private BoardList toList(Map<String, Object> payload) {
        return new BoardList(
                requiredString(payload, "id", "trello_unknown_payload"),
                requiredString(payload, "name", "trello_unknown_payload"),
                bool(payload.get("closed")));
    }

    private static String identifier(EffectiveConfig config, Map<String, Object> payload) {
        String shortLink = string(payload.get("shortLink"));
        String id = string(payload.get("id"));
        if (!blank(shortLink)) {
            return config.tracker().cardIdentifierPrefix() + "-" + shortLink;
        }
        return blank(id) ? null : config.tracker().cardIdentifierPrefix() + "-" + id;
    }

    @SuppressWarnings("unchecked")
    private static List<String> labels(Map<String, Object> payload) {
        Object labels = payload.get("labels");
        if (!(labels instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Map.class::isInstance)
                .map(label -> string(((Map<String, Object>) label).get("name")))
                .filter(label -> !blank(label))
                .map(StateNames::normalize)
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static List<String> labelIds(Map<String, Object> payload) {
        Object labels = payload.get("labels");
        if (!(labels instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Map.class::isInstance)
                .map(label -> string(((Map<String, Object>) label).get("id")))
                .filter(label -> !blank(label))
                .toList();
    }

    private static Instant createdAtFromObjectId(String id) {
        if (id == null || id.length() < 8) {
            return null;
        }
        try {
            long epochSeconds = Long.parseLong(id.substring(0, 8), 16);
            return Instant.ofEpochSecond(epochSeconds);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Instant instant(Object value, String field) {
        // SPEC.md 11.3 reads a blank date as no date, while decimal() rejects a blank pos as malformed.
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value.toString());
        } catch (DateTimeParseException e) {
            throw malformedField(field, "an ISO-8601 instant", value, e);
        }
    }

    private static BigDecimal decimal(Object value, String field) {
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
            throw malformedField(field, "a decimal number", value, e);
        }
    }

    private static Integer integer(Object value, String field) {
        if (value == null) {
            return null;
        }
        // Trello integer fields such as idShort are whole numbers in valid payloads. Classify through
        // the shared WholeNumbers helper so a fractional or out-of-range value is rejected as a
        // malformed payload instead of being silently truncated by Number.intValue().
        Classified classified = WholeNumbers.classify(value.toString());
        if (classified.kind() != Kind.WHOLE) {
            throw malformedField(field, "a whole number", value, null);
        }
        return classified.value();
    }

    // A malformed field Trello sets fails the card it belongs to. Per-card lookups catch TrelloException and
    // report that one card as failed, and board fetches skip it, instead of aborting for every card.
    private static TrelloException malformedField(
            String field, String expected, Object value, @Nullable Throwable cause) {
        return new TrelloException(
                "trello_unknown_payload",
                "Trello payload field " + field + " is not " + expected + ": "
                        + SingleLineText.escaped(String.valueOf(value)),
                cause);
    }

    private static Boolean nullableBool(Object value) {
        return value == null ? null : bool(value);
    }

    private static boolean bool(Object value) {
        return value != null && Boolean.parseBoolean(value.toString());
    }

    private static String requiredString(Map<String, Object> payload, String key, String errorCode) {
        String value = string(payload.get(key));
        if (blank(value)) {
            throw new TrelloException(errorCode, "Trello payload is missing " + key);
        }
        return value;
    }

    private static String attachmentId(JsonNode payload) {
        JsonNode attachment = payload;
        if (payload.isArray()) {
            if (payload.isEmpty()) {
                throw new TrelloException("trello_unknown_payload", "Trello attachment payload is empty");
            }
            attachment = payload.get(0);
        }
        if (!attachment.isObject()) {
            throw new TrelloException("trello_unknown_payload", "Trello attachment payload is not an object");
        }
        String id = attachment.path("id").asString("");
        if (blank(id)) {
            throw new TrelloException("trello_unknown_payload", "Trello attachment payload is missing id");
        }
        return id;
    }

    private static String string(Object value) {
        return value == null ? null : value.toString();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String encodeSegment(String value) {
        return encode(value).replace("+", "%20");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    record BoardContext(String boardId, boolean boardClosed, Map<String, BoardList> lists) {
        static BoardContext of(String boardId, boolean boardClosed, List<BoardList> lists) {
            // Board order sets the order of archived-list requests and so of terminal cards. Keep the first
            // entry if a response repeats a list id.
            Map<String, BoardList> listsById = lists.stream()
                    .collect(Collectors.toMap(
                            BoardList::id, Function.identity(), (left, right) -> left, LinkedHashMap::new));
            return new BoardContext(boardId, boardClosed, listsById);
        }
    }

    /// Sends one Trello API request and returns the response with its body as text.
    @FunctionalInterface
    interface Transport {
        HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException;
    }

    /// The production transport. The client lives as long as this application-scoped bean.
    private record HttpTransport(HttpClient httpClient) implements Transport {
        @Override
        public HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    public record BoardList(String id, String name, boolean closed) {}

    public record ChecklistItemWrite(String checklistId, String checkItemId, boolean complete, Status status) {
        public enum Status {
            CREATED("created"),
            UNCHANGED("unchanged"),
            UPDATED("updated");

            private final String toolValue;

            Status(String toolValue) {
                this.toolValue = toolValue;
            }

            /// The suffix of the model-visible `checklist_item_<status>` tool result.
            public String toolValue() {
                return toolValue;
            }
        }
    }

    public record UrlAttachmentWrite(String attachmentId) {}

    public record LinkAttachment(String name, String url) {
        /// The ID or short link of the Trello card this attachment links to, or empty for another URL.
        public Optional<String> linkedCardId() {
            return TrelloCardReferenceParser.exactReference(url).map(TrelloCardReference::lookupId);
        }
    }

    public record BoardCard(
            String id,
            String shortLink,
            String name,
            String description,
            @Nullable String listId,
            List<String> labelIds) {
        public BoardCard {
            labelIds = List.copyOf(labelIds);
        }
    }

    public record BoardLabel(String id, String name) {}

    public record CreatedCard(String id, String shortLink) {}

    private record PrerequisitePlan(
            List<TrelloChecklistClassifier.PrerequisiteItem> items, List<Card.PrerequisiteProblem> problems) {}

    private record PrerequisiteAnalysis(
            Card card, PrerequisitePlan plan, Map<String, ReferencedText> promptReferences) {}

    /// Tells the prerequisite status sync which cards have comments, and under which comment activity
    /// a card's status lookup may be remembered.
    private record CommentHints(Set<String> cardsWithComments, Map<String, CommentActivity> activityByCard) {
        CommentHints {
            cardsWithComments = Set.copyOf(cardsWithComments);
            activityByCard = Map.copyOf(activityByCard);
        }

        /// The candidate poll's comment badges count every comment, so its lookups may be remembered.
        static CommentHints fromCommentBadges(Map<String, CommentActivity> activityByCard) {
            return new CommentHints(activityByCard.keySet(), activityByCard);
        }

        /// Loaded cards carry only their newest comments, so their lookups are never remembered.
        static CommentHints fromLoadedComments(List<Card> cards) {
            return new CommentHints(
                    cards.stream()
                            .filter(card -> !card.comments().isEmpty())
                            .map(Card::id)
                            .collect(toImmutableSet()),
                    Map.of());
        }

        private boolean hasComments(String cardId) {
            return cardsWithComments.contains(cardId);
        }

        private @Nullable CommentActivity rememberableActivity(String cardId) {
            return activityByCard.get(cardId);
        }
    }

    private record ResolvedPrerequisites(List<Card.PrerequisiteProblem> problems, List<BlockerRef> blockers) {}

    private record ReferencedText(String source, String text, TrelloCardReference reference) {}

    private static final class ReferenceAccumulator {
        // Preserve first-seen reference order for stable prompt context and duplicate handling.
        private final Map<String, ReferencedText> references = new LinkedHashMap<>();

        void add(String source, String text) {
            if (blank(text)) {
                return;
            }
            TrelloCardReferenceParser.referencesWithSourceLinesIn(text)
                    .forEach(line -> add(source, line.text(), line.reference()));
        }

        void addExact(String source, String text) {
            if (blank(text)) {
                return;
            }
            TrelloCardReferenceParser.exactReferenceWithSourceLine(text)
                    .ifPresent(line -> add(source, line.text(), line.reference()));
        }

        void addChecklist(Card.Checklist checklist) {
            String source = "checklist:" + Strings.nullToEmpty(checklist.name());
            for (Card.ChecklistItem item : checklist.items()) {
                addExact(source, item.text());
                add(source, item.text());
            }
        }

        void addAttachment(Card.Attachment attachment) {
            add("attachment", attachment.name());
            add("attachment", attachment.url());
        }

        void addPrerequisite(TrelloCardReference reference) {
            add("checklist", reference.url(), reference);
        }

        void add(String source, String text, TrelloCardReference reference) {
            references.putIfAbsent(reference.key(), new ReferencedText(source, text, reference));
        }

        Map<String, ReferencedText> asMap() {
            return references;
        }
    }
}
