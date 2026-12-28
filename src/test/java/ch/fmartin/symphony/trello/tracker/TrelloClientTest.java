package ch.fmartin.symphony.trello.tracker;

import static ch.fmartin.symphony.trello.TextCharacterMatchers.RIGHT_TO_LEFT_OVERRIDE;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.boardJson;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.listsJson;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.respond;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.trelloList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.fmartin.symphony.trello.config.ConfigDefaults;
import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.config.EnvironmentSource;
import ch.fmartin.symphony.trello.config.EnvironmentSources;
import ch.fmartin.symphony.trello.domain.Card;
import ch.fmartin.symphony.trello.testsupport.FakeTrelloServer;
import ch.fmartin.symphony.trello.testsupport.ThreadLogRecords;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import com.google.common.base.Splitter;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

final class TrelloClientTest {
    private static final String TRELLO_CARD_URL_PREFIX = "https://trello.com/c/";
    private static final Instant RETRY_AFTER_NOW = Instant.parse("2026-10-04T10:00:00Z");
    private static final String SYMPHONY_FOOTER = "\n\n_Written by Symphony_";

    private FakeTrelloServer trello;
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> attachmentResponse = new AtomicReference<>("[{\"id\":\"write-attachment\"}]");
    private final List<String> readRequests = new ArrayList<>();
    private final List<String> writeRequests = new ArrayList<>();

    @TempDir
    Path tempDir;

    @BeforeEach
    void startServer() throws Exception {
        trello = new FakeTrelloServer();
        trello.on("/1/boards/input", exchange -> respond(exchange, boardJson("board-1", "Board", false)));
        trello.on(
                "/1/boards/board-1/lists",
                exchange -> respond(
                        exchange,
                        listsJson(
                                trelloList("list-todo", "Todo", 1),
                                trelloList("list-progress", "In Progress", 2),
                                trelloList("list-done", "Done", 3),
                                trelloList("list-archived", "Later", true, 4))));
        trello.on("/1/boards/board-1/cards/open", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"000000000000000000000101","name":"A","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"idShort":7,"shortLink":"abc","shortUrl":"u","url":"u","labels":[{"id":"l1","name":"P1"}],"dateLastActivity":"2026-02-24T20:10:12.000Z","pos":2},
                      {"id":"000000000000000000000102","name":"B","desc":"","idList":"list-done","idBoard":"board-1","closed":false,"shortLink":"def","labels":[],"pos":1}
                    ]
                    """);
        });
        trello.on("/1/cards/000000000000000000000101", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"000000000000000000000101","name":"A","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"idShort":7,"shortLink":"abc","shortUrl":"u","url":"u","labels":[{"id":"l1","name":"P1"}],"actions":[{"id":"comment-1","date":"2026-02-24T20:11:12.000Z","data":{"text":"Please rework the edge case."},"memberCreator":{"fullName":"Reviewer"}}],"dateLastActivity":"2026-02-24T20:10:12.000Z","pos":2}
                    """);
        });
        trello.on(
                "/1/boards/terminal-input", exchange -> respond(exchange, boardJson("terminal-board", "Board", false)));
        trello.on(
                "/1/boards/terminal-board/lists",
                exchange -> respond(
                        exchange,
                        listsJson(
                                trelloList("terminal-todo", "Todo", 1),
                                trelloList("terminal-done", "Done", 2),
                                trelloList("terminal-archived", "Later", true, 3))));
        trello.on("/1/boards/terminal-board/cards/all", exchange -> respond(exchange, """
                        [
                          {"id":"000000000000000000000103","name":"Done","idList":"terminal-done","idBoard":"terminal-board","closed":false,"shortLink":"done","labels":[],"pos":1},
                          {"id":"000000000000000000000104","name":"Archived card","idList":"terminal-todo","idBoard":"terminal-board","closed":true,"shortLink":"archived","labels":[],"pos":2},
                          {"id":"000000000000000000000105","name":"Archived list duplicate","idList":"terminal-archived","idBoard":"terminal-board","closed":false,"shortLink":"dup","labels":[],"pos":3}
                        ]
                        """));
        trello.on("/1/lists/terminal-archived/cards", exchange -> respond(exchange, """
                        [
                          {"id":"000000000000000000000105","name":"Archived list duplicate","idList":"terminal-archived","idBoard":"terminal-board","closed":false,"shortLink":"dup","labels":[],"pos":3},
                          {"id":"000000000000000000000106","name":"Archived list only","idList":"terminal-archived","idBoard":"terminal-board","closed":false,"shortLink":"list-only","labels":[],"pos":4}
                        ]
                        """));
        trello.on(
                "/1/boards/lookup-input",
                exchange -> respond(exchange, "{\"id\":\"lookup-board\",\"name\":\"Board\",\"closed\":false}"));
        trello.on("/1/boards/lookup-board/lists", exchange -> respond(exchange, """
                        [
                          {"id":"lookup-todo","name":"Todo","closed":false,"pos":1},
                          {"id":"lookup-review","name":"Review","closed":false,"pos":2}
                        ]
                        """));
        trello.on("/1/cards/card-found", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(
                    exchange,
                    "{\"id\":\"card-found\",\"name\":\"Found\",\"idList\":\"lookup-review\",\"idBoard\":\"lookup-board\",\"closed\":false,\"shortLink\":\"found\",\"labels\":[],\"actions\":[{\"id\":\"comment-2\",\"date\":\"2026-02-25T20:11:12.000Z\",\"data\":{\"text\":\"Follow-up review note.\"},\"memberCreator\":{\"username\":\"reviewer\"}}]}");
        });
        trello.on("/1/cards/card-workpad-old", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            String rawQuery = exchange.getRequestURI().getRawQuery();
            boolean deepLookup = rawQuery != null && rawQuery.contains("actions_limit=1000");
            respond(
                    exchange,
                    cardWithActions("card-workpad-old", deepLookup ? oldWorkpadActions() : regularActions(20)));
        });
        trello.on("/1/cards/card-workpad-deep-failed", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            String rawQuery = exchange.getRequestURI().getRawQuery();
            if (rawQuery != null && rawQuery.contains("actions_limit=1000")) {
                respond(exchange, 429, "{}");
                return;
            }
            respond(exchange, cardWithActions("card-workpad-deep-failed", regularActions(20)));
        });
        trello.on("/1/cards/idshort-probe-", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            String path = exchange.getRequestURI().getPath();
            String suffix = path.substring(path.lastIndexOf("idshort-probe-") + "idshort-probe-".length());
            respond(exchange, cardWithIdShort("idshort-probe-" + suffix, idShortToken(suffix)));
        });
        trello.on("/1/cards/" + MalformedCardField.CARD_ID_PREFIX, exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            String path = exchange.getRequestURI().getPath();
            respond(exchange, MalformedCardField.cardJson(path.substring(path.lastIndexOf('/') + 1)));
        });
        trello.on("/1/cards/card-missing", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 404, "{}");
        });
        trello.on("/1/cards/card-failed", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
        trello.on("/1/cards/card-malformed", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(
                    exchange,
                    "{\"id\":\"card-malformed\",\"idList\":\"lookup-review\",\"idBoard\":\"lookup-board\",\"closed\":false,\"labels\":[]}");
        });
        trello.on("/1/cards/000000000000000000000107/idList", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"000000000000000000000107\"}");
        });
        trello.on("/1/cards/000000000000000000000107", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"000000000000000000000107","name":"Picked up","desc":"","idList":"list-progress","idBoard":"board-1","closed":false,"idShort":8,"shortLink":"pickup","shortUrl":"u","url":"u","labels":[],"actions":[],"dateLastActivity":"2026-02-24T20:10:12.000Z","pos":1}
                    """);
        });
        trello.on(
                "/1/boards/closed-input",
                exchange -> respond(exchange, "{\"id\":\"closed-board\",\"name\":\"Board\",\"closed\":true}"));
        trello.on("/1/cards/write-card/actions/comments", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"comment-1\"}");
        });
        trello.on("/1/cards/write-card/idList", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"write-card\"}");
        });
        trello.on("/1/cards/write-card/checklists", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                respond(exchange, "[]");
                return;
            }
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"write-checklist\"}");
        });
        trello.on("/1/checklists/write-checklist/checkItems", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"write-check-item\"}");
        });
        trello.on("/1/cards/write-card/attachments", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, attachmentResponse.get());
        });
        trello.on("/1/actions/comment-1/text", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"comment-1\"}");
        });
        trello.on("/1/cards/rate-limited-card/actions/comments", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 429, "{}");
        });
        trello.startEmpty();
    }

    @Test
    void doesNotFollowARedirectWithTheCredentials() throws Exception {
        // given
        var forwardedRequests = new AtomicInteger();
        try (var other = new FakeTrelloServer()
                .on("/", exchange -> {
                    forwardedRequests.incrementAndGet();
                    respond(exchange, boardJson("board-1", "Board", false));
                })
                .startEmpty()) {
            trello.remove("/1/boards/input");
            trello.on("/1/boards/input", exchange -> {
                exchange.getResponseHeaders().add("Location", other.endpoint() + "/boards/input");
                respond(exchange, 302, "");
            });
            var client = new TrelloClient(new JsonMapper());
            var config = config("input", Map.of("active_states", List.of("Todo")));

            // when
            Throwable thrown = catchThrowable(() -> client.fetchCandidateCards(config));

            // then
            assertThat(thrown)
                    .as("a redirect is an error, not a request to the other host")
                    .isInstanceOfSatisfying(
                            TrelloException.class,
                            exception -> assertThat(exception)
                                    .returns("trello_api_status", TrelloException::code)
                                    .hasMessage("Trello returned HTTP 302"));
            assertThat(forwardedRequests)
                    .as("the key and token must not follow a redirect to another host")
                    .hasValue(0);
        }
    }

    @AfterEach
    void stopServer() {
        trello.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/", "///"})
    void rootEndpointRequestsUseTheBoundRestApiPath(String rootPath) {
        // given
        String authority = trello.endpoint().substring(0, trello.endpoint().length() - 2);
        var environment = EnvironmentSources.of(EnvironmentSource.shellEnvironment(Map.of(
                "TRELLO_API_KEY", "key", "TRELLO_API_TOKEN", "token", "TRELLO_API_ENDPOINT", trello.endpoint())));
        var workflow = new WorkflowDefinition(
                tempDir.resolve("WORKFLOW.md"),
                Map.of(
                        "tracker",
                        Map.of(
                                "kind",
                                "trello",
                                "endpoint",
                                authority + rootPath,
                                "board_id",
                                "input",
                                "active_states",
                                List.of("Todo"))),
                "");
        var config = new ConfigResolver(environment).resolve(workflow).withResolvedBoardId("board-1");
        var client = new TrelloClient(new JsonMapper());

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).extracting(Card::identifier).containsExactly("TRELLO-abc");
        assertThat(readRequests)
                .anySatisfy(request -> assertThat(request).startsWith("GET /1/boards/board-1/cards/open"));
    }

    @Test
    void fetchesCandidatesWithOAuthHeaderAndNormalizesPriorityAndIdentifiers() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("input", Map.of("active_states", List.of("Todo")));

        // when
        var cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.identifier()).isEqualTo("TRELLO-abc");
            assertThat(card.priority()).isOne();
            assertThat(card.state()).isEqualTo("Todo");
            assertThat(card.comments()).isEmpty();
            assertThat(card.createdAt()).isNotNull();
        });
        assertThat(authorization.get()).contains("oauth_consumer_key=\"key\"").contains("oauth_token=\"token\"");
        assertThat(readRequests).hasSize(1);
        assertThat(readRequests.getFirst())
                .startsWith("GET /1/boards/board-1/cards/open?")
                .contains("fields=")
                .doesNotContain("actions=");
    }

    @Test
    void fetchesTerminalCardsFromTerminalListsArchivedCardsAndArchivedListsWithoutDuplicates() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("terminal-input", Map.of());

        // when
        var cards = client.fetchTerminalCards(config);

        // then
        assertThat(cards)
                .extracting(Card::identifier)
                .containsExactly("TRELLO-done", "TRELLO-archived", "TRELLO-dup", "TRELLO-list-only");
        assertThat(cards).extracting(Card::state).containsExactly("Done", "Archived", "ArchivedList", "ArchivedList");
    }

    @Test
    void fetchCardStatesByIdsKeepsPartialFailuresLocalToEachCard() {
        // Expected WARN in the build log (issue #354): skipping the malformed Trello card is the
        // production behavior under test; muting shared logger categories would be JVM-global
        // state and is unsafe with parallel test execution.
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());

        // when
        var results = client.fetchCardStatesByIds(
                config, List.of("card-found", "card-missing", "card-failed", "card-malformed"));

        // then
        assertThat(results.keySet()).containsExactly("card-found", "card-missing", "card-failed", "card-malformed");
        assertThat(results.get("card-found"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card()).satisfies(card -> {
                            assertThat(card.state()).isEqualTo("Review");
                            assertThat(card.comments()).singleElement().satisfies(comment -> {
                                assertThat(comment.text()).isEqualTo("Follow-up review note.");
                                assertThat(comment.author()).isEqualTo("reviewer");
                            });
                        }));
        assertThat(results.get("card-missing")).isInstanceOf(CardLookupResult.Missing.class);
        assertThat(results.get("card-failed"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.code()).isEqualTo("trello_api_status"));
        assertThat(results.get("card-malformed"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.code()).isEqualTo("trello_unknown_payload"));
        assertThat(readRequests)
                .anySatisfy(request -> assertThat(request)
                        .startsWith("GET /1/cards/card-found?")
                        .contains("actions_limit=20")
                        .contains("action_fields=data%2Cdate%2CmemberCreator"));
    }

    @MethodSource("idShortScenarios")
    @ParameterizedTest(name = "idShort {0} -> {2}")
    void idShortIsParsedAsWholeNumberOrRejectedAsMalformedPayload(
            String scenario, Integer expectedIdShort, String description) {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());
        String cardId = "idshort-probe-" + scenario;

        // when
        var result = client.fetchCardStatesByIds(config, List.of(cardId)).get(cardId);

        // then
        if (expectedIdShort != null) {
            assertThat(result)
                    .as(description)
                    .isInstanceOfSatisfying(
                            CardLookupResult.Found.class,
                            found -> assertThat(found.card().idShort()).isEqualTo(expectedIdShort));
        } else {
            assertThat(result)
                    .as(description)
                    .isInstanceOfSatisfying(
                            CardLookupResult.Failed.class,
                            failed -> assertThat(failed.code()).isEqualTo("trello_unknown_payload"));
        }
    }

    private static Stream<Arguments> idShortScenarios() {
        return Stream.of(
                Arguments.of("whole", 7, "a whole integer idShort parses unchanged"),
                Arguments.of("whole-float", 7, "a whole-valued float normalizes to its integer value"),
                Arguments.of("fractional", null, "a fractional idShort is rejected instead of truncated"),
                Arguments.of("out-of-range", null, "an idShort beyond int range is rejected"),
                Arguments.of("non-numeric", null, "a non-numeric idShort is rejected"));
    }

    @Test
    void malformedFieldMessageEscapesTheTrelloValue() {
        // given
        String cardId = "idshort-probe-unsafe-text";
        var client = new TrelloClient(new JsonMapper());

        // when
        var result = client.fetchCardStatesByIds(config("lookup-input", Map.of()), List.of(cardId))
                .get(cardId);

        // then
        assertThat(result)
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.message()).endsWith("is not a whole number: a\\\"b\\u202E"));
    }

    @Test
    void nullResponseBodyFailsOnlyThatCardInStateLookup() {
        // given
        trello.on("/1/cards/null-body", exchange -> respond(exchange, "null"));
        var client = new TrelloClient(new JsonMapper());

        // when
        var results = client.fetchCardStatesByIds(config("lookup-input", Map.of()), List.of("null-body", "card-found"));

        // then
        assertThat(results.get("null-body"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.code()).isEqualTo("trello_unknown_payload"));
        assertThat(results.get("card-found")).isInstanceOf(CardLookupResult.Found.class);
    }

    @Test
    void nullResponseBodyFailsWorkpadLookup() {
        // given
        trello.on("/1/cards/null-body", exchange -> respond(exchange, "null"));
        var client = new TrelloClient(new JsonMapper());

        // when
        var result = client.fetchCardStateForWorkpad(config("lookup-input", Map.of()), "null-body");

        // then
        assertThat(result)
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.code()).isEqualTo("trello_unknown_payload"));
    }

    @MethodSource("nullResponsePayloads")
    @ParameterizedTest
    void nullResponsePayloadFailsWithTypedError(String path, String payload) {
        // given
        trello.remove(path);
        trello.on(path, exchange -> respond(exchange, payload));
        var client = new TrelloClient(new JsonMapper());

        // when
        Throwable failure = catchThrowable(() -> client.fetchCandidateCards(config("input", Map.of())));

        // then
        assertThat(failure)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_unknown_payload"));
    }

    private static Arguments[] nullResponsePayloads() {
        return new Arguments[] {
            Arguments.of("/1/boards/input", "null"),
            Arguments.of("/1/boards/board-1/cards/open", "null"),
            Arguments.of("/1/boards/board-1/cards/open", "[null]"),
            Arguments.of(
                    "/1/boards/board-1/cards/open",
                    "[null, {\"id\":\"valid\",\"name\":\"Valid\",\"idList\":\"list-todo\",\"idBoard\":\"board-1\"}]"),
            Arguments.of("/1/boards/board-1/lists", "null"),
            Arguments.of("/1/boards/board-1/lists", "[null]"),
            Arguments.of("/1/boards/board-1/lists", "[{\"id\":\"valid\",\"name\":\"Valid\"}, null]")
        };
    }

    @EnumSource(MalformedCardField.class)
    @ParameterizedTest
    void malformedCardFieldFailsOnlyThatCardInStateLookup(MalformedCardField field) {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());
        String malformedCardId = field.cardId();

        // when
        var results = client.fetchCardStatesByIds(config, List.of(malformedCardId, "card-found"));

        // then
        assertThat(results.get(malformedCardId))
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.code()).isEqualTo("trello_unknown_payload"));
        assertThat(results.get("card-found")).isInstanceOf(CardLookupResult.Found.class);
    }

    @EnumSource(MalformedCardField.class)
    @ParameterizedTest
    void malformedCardFieldFailsWorkpadLookup(MalformedCardField field) {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());

        // when
        var result = client.fetchCardStateForWorkpad(config, field.cardId());

        // then
        assertThat(result)
                .isInstanceOfSatisfying(
                        CardLookupResult.Failed.class,
                        failed -> assertThat(failed.code()).isEqualTo("trello_unknown_payload"));
    }

    @EnumSource(BoardCardFetch.class)
    @ParameterizedTest
    void malformedCardIsSkippedWithAWarningAndTheOtherCardsAreReturned(BoardCardFetch fetch) {
        // Expected WARN in the build log (issue #354): skipping the malformed Trello card is the
        // production behavior under test.
        // given
        replaceRoute(
                fetch.path,
                200,
                "[" + fetch.cardJson(BoardCardFetch.MALFORMED_CARD_ID, ",\"due\":\"not-a-date\"") + ","
                        + fetch.cardJson(BoardCardFetch.VALID_CARD_ID, "") + "]");
        var client = new TrelloClient(new JsonMapper());
        try (var logs = ThreadLogRecords.onCurrentThread(TrelloClient.class)) {

            // when
            List<Card> cards = fetch.cards(client, config(fetch.board, Map.of()));

            // then
            assertThat(cards)
                    .extracting(Card::id)
                    .contains(BoardCardFetch.VALID_CARD_ID)
                    .doesNotContain(BoardCardFetch.MALFORMED_CARD_ID);
            assertThat(logs.records()).singleElement().satisfies(warning -> {
                assertThat(warning.getLevel()).isEqualTo(Level.WARNING);
                assertThat(warning.getMessage().formatted(warning.getParameters()))
                        .isEqualTo("trello_card outcome=skipped reason=trello_unknown_payload card_id="
                                + BoardCardFetch.MALFORMED_CARD_ID);
            });
        }
    }

    @EnumSource(BoardCardFetch.class)
    @ParameterizedTest
    void failedCardRequestFailsTheWholeFetch(BoardCardFetch fetch) {
        // given
        replaceRoute(fetch.path, 500, "{}");
        var client = new TrelloClient(new JsonMapper());

        // when
        Throwable failure = catchThrowable(() -> fetch.cards(client, config(fetch.board, Map.of())));

        // then
        assertThat(failure)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_api_status"));
    }

    @Test
    void fetchCardStateForWorkpadRequestsDeepCommentWindowAndActionIds() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());

        // when
        var result = client.fetchCardStateForWorkpad(config, "card-found");

        // then
        assertThat(result)
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card())
                                .satisfies(card -> assertThat(card.comments())
                                        .singleElement()
                                        .satisfies(comment ->
                                                assertThat(comment.id()).isEqualTo("comment-2"))));
        assertThat(readRequests)
                .anySatisfy(request -> assertThat(request)
                        .startsWith("GET /1/cards/card-found?")
                        .contains("actions_limit=1000")
                        .contains("action_fields=id%2Cdata%2Cdate%2CmemberCreator"));
    }

    @Test
    void fetchCardStatesByIdsDoesNotFetchOlderWorkpadDuringStateRefresh() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());

        // when
        var results = client.fetchCardStatesByIds(config, List.of("card-workpad-old"));

        // then
        assertThat(results.get("card-workpad-old"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card().comments())
                                .hasSize(20)
                                .extracting(Card.Comment::text)
                                .doesNotContain(TrelloClient.WORKPAD_MARKER + "\n\nOlder plan")
                                .contains("Regular comment 19"));
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/card-workpad-old?"))
                .singleElement()
                .satisfies(request -> assertThat(request).contains("actions_limit=20"));
    }

    @Test
    void fetchCardStatesForPromptByIdsIncludesOlderWorkpadWithoutExpandingRecentComments() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of());

        // when
        var results = client.fetchCardStatesForPromptByIds(config, List.of("card-workpad-old"));

        // then
        assertThat(results.get("card-workpad-old"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card().comments())
                                .hasSize(21)
                                .extracting(Card.Comment::text)
                                .startsWith(TrelloClient.WORKPAD_MARKER + "\n\nOlder plan")
                                .contains("Regular comment 19"));
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/card-workpad-old?"))
                .satisfiesExactly(
                        request -> assertThat(request).contains("actions_limit=20"),
                        request -> assertThat(request).contains("actions_limit=1000"));
    }

    @Test
    void fetchCardStatesForPromptByIdsKeepsReadableCardWhenOlderWorkpadLookupFails() {
        // Expected WARN in the build log (issue #354): the simulated Trello rate limit makes the
        // client log its operator guidance; muting shared logger categories would be JVM-global
        // state and is unsafe with parallel test execution.
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of("max_api_retries", 0));

        // when
        var results = client.fetchCardStatesForPromptByIds(config, List.of("card-workpad-deep-failed"));

        // then
        assertThat(results.get("card-workpad-deep-failed"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card().comments())
                                .hasSize(20)
                                .extracting(Card.Comment::text)
                                .contains("Regular comment 19")
                                .doesNotContain(TrelloClient.WORKPAD_MARKER + "\n\nOlder plan"));
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/card-workpad-deep-failed?"))
                .satisfiesExactly(
                        request -> assertThat(request).contains("actions_limit=20"),
                        request -> assertThat(request).contains("actions_limit=1000"));
    }

    @Test
    void fetchCardStatesForPromptByIdsIncludesChecklistAttachmentAndReferenceContext() {
        // given
        trello.on("/1/cards/card-context", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"card-context","name":"Context","desc":"Read the related material.","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"context","labels":[],"actions":[{"id":"comment-context","date":"2026-02-25T20:11:12.000Z","data":{"text":"No prerequisite in this comment."},"memberCreator":{"username":"reviewer"}}],"checklists":[{"id":"checklist-context","name":"Related","checkItems":[{"id":"item-context","name":"related to [the card](%s)","state":"incomplete"}]}],"attachments":[{"id":"attachment-context","name":"Design card","url":"%s"}]}
                    """.formatted(cardUrl("CTXMARK1"), cardUrl("CTXATT1")));
        });
        trello.on("/1/cards/CTXMARK1", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"mark-card","name":"Markdown reference","desc":"","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"CTXMARK1","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":0},"pos":2}
                    """.formatted(cardUrl("CTXMARK1"), cardUrl("CTXMARK1")));
        });
        trello.on("/1/cards/CTXATT1", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"attachment-card","name":"Attachment reference","desc":"","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"CTXATT1","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":0},"pos":3}
                    """.formatted(cardUrl("CTXATT1"), cardUrl("CTXATT1")));
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of("blocker_enforced_states", List.of()));

        // when
        var results = client.fetchCardStatesForPromptByIds(config, List.of("card-context"));

        // then
        assertThat(results.get("card-context"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card()).satisfies(card -> {
                            assertThat(card.checklists())
                                    .singleElement()
                                    .satisfies(checklist ->
                                            assertThat(checklist.name()).isEqualTo("Related"));
                            assertThat(card.attachments())
                                    .singleElement()
                                    .satisfies(attachment ->
                                            assertThat(attachment.url()).isEqualTo(cardUrl("CTXATT1")));
                            assertThat(card.trelloReferences())
                                    .extracting(Card.TrelloReference::source)
                                    .containsExactly("checklist:Related", "attachment");
                            assertThat(card.trelloReferences())
                                    .extracting(Card.TrelloReference::lookupId)
                                    .containsExactly("CTXMARK1", "CTXATT1");
                        }));
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/card-context?"))
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .contains("attachments=true")
                        .contains("attachment_fields=name%2Curl")
                        .contains("checklists=all")
                        .contains("checkItem_fields=id%2Cname%2Cstate"));
        assertThat(writeRequests).isEmpty();
    }

    @Test
    void fetchCardStatesForPromptByIdsLooksUpRepeatedPromptReferencesOnceForTheBatch() {
        // given
        trello.on("/1/cards/card-context-a", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"card-context-a","name":"Context A","desc":"See %s","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"contexta","labels":[],"actions":[],"badges":{"checkItems":0},"pos":1}
                    """.formatted(cardUrl("CTXSHARED")));
        });
        trello.on("/1/cards/card-context-b", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"card-context-b","name":"Context B","desc":"Also see %s","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"contextb","labels":[],"actions":[],"badges":{"checkItems":0},"pos":2}
                    """.formatted(cardUrl("CTXSHARED")));
        });
        trello.on("/1/cards/CTXSHARED", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"shared-card","name":"Shared context","desc":"","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"CTXSHARED","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":0},"pos":3}
                    """.formatted(cardUrl("CTXSHARED"), cardUrl("CTXSHARED")));
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("lookup-input", Map.of("blocker_enforced_states", List.of()));

        // when
        var results = client.fetchCardStatesForPromptByIds(config, List.of("card-context-a", "card-context-b"));

        // then
        assertThat(results.values())
                .filteredOn(CardLookupResult.Found.class::isInstance)
                .map(CardLookupResult.Found.class::cast)
                .extracting(found -> found.card().trelloReferences())
                .allSatisfy(references -> assertThat(references)
                        .singleElement()
                        .satisfies(reference -> assertThat(reference.lookupId()).isEqualTo("CTXSHARED")));
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/CTXSHARED?"))
                .hasSize(1);
        assertThat(writeRequests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "description", "comment", "checklist", "attachment-name", "attachment-url"})
    void fetchCardStatesForPromptByIdsKeepsEachReferencesSourceLine(String source) throws Exception {
        // given
        var mapper = new JsonMapper();
        String firstLine = "See [first](" + cardUrl("SYNTH101") + ") for background.";
        String secondLine = "Also see " + cardUrl("SYNTH102") + ".";
        String text = firstLine + "\n" + secondLine + "\nAgain: " + cardUrl("SYNTH101");
        String json = promptReferenceCard(mapper, source, text);
        trello.on("/1/cards/card-lines", exchange -> respond(exchange, json));
        trello.on("/1/cards/SYNTH101", exchange -> respond(exchange, 404, "{}"));
        trello.on("/1/cards/SYNTH102", exchange -> respond(exchange, 404, "{}"));
        var client = new TrelloClient(mapper);
        var config = config("lookup-input", Map.of("blocker_enforced_states", List.of()));

        // when
        var result = client.fetchCardStatesForPromptByIds(config, List.of("card-lines"));

        // then
        assertThat(result.get("card-lines"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card().trelloReferences())
                                .extracting(Card.TrelloReference::lookupId, Card.TrelloReference::text)
                                .containsExactly(tuple("SYNTH101", firstLine), tuple("SYNTH102", secondLine)));
        assertThat(writeRequests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNTH101", "https://trello.com/c/SYNTH101"})
    void fetchCardStatesForPromptByIdsKeepsExactChecklistReferencesOnTheirSourceLine(String reference)
            throws Exception {
        // given
        var mapper = new JsonMapper();
        String line = "  " + reference + "\t";
        String json = promptReferenceCard(mapper, "checklist", "\r\n" + line + "\r\n");
        trello.on("/1/cards/card-lines", exchange -> respond(exchange, json));
        trello.on("/1/cards/SYNTH101", exchange -> respond(exchange, 404, "{}"));
        var client = new TrelloClient(mapper);
        var config = config("lookup-input", Map.of("blocker_enforced_states", List.of()));

        // when
        var result = client.fetchCardStatesForPromptByIds(config, List.of("card-lines"));

        // then
        assertThat(result.get("card-lines"))
                .isInstanceOfSatisfying(
                        CardLookupResult.Found.class,
                        found -> assertThat(found.card().trelloReferences())
                                .extracting(
                                        Card.TrelloReference::source,
                                        Card.TrelloReference::lookupId,
                                        Card.TrelloReference::text)
                                .containsExactly(tuple("checklist:Notes", "SYNTH101", line)));
        assertThat(writeRequests).isEmpty();
    }

    private static String promptReferenceCard(ObjectMapper mapper, String source, String text) throws Exception {
        var payload = mapper.createObjectNode()
                .put("id", "card-lines")
                .put("name", "Context")
                .put("desc", "")
                .put("idList", "lookup-review")
                .put("idBoard", "lookup-board")
                .put("shortLink", "context")
                .put("closed", false);
        switch (source) {
            case "title" -> payload.put("name", text);
            case "description" -> payload.put("desc", text);
            case "comment" ->
                payload.putArray("actions")
                        .addObject()
                        .put("id", "comment-lines")
                        .put("date", "2026-02-25T20:11:12.000Z")
                        .putObject("data")
                        .put("text", text);
            case "checklist" ->
                payload.putArray("checklists")
                        .addObject()
                        .put("id", "checklist-lines")
                        .put("name", "Notes")
                        .putArray("checkItems")
                        .addObject()
                        .put("id", "item-lines")
                        .put("name", text)
                        .put("state", "complete");
            case "attachment-name", "attachment-url" ->
                payload.putArray("attachments")
                        .addObject()
                        .put("id", "attachment-lines")
                        .put("name", source.equals("attachment-name") ? text : "Context")
                        .put("url", source.equals("attachment-url") ? text : "https://example.com/context");
            default -> throw new IllegalArgumentException(source);
        }
        return mapper.writeValueAsString(payload);
    }

    @Test
    void writeOperationsSendExpectedMethodsAndDoNotRetryFailedWrites() {
        // Expected WARN in the build log (issue #354): the simulated Trello rate limit makes the
        // client log its operator guidance; muting shared logger categories would be JVM-global
        // state and is unsafe with parallel test execution.
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("input", Map.of());

        // when
        client.addComment(config, "write-card", "Ready for review");
        client.updateComment(config, "comment-1", "Updated workpad");
        client.moveCardToList(config, "write-card", "review-list");
        client.upsertChecklistItem(config, "write-card", "Release tasks", "Publish release", true);
        TrelloClient.UrlAttachmentWrite attachment = client.addUrlAttachment(
                config, "write-card", "https://github.com/example/project/pull/12", "Pull request");
        Throwable thrown = catchThrowable(() -> client.addComment(config, "rate-limited-card", "Retry me"));

        // then
        assertThat(attachment.attachmentId()).isEqualTo("write-attachment");
        assertThat(writeRequests)
                .containsExactly(
                        "POST /1/cards/write-card/actions/comments?text=Ready+for+review",
                        "PUT /1/actions/comment-1/text?value=Updated+workpad",
                        "PUT /1/cards/write-card/idList?value=review-list",
                        "POST /1/cards/write-card/checklists?name=Release+tasks",
                        "POST /1/checklists/write-checklist/checkItems?name=Publish+release&checked=true",
                        "POST /1/cards/write-card/attachments?url=https%3A%2F%2Fgithub.com%2Fexample%2Fproject%2Fpull%2F12&name=Pull+request",
                        "POST /1/cards/rate-limited-card/actions/comments?text=Retry+me");
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_api_rate_limited"));
    }

    @Test
    void upsertChecklistItemRejectsDuplicateChecklistsWithoutMutation() {
        // given
        configureWriteCardChecklists("""
                [
                  {"id":"checklist-1","name":"Release tasks","checkItems":[]},
                  {"id":"checklist-2","name":"Release tasks","checkItems":[]}
                ]
                """);
        var client = new TrelloClient(new JsonMapper());
        var config = config("input", Map.of());

        // when
        Throwable thrown = catchThrowable(
                () -> client.upsertChecklistItem(config, "write-card", "Release tasks", "Publish release", true));

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_checklist_ambiguous"));
        assertWriteCardChecklistsRead();
        assertThat(writeRequests).isEmpty();
    }

    @Test
    void upsertChecklistItemRejectsDuplicateCheckItemsWithoutMutation() {
        // given
        configureWriteCardChecklists("""
                [
                  {
                    "id":"checklist-1",
                    "name":"Release tasks",
                    "checkItems":[
                      {"id":"item-1","name":"Publish release","state":"incomplete"},
                      {"id":"item-2","name":"Publish release","state":"incomplete"}
                    ]
                  }
                ]
                """);
        var client = new TrelloClient(new JsonMapper());
        var config = config("input", Map.of());

        // when
        Throwable thrown = catchThrowable(
                () -> client.upsertChecklistItem(config, "write-card", "Release tasks", "Publish release", true));

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_check_item_ambiguous"));
        assertWriteCardChecklistsRead();
        assertThat(writeRequests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "[{}]", "{}", "\"not-an-attachment\""})
    void urlAttachmentWriteRejectsInvalidSuccessfulAttachmentPayloads(String responseBody) {
        // given
        attachmentResponse.set(responseBody);
        var client = new TrelloClient(new JsonMapper());
        var config = config("input", Map.of());

        // when
        Throwable thrown = catchThrowable(() ->
                client.addUrlAttachment(config, "write-card", "https://github.com/example/project/pull/12", null));

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_unknown_payload"));
        assertThat(writeRequests)
                .containsExactly(
                        "POST /1/cards/write-card/attachments?url=https%3A%2F%2Fgithub.com%2Fexample%2Fproject%2Fpull%2F12");
    }

    @Test
    void rateLimitWarningNamesPollingIntervalSettingWorkflowPathAndBoardScaleGuidance() {
        // given
        var config = config("input", Map.of());

        // when
        String warning = TrelloClient.rateLimitWarning(config);

        // then
        assertThat(warning)
                .contains("Trello rate limit reached")
                .contains("polling.interval_ms")
                .contains(Long.toString(ConfigDefaults.DEFAULT_POLLING_INTERVAL_MS))
                .contains(tempDir.resolve("WORKFLOW.md").toString())
                .contains("more than 5-10 boards")
                .contains("same Trello token");
    }

    @Test
    void negativeRetryAfterFallsBackToExponentialDelay() {
        // given
        var config = config("input", Map.of());
        HttpResponse<String> response = responseWithRetryAfter("-1");

        // when
        Duration delay = TrelloClient.backoff(config, 1, TrelloClient.retryAfter(response, RETRY_AFTER_NOW));

        // then
        assertThat(delay)
                .isGreaterThanOrEqualTo(config.tracker().apiRetryBaseDelay())
                .isLessThan(config.tracker().apiRetryBaseDelay().multipliedBy(2));
    }

    @Test
    void nonNegativeRetryAfterRemainsAuthoritative() {
        // given
        var config = config("input", Map.of());
        HttpResponse<String> response = responseWithRetryAfter("4");

        // when
        Duration delay = TrelloClient.backoff(config, 1, TrelloClient.retryAfter(response, RETRY_AFTER_NOW));

        // then
        assertThat(delay).isEqualTo(Duration.ofSeconds(4));
    }

    @MethodSource("retryAfterDates")
    @ParameterizedTest(name = "{0}")
    void retryAfterHttpDateWaitsUntilThatDate(String value, Optional<Duration> expectedWait) {
        // given
        HttpResponse<String> response = responseWithRetryAfter(value);

        // when
        Optional<Duration> retryAfter = TrelloClient.retryAfter(response, RETRY_AFTER_NOW);

        // then
        assertThat(retryAfter).isEqualTo(expectedWait);
    }

    private static Stream<Arguments> retryAfterDates() {
        return Stream.of(
                Arguments.of("Sun, 4 Oct 2026 10:00:12 GMT", Optional.of(Duration.ofSeconds(12))),
                Arguments.of("Sun, 4 Oct 2026 09:59:00 GMT", Optional.of(Duration.ZERO)),
                Arguments.of("soon", Optional.empty()));
    }

    @Test
    void retryAfterLongerThanTheMaximumWaitIsBoundedByIt() {
        // given
        HttpResponse<String> response = responseWithRetryAfter("120");

        // when
        Optional<Duration> retryAfter = TrelloClient.retryAfter(response, RETRY_AFTER_NOW);

        // then
        assertThat(retryAfter).hasValue(RateLimitPressure.MAX_WAIT);
    }

    @MethodSource("pickupListScenarios")
    @ParameterizedTest(name = "{0}")
    void prepareForDispatchMovesQueueCardToConfiguredInProgressListAndReturnsRefreshedCard(
            String scenario, boolean duplicate, boolean duplicateClosed, List<String> activeListIds) {
        // given
        if (duplicate) {
            configurePickupBoardWithDuplicate(duplicateClosed);
        }
        var client = new TrelloClient(new JsonMapper());
        var config = pickupConfig(activeListIds);
        Card queueCard = pickupQueueCard();

        // when
        Card prepared = client.prepareForDispatch(config, queueCard);

        // then
        assertThat(prepared.state()).isEqualTo("In Progress");
        assertThat(prepared.listId()).isEqualTo("list-progress");
        assertThat(writeRequests).containsExactly("PUT /1/cards/000000000000000000000107/idList?value=list-progress");
        assertThat(readRequests)
                .anySatisfy(request -> assertThat(request).startsWith("GET /1/cards/000000000000000000000107?"));
    }

    private static Arguments[] pickupListScenarios() {
        return new Arguments[] {
            Arguments.of("unique open match by name", false, false, List.of()),
            Arguments.of("closed duplicate ignored", true, true, List.of()),
            Arguments.of("unique open match by ID", false, false, List.of("list-todo", "list-progress")),
            Arguments.of(
                    "only one open duplicate matches an active ID", true, false, List.of("list-todo", "list-progress")),
            Arguments.of(
                    "closed duplicate ID ignored",
                    true,
                    true,
                    List.of("list-todo", "list-progress-copy", "list-progress"))
        };
    }

    @MethodSource("ambiguousPickupListScenarios")
    @ParameterizedTest(name = "{0}")
    void prepareForDispatchRejectsAmbiguousInProgressListWithoutMovingCard(
            String scenario, List<String> activeListIds) {
        // given
        configurePickupBoardWithDuplicate(false);
        var client = new TrelloClient(new JsonMapper());
        var config = pickupConfig(activeListIds);
        Card queueCard = pickupQueueCard();

        // when
        Throwable failure = catchThrowable(() -> client.prepareForDispatch(config, queueCard));

        // then
        assertThat(writeRequests).isEmpty();
        assertThat(failure)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception)
                                .returns("trello_in_progress_list_ambiguous", TrelloException::code)
                                .hasMessageContaining("In Progress")
                                .hasMessageContaining("multiple open Trello lists"));
    }

    private static Arguments[] ambiguousPickupListScenarios() {
        return new Arguments[] {
            Arguments.of("no active list IDs", List.of()),
            Arguments.of("both matching IDs active", List.of("list-todo", "list-progress-copy", "list-progress"))
        };
    }

    @MethodSource("cardsWithoutPickupMove")
    @ParameterizedTest(name = "{0}")
    void prepareForDispatchLeavesCardThatNeedsNoPickupMove(
            String scenario, boolean duplicate, Card card, List<String> activeListIds) {
        // given
        if (duplicate) {
            configurePickupBoardWithDuplicate(false);
        }
        var client = new TrelloClient(new JsonMapper());

        // when
        Card prepared = client.prepareForDispatch(pickupConfig(activeListIds), card);

        // then
        assertThat(prepared).isSameAs(card);
        assertThat(writeRequests).isEmpty();
    }

    private static Arguments[] cardsWithoutPickupMove() {
        Card laterCard =
                card("000000000000000000000108", "TRELLO-later", "Merging", "list-merging", null, BigDecimal.ONE);
        return new Arguments[] {
            Arguments.of("unique list not active by ID", false, pickupQueueCard(), List.of("list-todo")),
            Arguments.of("neither duplicate active by ID", true, pickupQueueCard(), List.of("list-todo")),
            Arguments.of("card past the duplicates by name", true, laterCard, List.of()),
            Arguments.of(
                    "card past the duplicates by ID",
                    true,
                    laterCard,
                    List.of("list-todo", "list-progress-copy", "list-progress", "list-merging"))
        };
    }

    private void configurePickupBoardWithDuplicate(boolean duplicateClosed) {
        replaceRoute(
                "/1/boards/board-1/lists",
                200,
                listsJson(
                        trelloList("list-todo", "Todo", 1),
                        trelloList("list-progress-copy", "In Progress", duplicateClosed, 2),
                        trelloList("list-progress", "In Progress", 3)));
    }

    private EffectiveConfig pickupConfig(List<String> activeListIds) {
        return config(
                "input",
                Map.of(
                        "active_states",
                        List.of("Todo", "In Progress", "Merging"),
                        "active_list_ids",
                        activeListIds,
                        "in_progress_state",
                        "In Progress"));
    }

    private static Card pickupQueueCard() {
        return card("000000000000000000000107", "TRELLO-pickup", "Todo", "list-todo", null, BigDecimal.ONE);
    }

    @Test
    void releaseFromDispatchMovesInProgressCardBackToPreviousActiveList() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config(
                "input", Map.of("active_states", List.of("Todo", "In Progress"), "in_progress_state", "In Progress"));
        Card inProgressCard =
                card("000000000000000000000107", "TRELLO-pickup", "In Progress", "list-progress", null, BigDecimal.ONE);

        // when
        client.releaseFromDispatch(config, inProgressCard);

        // then
        assertThat(writeRequests).containsExactly("PUT /1/cards/000000000000000000000107/idList?value=list-todo");
    }

    @Test
    void releaseFromDispatchReturnsToSourceStateListWhenSeveralQueuesPrecedeInProgress() {
        // given
        configureMultiQueueBoard();
        var client = new TrelloClient(new JsonMapper());
        var config = config(
                "input",
                Map.of(
                        "active_states",
                        List.of("Normal Queue", "Priority Queue", "In Progress"),
                        "in_progress_state",
                        "In Progress"));
        Card sourceCard =
                card("000000000000000000000107", "TRELLO-pickup", "Normal Queue", "list-normal", null, BigDecimal.ONE);
        Card inProgressCard =
                card("000000000000000000000107", "TRELLO-pickup", "In Progress", "list-progress", null, BigDecimal.ONE);

        // when
        client.releaseFromDispatch(config, inProgressCard, sourceCard);

        // then
        assertThat(writeRequests).containsExactly("PUT /1/cards/000000000000000000000107/idList?value=list-normal");
    }

    @Test
    void releaseFromDispatchReturnsToSourceListIdWhenSeveralConfiguredListsPrecedeInProgress() {
        // given
        configureMultiQueueBoard();
        var client = new TrelloClient(new JsonMapper());
        var config = config(
                "input",
                Map.of(
                        "active_states",
                        List.of("Normal Queue", "Priority Queue", "In Progress"),
                        "active_list_ids",
                        List.of("list-normal", "list-priority", "list-progress"),
                        "in_progress_state",
                        "In Progress"));
        Card sourceCard =
                card("000000000000000000000107", "TRELLO-pickup", "Normal Queue", "list-normal", null, BigDecimal.ONE);
        Card inProgressCard =
                card("000000000000000000000107", "TRELLO-pickup", "In Progress", "list-progress", null, BigDecimal.ONE);

        // when
        client.releaseFromDispatch(config, inProgressCard, sourceCard);

        // then
        assertThat(writeRequests).containsExactly("PUT /1/cards/000000000000000000000107/idList?value=list-normal");
    }

    @Test
    void releaseFromDispatchDoesNotPromoteWhenSourceListCannotBeResolved() {
        // given
        configureMultiQueueBoardWithoutNormalQueue();
        var client = new TrelloClient(new JsonMapper());
        var config = config(
                "input",
                Map.of(
                        "active_states",
                        List.of("Normal Queue", "Priority Queue", "In Progress"),
                        "in_progress_state",
                        "In Progress"));
        Card sourceCard =
                card("000000000000000000000107", "TRELLO-pickup", "Normal Queue", "list-normal", null, BigDecimal.ONE);
        Card inProgressCard =
                card("000000000000000000000107", "TRELLO-pickup", "In Progress", "list-progress", null, BigDecimal.ONE);

        // when
        client.releaseFromDispatch(config, inProgressCard, sourceCard);

        // then
        assertThat(writeRequests).isEmpty();
    }

    @Test
    void fetchCandidateCardsPopulatesBlockersFromPrerequisiteChecklistAndWritesOneWaitingComment() {
        // given
        configureDependencyBoard("Todo");
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.checklists())
                    .containsExactly(new Card.Checklist(
                            "checklist-1",
                            "Must finish first",
                            List.of(new Card.ChecklistItem("item-1", cardUrl("PREREQ01"), false))));
            assertThat(card.blockedBy()).singleElement().satisfies(blocker -> {
                assertThat(blocker.identifier()).isEqualTo("TRELLO-PREREQ01");
                assertThat(blocker.state()).isEqualTo("Todo");
            });
            assertThat(card.prerequisiteProblems()).isEmpty();
        });
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/PREREQ01?"))
                .hasSize(1);
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .startsWith("POST /1/cards/waiting-card/actions/comments?")
                        .contains("Symphony+Prerequisite+Status")
                        .contains("Status%3A+waiting+for+prerequisites"));
        assertThat(queryValue(writeRequests.getFirst(), "text"))
                .isEqualTo(withFooter(waitingTextForPrerequisite("TRELLO-PREREQ01", "Todo")));
    }

    @MethodSource("currentWaitingStatuses")
    @ParameterizedTest(name = "{0}")
    void fetchCandidateCardsLeavesCurrentPrerequisiteWaitingCommentUnchanged(String scenario, String existingText)
            throws Exception {
        // given
        configureDependencyBoard("Todo");
        configureWaitingCardWithManagedComment(existingText);

        // when
        List<Card> cards = fetchDependencyCandidates();

        // then
        assertWaitingBlockedWithoutProblems(cards);
        assertThat(writeRequests)
                .as("%s: an unchanged status is not rewritten only to add the footer", scenario)
                .isEmpty();
    }

    private static Stream<Arguments> currentWaitingStatuses() {
        String waitingText = waitingTextForPrerequisite("TRELLO-PREREQ01", "Todo");
        return Stream.of(
                Arguments.of("legacy status without footer", waitingText),
                Arguments.of("status with footer", withFooter(waitingText)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "Ready for review" + SYMPHONY_FOOTER,
                " ## Symphony Prerequisite Status\n\nStatus: waiting for prerequisites." + SYMPHONY_FOOTER,
                "Symphony Prerequisite Status" + SYMPHONY_FOOTER
            })
    void prerequisiteSyncNeverUpdatesFooteredCommentsOutsideItsFamily(String otherComment) throws Exception {
        // given
        configureDependencyBoard("Todo");
        configureWaitingCardWithManagedComment(otherComment);
        trello.on("/1/actions/waiting-comment/text", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment\"}");
        });

        // when
        List<Card> cards = fetchDependencyCandidates();

        // then
        assertWaitingBlockedWithoutProblems(cards);
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .as("a separate managed status is created and the other comment stays unchanged")
                        .startsWith("POST /1/cards/waiting-card/actions/comments?"));
    }

    @Test
    void fetchCandidateCardsDoesNotFetchChecklistsForInactiveOpenCards() {
        // given
        trello.remove("/1/boards/board-1/cards/open");
        trello.on("/1/boards/board-1/cards/open", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"inactive-card","name":"Inactive","desc":"","idList":"list-progress","idBoard":"board-1","closed":false,"shortLink":"inactive","shortUrl":"u","url":"u","labels":[],"badges":{"checkItems":1},"pos":1},
                      {"id":"active-card","name":"Active","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"shortLink":"active","shortUrl":"u","url":"u","labels":[],"badges":{"checkItems":0},"pos":2}
                    ]
                    """);
        });
        trello.on("/1/cards/inactive-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("input", Map.of("active_states", List.of("Todo")));

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards)
                .singleElement()
                .satisfies(card -> assertThat(card.id()).isEqualTo("active-card"));
        assertThat(readRequests).noneMatch(request -> request.startsWith("GET /1/cards/inactive-card/checklists"));
    }

    @Test
    void fetchCandidateCardsClearsStaleWaitingMarkerWhenPrerequisiteItemsAreRemoved() {
        // given
        trello.remove("/1/boards/board-1/cards/open");
        trello.on("/1/boards/board-1/cards/open", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"no-prereq-card","name":"Ready","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"shortLink":"ready","shortUrl":"u","url":"u","labels":[],"badges":{"checkItems":0,"comments":1},"pos":1}
                    ]
                    """);
        });
        trello.on("/1/cards/no-prereq-card", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"no-prereq-card","name":"Ready","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"shortLink":"ready","labels":[],"actions":[{"id":"waiting-comment","date":"2026-02-25T20:11:12.000Z","data":{"text":"%s\\n\\nOld waiting text"},"memberCreator":{"username":"codex"}}],"badges":{"checkItems":0,"comments":1},"pos":1}
                    """.formatted(TrelloClient.WAITING_COMMENT_MARKER));
        });
        trello.on("/1/actions/waiting-comment/text", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment\"}");
        });
        var client = new TrelloClient(new JsonMapper());
        var config =
                config("input", Map.of("active_states", List.of("Todo"), "blocker_enforced_states", List.of("Todo")));

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy()).isEmpty();
            assertThat(card.prerequisiteProblems()).isEmpty();
        });
        assertThat(readRequests)
                .anySatisfy(request -> assertThat(request)
                        .startsWith("GET /1/cards/no-prereq-card?")
                        .contains("actions_limit=1000"));
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request).startsWith("PUT /1/actions/waiting-comment/text?"));
        assertThat(queryValue(writeRequests.getFirst(), "value"))
                .contains("Status: prerequisites resolved")
                .doesNotStartWith(TrelloClient.WAITING_COMMENT_MARKER)
                .doesNotContain(TrelloClient.WAITING_COMMENT_MARKER);
        assertThat(writeRequests)
                .noneMatch(request -> request.startsWith("POST /1/cards/no-prereq-card/actions/comments"));
    }

    @Test
    void fetchCandidateCardsUpdatesFirstManagedPrerequisiteStatusCommentWhenSeveralExist() {
        // given
        trello.remove("/1/boards/board-1/cards/open");
        trello.on("/1/boards/board-1/cards/open", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"no-prereq-card","name":"Ready","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"shortLink":"ready","shortUrl":"u","url":"u","labels":[],"badges":{"checkItems":0,"comments":2},"pos":1}
                    ]
                    """);
        });
        trello.on("/1/cards/no-prereq-card", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"no-prereq-card","name":"Ready","desc":"","idList":"list-todo","idBoard":"board-1","closed":false,"shortLink":"ready","labels":[],"actions":[
                      {"id":"waiting-comment-newest","date":"2026-02-25T20:12:12.000Z","data":{"text":"%s\\n\\nNewest waiting text"},"memberCreator":{"username":"codex"}},
                      {"id":"waiting-comment-older","date":"2026-02-25T20:11:12.000Z","data":{"text":"%s\\n\\nOlder waiting text"},"memberCreator":{"username":"codex"}}
                    ],"badges":{"checkItems":0,"comments":2},"pos":1}
                    """.formatted(
                            TrelloClient.WAITING_COMMENT_MARKER, TrelloClient.PREREQUISITE_STATUS_COMMENT_MARKER));
        });
        trello.on("/1/actions/waiting-comment-newest/text", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment-newest\"}");
        });
        trello.on("/1/actions/waiting-comment-older/text", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment-older\"}");
        });
        var client = new TrelloClient(new JsonMapper());
        var config =
                config("input", Map.of("active_states", List.of("Todo"), "blocker_enforced_states", List.of("Todo")));

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy()).isEmpty();
            assertThat(card.prerequisiteProblems()).isEmpty();
        });
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request).startsWith("PUT /1/actions/waiting-comment-newest/text?"));
        assertThat(writeRequests).noneMatch(request -> request.startsWith("PUT /1/actions/waiting-comment-older/text"));
    }

    @Test
    void resolvedPrerequisiteStatusCommentIsUpdatedInPlaceWhenCardBecomesBlockedAgain() throws Exception {
        // given
        configureDependencyBoard("Todo");
        String resolvedStatus = String.join(
                "\n",
                TrelloClient.PREREQUISITE_STATUS_COMMENT_MARKER,
                "",
                "Status: prerequisites resolved.",
                "",
                "Symphony may start this Trello card when other dispatch rules allow.");
        configureWaitingCardWithManagedComment(resolvedStatus);
        trello.on("/1/actions/waiting-comment/text", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment\"}");
        });

        // when
        List<Card> cards = fetchDependencyCandidates();

        // then
        assertWaitingBlockedWithoutProblems(cards);
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request).startsWith("PUT /1/actions/waiting-comment/text?"));
        assertThat(queryValue(writeRequests.getFirst(), "value"))
                .as("a legacy status gains the footer when its owning sync changes it")
                .isEqualTo(withFooter(waitingTextForPrerequisite("TRELLO-PREREQ01", "Todo")));
        assertThat(writeRequests).noneMatch(request -> request.startsWith("POST /1/cards/waiting-card"));
    }

    @Test
    void duplicatePrerequisiteReferencesAreDeduplicatedForLookupAndBlockerState() {
        // given
        configureDependencyBoard("Todo");
        trello.remove("/1/cards/waiting-card/checklists");
        trello.on("/1/cards/waiting-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"checklist-1","name":"Must finish first","checkItems":[
                        {"id":"item-1","name":"%s","state":"incomplete"},
                        {"id":"item-2","name":"PREREQ01","state":"incomplete"}
                      ]}
                    ]
                    """.formatted(cardUrl("PREREQ01")));
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards)
                .singleElement()
                .satisfies(card -> assertThat(card.blockedBy())
                        .singleElement()
                        .satisfies(blocker -> assertThat(blocker.identifier()).isEqualTo("TRELLO-PREREQ01")));
        assertThat(readRequests)
                .filteredOn(request -> request.startsWith("GET /1/cards/PREREQ01?"))
                .hasSize(1);
    }

    @Test
    void missingPrerequisiteUnchecksCompletedItemAndShowsWaitingGuidance() {
        // given
        configureDependencyBoard("Todo", "complete");
        trello.remove("/1/cards/PREREQ01");
        trello.on("/1/cards/PREREQ01", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 404, "{}");
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(blocker -> assertThat(blocker.identifier()).isEqualTo("Missing prerequisite"));
            assertThat(card.prerequisiteProblems())
                    .singleElement()
                    .satisfies(problem -> assertThat(problem.code()).isEqualTo("trello_prerequisite_missing"));
        });
        assertThat(writeRequests)
                .anySatisfy(request ->
                        assertThat(request).isEqualTo("PUT /1/cards/waiting-card/checkItem/item-1?state=incomplete"))
                .anySatisfy(request -> assertThat(request)
                        .startsWith("POST /1/cards/waiting-card/actions/comments?")
                        .contains("Missing+prerequisite"));
    }

    @Test
    void selfPrerequisiteBlocksWithVisibleGuidance() {
        // given
        configureDependencyBoard("Todo");
        trello.remove("/1/cards/waiting-card/checklists");
        trello.on("/1/cards/waiting-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"checklist-1","name":"Must finish first","checkItems":[{"id":"item-1","name":"%s","state":"incomplete"}]}
                    ]
                    """.formatted(cardUrl("WAITING1")));
        });
        trello.on("/1/cards/WAITING1", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"waiting-card","name":"Waiting","desc":"","idList":"dep-todo","idBoard":"dependency-board","closed":false,"shortLink":"WAITING1","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":1},"pos":1}
                    """.formatted(cardUrl("WAITING1"), cardUrl("WAITING1")));
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(blocker -> assertThat(blocker.identifier()).isEqualTo("Self prerequisite"));
            assertThat(card.prerequisiteProblems())
                    .singleElement()
                    .satisfies(problem -> assertThat(problem.code()).isEqualTo("trello_prerequisite_self_reference"));
        });
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .startsWith("POST /1/cards/waiting-card/actions/comments?")
                        .contains("cannot+use+itself+as+a+prerequisite"));
    }

    @Test
    void terminalPrerequisiteSyncsChecklistItemCompleteWithoutBlockingCandidate() {
        // given
        configureDependencyBoard("Done");
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertDonePrerequisiteWithoutProblems(cards);
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request ->
                        assertThat(request).isEqualTo("PUT /1/cards/waiting-card/checkItem/item-1?state=complete"));
    }

    @Test
    void ambiguousPrerequisiteChecklistBlocksCandidateWithVisibleGuidance() {
        // given
        configureAmbiguousPrerequisiteBoard();
        var client = new TrelloClient(new JsonMapper());
        var config = config("ambiguous-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("ambiguous-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(
                            blocker -> assertThat(blocker.identifier()).isEqualTo("Ambiguous prerequisite checklist"));
            assertThat(card.prerequisiteProblems())
                    .singleElement()
                    .satisfies(problem -> assertThat(problem.code())
                            .isEqualTo(TrelloChecklistClassifier.AMBIGUOUS_PREREQUISITE_CODE));
        });
        assertThat(readRequests).noneMatch(request -> request.startsWith("GET /1/cards/AMBIG001?"));
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .startsWith("POST /1/cards/ambiguous-card/actions/comments?")
                        .contains("Checklist+contains+a+Trello+card+reference")
                        .contains("Markdown+links"));
    }

    @Test
    void mixedExactAndProseChecklistBlocksWithoutResolvingOrSyncingExactItem() {
        // given
        configureMixedPrerequisiteBoard(List.of("""
                {"id":"item-exact","name":"%s","state":"incomplete"}
                """.formatted(cardUrl("MIXED01")), """
                {"id":"item-note","name":"Update docs","state":"incomplete"}
                """));
        var client = new TrelloClient(new JsonMapper());
        var config = config("mixed-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("mixed-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertMixedChecklistBlocksWithoutSchedulerLookupOrSync(cards, "MIXED01");
    }

    @Test
    void mixedExactAndMarkdownChecklistBlocksWithoutResolvingOrSyncingExactItem() {
        // given
        configureMixedPrerequisiteBoard(List.of("""
                {"id":"item-exact","name":"%s","state":"incomplete"}
                """.formatted(cardUrl("MIXED02")), """
                {"id":"item-markdown","name":"related to [the card](%s)","state":"incomplete"}
                """.formatted(cardUrl("CTXMARK2"))));
        var client = new TrelloClient(new JsonMapper());
        var config = config("mixed-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("mixed-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertMixedChecklistBlocksWithoutSchedulerLookupOrSync(cards, "MIXED02");
        assertThat(readRequests).noneMatch(request -> request.startsWith("GET /1/cards/CTXMARK2?"));
    }

    @Test
    void prerequisiteChecklistSyncFailureKeepsCardVisibleAsWaiting() {
        // given
        configureDependencyBoard("Done");
        trello.remove("/1/cards/waiting-card/checkItem/item-1");
        trello.on("/1/cards/waiting-card/checkItem/item-1", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");

        // when
        List<Card> cards = client.fetchCandidateCards(config);

        // then
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(blocker -> assertThat(blocker.state()).isEqualTo("Done"));
            assertThat(card.prerequisiteProblems())
                    .singleElement()
                    .satisfies(problem ->
                            assertThat(problem.code()).isEqualTo("trello_prerequisite_checklist_sync_failed"));
        });
        assertThat(writeRequests)
                .anySatisfy(request ->
                        assertThat(request).isEqualTo("PUT /1/cards/waiting-card/checkItem/item-1?state=complete"))
                .anySatisfy(request -> assertThat(request)
                        .startsWith("POST /1/cards/waiting-card/actions/comments?")
                        .contains("Could+not+update+a+prerequisite+checklist+item"));
    }

    @Test
    void resolveBoardIdRejectsClosedBoard() {
        // given
        var client = new TrelloClient(new JsonMapper());
        var config = config("closed-input", Map.of());

        // when
        Throwable thrown = catchThrowable(() -> client.resolveBoardId(config));

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloException.class,
                        exception -> assertThat(exception.code()).isEqualTo("trello_board_closed"));
    }

    @Test
    void activeTerminalAndDispatchOrderingHonorListConfiguration() {
        // given
        var config = config(
                "board-1", Map.of("active_list_ids", List.of("ready", "review"), "terminal_list_ids", List.of("done")));
        Card lowPriorityReview = card("card-3", "TRELLO-c", "Review", "review", 2, BigDecimal.ONE);
        Card highPriorityReview = card("card-1", "TRELLO-a", "Review", "review", 1, BigDecimal.TEN);
        Card highPriorityReady = card("card-2", "TRELLO-b", "Ready", "ready", 1, BigDecimal.ZERO);
        Card done = card("card-4", "TRELLO-d", "Done", "done", null, BigDecimal.ONE);
        var outOfScope = new Card(
                "card-5",
                "TRELLO-e",
                "Out of scope",
                "",
                null,
                "Ready",
                "list",
                "ready",
                "Ready",
                false,
                "other-board",
                false,
                false,
                null,
                "e",
                null,
                null,
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                Instant.parse("2026-01-04T00:00:00Z"),
                Instant.parse("2026-01-04T00:00:00Z"),
                null,
                null,
                BigDecimal.ONE);

        // when
        List<Card> sorted = List.of(lowPriorityReview, highPriorityReady, highPriorityReview).stream()
                .sorted(TrelloClient.dispatchComparator(config))
                .toList();

        // then
        assertThat(TrelloClient.isActive(highPriorityReady, config))
                .as("the high-priority ready card is active")
                .isTrue();
        assertThat(TrelloClient.isTerminal(done, config))
                .as("the done card is terminal")
                .isTrue();
        assertThat(TrelloClient.isActive(done, config))
                .as("the done card is not active")
                .isFalse();
        assertThat(TrelloClient.isActive(outOfScope, config))
                .as("the out-of-scope card is not active")
                .isFalse();
        assertThat(sorted).extracting(Card::identifier).containsExactly("TRELLO-a", "TRELLO-c", "TRELLO-b");
    }

    @Test
    void dispatchOrderingPrioritizesLaterConfiguredActiveStatesBeforePriority() {
        // given
        var config = config("board-1", Map.of("active_states", List.of("Ready for Codex", "In Progress", "Merging")));
        Card highPriorityReady = card("card-1", "TRELLO-a", "Ready for Codex", null, 1, BigDecimal.ZERO);
        Card lowPriorityMerging = card("card-2", "TRELLO-b", "Merging", null, 3, BigDecimal.TEN);
        Card inProgress = card("card-3", "TRELLO-c", "In Progress", null, 2, BigDecimal.ONE);
        Card sameLaneHigherPriority = card("card-4", "TRELLO-d", "Merging", null, 1, BigDecimal.TEN);

        // when
        List<Card> sorted = List.of(highPriorityReady, lowPriorityMerging, inProgress, sameLaneHigherPriority).stream()
                .sorted(TrelloClient.dispatchComparator(config))
                .toList();

        // then
        assertThat(sorted).extracting(Card::identifier).containsExactly("TRELLO-d", "TRELLO-b", "TRELLO-c", "TRELLO-a");
    }

    @MethodSource("specialTerminalCards")
    @ParameterizedTest(name = "{0} remains terminal even with terminal list IDs configured")
    void terminalListIdsDoNotOverrideSpecialTerminalStates(String displayName, Card card) {
        // given
        var config = config("board-1", Map.of("terminal_list_ids", List.of("done")));

        // when
        boolean terminal = TrelloClient.isTerminal(card, config);

        // then
        assertThat(terminal).as(displayName).isTrue();
    }

    private EffectiveConfig config(String boardId, Map<String, Object> trackerOverrides) {
        Map<String, Object> tracker = new HashMap<>(Map.of(
                "active_states", List.of("Todo", "Review", "Ready"),
                "terminal_states", List.of("Done", "Archived", "ArchivedList", "ArchivedBoard", "Deleted"),
                "priority_labels", Map.of("P1", 1, "P2", 2)));
        tracker.putAll(trackerOverrides);
        return TrelloTestConfigs.trackerConfig(tempDir.resolve("WORKFLOW.md"), trello.endpoint(), boardId, tracker)
                .withResolvedBoardId(boardId.equals("input") ? "board-1" : boardId);
    }

    private void replaceRoute(String path, int status, String body) {
        trello.remove(path);
        trello.on(path, exchange -> respond(exchange, status, body));
    }

    private void configureMultiQueueBoard() {
        trello.remove("/1/boards/board-1/lists");
        trello.on(
                "/1/boards/board-1/lists",
                exchange -> respond(
                        exchange,
                        listsJson(
                                trelloList("list-normal", "Normal Queue", 1),
                                trelloList("list-priority", "Priority Queue", 2),
                                trelloList("list-progress", "In Progress", 3))));
    }

    private void configureMultiQueueBoardWithoutNormalQueue() {
        trello.remove("/1/boards/board-1/lists");
        trello.on(
                "/1/boards/board-1/lists",
                exchange -> respond(
                        exchange,
                        listsJson(
                                trelloList("list-priority", "Priority Queue", 2),
                                trelloList("list-progress", "In Progress", 3))));
    }

    private void configureDependencyBoard(String prerequisiteState) {
        configureDependencyBoard(prerequisiteState, "incomplete");
    }

    private void configureDependencyBoard(String prerequisiteState, String checkItemState) {
        String prerequisiteList = "Done".equals(prerequisiteState) ? "dep-done" : "dep-todo";
        trello.on(
                "/1/boards/dependency-input",
                exchange -> respond(exchange, boardJson("dependency-board", "Dependency board", false)));
        trello.on(
                "/1/boards/dependency-board/lists",
                exchange -> respond(
                        exchange, listsJson(trelloList("dep-todo", "Todo", 1), trelloList("dep-done", "Done", 2))));
        trello.on("/1/boards/dependency-board/cards/open", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"waiting-card","name":"Waiting","desc":"","idList":"dep-todo","idBoard":"dependency-board","closed":false,"shortLink":"WAITING1","shortUrl":"%s","url":"%s","labels":[],"badges":{"checkItems":1},"pos":1}
                    ]
                    """.formatted(cardUrl("WAITING1"), cardUrl("WAITING1")));
        });
        trello.on("/1/cards/waiting-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"checklist-1","name":"Must finish first","checkItems":[{"id":"item-1","name":"%s","state":"%s"}]}
                    ]
                    """.formatted(cardUrl("PREREQ01"), checkItemState));
        });
        trello.on("/1/cards/PREREQ01", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"prereq-card","name":"Prerequisite","desc":"","idList":"%s","idBoard":"dependency-board","closed":false,"shortLink":"PREREQ01","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":0},"pos":2}
                    """.formatted(prerequisiteList, cardUrl("PREREQ01"), cardUrl("PREREQ01")));
        });
        trello.on("/1/cards/waiting-card", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"waiting-card","name":"Waiting","desc":"","idList":"dep-todo","idBoard":"dependency-board","closed":false,"shortLink":"WAITING1","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":1},"pos":1}
                    """.formatted(cardUrl("WAITING1"), cardUrl("WAITING1")));
        });
        trello.on("/1/cards/waiting-card/actions/comments", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment\"}");
        });
        trello.on("/1/cards/waiting-card/checkItem/item-1", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"item-1\"}");
        });
    }

    private void configureAmbiguousPrerequisiteBoard() {
        trello.on(
                "/1/boards/ambiguous-input",
                exchange -> respond(exchange, boardJson("ambiguous-board", "Ambiguous board", false)));
        trello.on(
                "/1/boards/ambiguous-board/lists",
                exchange -> respond(
                        exchange,
                        listsJson(trelloList("ambiguous-todo", "Todo", 1), trelloList("ambiguous-done", "Done", 2))));
        trello.on("/1/boards/ambiguous-board/cards/open", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"ambiguous-card","name":"Ambiguous","desc":"","idList":"ambiguous-todo","idBoard":"ambiguous-board","closed":false,"shortLink":"AMBIGWAIT","shortUrl":"%s","url":"%s","labels":[],"badges":{"checkItems":1},"pos":1}
                    ]
                    """.formatted(cardUrl("AMBIGWAIT"), cardUrl("AMBIGWAIT")));
        });
        trello.on("/1/cards/ambiguous-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"ambiguous-checklist","name":"Must finish first","checkItems":[{"id":"ambiguous-item","name":"Wait for %s","state":"incomplete"}]}
                    ]
                    """.formatted(cardUrl("AMBIG001")));
        });
        trello.on("/1/cards/ambiguous-card", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"ambiguous-card","name":"Ambiguous","desc":"","idList":"ambiguous-todo","idBoard":"ambiguous-board","closed":false,"shortLink":"AMBIGWAIT","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":1},"pos":1}
                    """.formatted(cardUrl("AMBIGWAIT"), cardUrl("AMBIGWAIT")));
        });
        trello.on("/1/cards/ambiguous-card/actions/comments", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment\"}");
        });
    }

    private void configureMixedPrerequisiteBoard(List<String> checkItems) {
        trello.on(
                "/1/boards/mixed-input", exchange -> respond(exchange, boardJson("mixed-board", "Mixed board", false)));
        trello.on(
                "/1/boards/mixed-board/lists",
                exchange -> respond(
                        exchange, listsJson(trelloList("mixed-todo", "Todo", 1), trelloList("mixed-done", "Done", 2))));
        trello.on("/1/boards/mixed-board/cards/open", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"mixed-card","name":"Mixed","desc":"","idList":"mixed-todo","idBoard":"mixed-board","closed":false,"shortLink":"MIXWAIT","shortUrl":"%s","url":"%s","labels":[],"badges":{"checkItems":2},"pos":1}
                    ]
                    """.formatted(cardUrl("MIXWAIT"), cardUrl("MIXWAIT")));
        });
        trello.on("/1/cards/mixed-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    [
                      {"id":"mixed-checklist","name":"Must finish first","checkItems":[%s]}
                    ]
                    """.formatted(String.join(",", checkItems)));
        });
        trello.on("/1/cards/MIXED01", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
        trello.on("/1/cards/MIXED02", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
        trello.on("/1/cards/CTXMARK2", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
        trello.on("/1/cards/mixed-card", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"mixed-card","name":"Mixed","desc":"","idList":"mixed-todo","idBoard":"mixed-board","closed":false,"shortLink":"MIXWAIT","shortUrl":"%s","url":"%s","labels":[],"actions":[],"badges":{"checkItems":2},"pos":1}
                    """.formatted(cardUrl("MIXWAIT"), cardUrl("MIXWAIT")));
        });
        trello.on("/1/cards/mixed-card/actions/comments", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, "{\"id\":\"waiting-comment\"}");
        });
        trello.on("/1/cards/mixed-card/checkItem/item-exact", exchange -> {
            writeRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, 500, "{}");
        });
    }

    private static void assertDonePrerequisiteWithoutProblems(List<Card> cards) {
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(blocker -> assertThat(blocker.state()).isEqualTo("Done"));
            assertThat(card.prerequisiteProblems()).isEmpty();
        });
    }

    private static HttpResponse<String> responseWithRetryAfter(String value) {
        HttpResponse<String> response = mock();
        when(response.headers())
                .thenReturn(HttpHeaders.of(Map.of("Retry-After", List.of(value)), (name, headerValue) -> true));
        return response;
    }

    private List<Card> fetchDependencyCandidates() {
        var client = new TrelloClient(new JsonMapper());
        var config = config("dependency-input", Map.of("blocker_enforced_states", List.of("Todo")))
                .withResolvedBoardId("dependency-board");
        return client.fetchCandidateCards(config);
    }

    private void configureWaitingCardWithManagedComment(String text) throws Exception {
        String textJson = new JsonMapper().writeValueAsString(text);
        trello.remove("/1/cards/waiting-card");
        trello.on("/1/cards/waiting-card", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, """
                    {"id":"waiting-card","name":"Waiting","desc":"","idList":"dep-todo","idBoard":"dependency-board","closed":false,"shortLink":"WAITING1","shortUrl":"%s","url":"%s","labels":[],"actions":[{"id":"waiting-comment","date":"2026-02-25T20:11:12.000Z","data":{"text":%s},"memberCreator":{"username":"codex"}}],"badges":{"checkItems":1},"pos":1}
                    """.formatted(cardUrl("WAITING1"), cardUrl("WAITING1"), textJson));
        });
    }

    private void configureWriteCardChecklists(String response) {
        trello.remove("/1/cards/write-card/checklists");
        trello.on("/1/cards/write-card/checklists", exchange -> {
            readRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            respond(exchange, response);
        });
    }

    private void assertWriteCardChecklistsRead() {
        assertThat(readRequests)
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .startsWith("GET /1/cards/write-card/checklists?")
                        .contains("fields=id%2Cname")
                        .contains("checkItem_fields=id%2Cname%2Cstate"));
    }

    private static void assertWaitingBlockedWithoutProblems(List<Card> cards) {
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(blocker -> assertThat(blocker.identifier()).isEqualTo("TRELLO-PREREQ01"));
            assertThat(card.prerequisiteProblems()).isEmpty();
        });
    }

    private void assertMixedChecklistBlocksWithoutSchedulerLookupOrSync(List<Card> cards, String exactLookupId) {
        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card.blockedBy())
                    .singleElement()
                    .satisfies(
                            blocker -> assertThat(blocker.identifier()).isEqualTo("Ambiguous prerequisite checklist"));
            assertThat(card.prerequisiteProblems())
                    .singleElement()
                    .satisfies(problem ->
                            assertThat(problem.code()).isEqualTo(TrelloChecklistClassifier.MIXED_PREREQUISITE_CODE));
        });
        assertThat(readRequests).noneMatch(request -> request.startsWith("GET /1/cards/" + exactLookupId + "?"));
        assertThat(writeRequests)
                .singleElement()
                .satisfies(request -> assertThat(request)
                        .startsWith("POST /1/cards/mixed-card/actions/comments?")
                        .contains("Checklist+mixes+prerequisite+references"));
        assertThat(writeRequests).noneMatch(request -> request.startsWith("PUT /1/cards/mixed-card/checkItem/"));
    }

    private static String waitingTextForPrerequisite(String identifier, String state) {
        return String.join(
                "\n",
                TrelloClient.PREREQUISITE_STATUS_COMMENT_MARKER,
                "",
                "Status: waiting for prerequisites.",
                "",
                "Symphony has not started this Trello card because prerequisite checklists are not resolved.",
                "",
                "Waiting for:",
                "- " + identifier + " (" + state + ")",
                "",
                "Fix by making prerequisite checklist items exactly one bare Trello card reference each, moving notes to a separate checklist, or writing non-prerequisite Trello references as Markdown links.");
    }

    private static String withFooter(String body) {
        return body + SYMPHONY_FOOTER;
    }

    private static String cardUrl(String shortLink) {
        return TRELLO_CARD_URL_PREFIX + shortLink;
    }

    private static String queryValue(String request, String name) {
        int queryStart = request.indexOf('?');
        assertThat(queryStart).as("request has query").isNotNegative();
        for (String part : Splitter.on('&').split(request.substring(queryStart + 1))) {
            int separator = part.indexOf('=');
            String key = separator < 0 ? part : part.substring(0, separator);
            if (key.equals(name)) {
                String value = separator < 0 ? "" : part.substring(separator + 1);
                return URLDecoder.decode(value, StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing query parameter: " + name);
    }

    private static Card card(
            String id, String identifier, String state, String listId, Integer priority, BigDecimal position) {
        return new Card(
                id,
                identifier,
                identifier,
                "",
                priority,
                state,
                "list",
                listId,
                state,
                false,
                "board-1",
                false,
                false,
                null,
                identifier,
                null,
                null,
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                Instant.parse("2026-01-0%sT00:00:00Z".formatted(id.charAt(id.length() - 1))),
                Instant.parse("2026-01-01T00:00:00Z"),
                null,
                null,
                position);
    }

    private static Stream<Arguments> specialTerminalCards() {
        return Stream.of(
                Arguments.of(
                        "archived card",
                        card(
                                "card-6",
                                "TRELLO-archived",
                                "Archived",
                                "card_closed",
                                "todo",
                                "Todo",
                                false,
                                false,
                                true)),
                Arguments.of(
                        "card in archived list",
                        card(
                                "card-7",
                                "TRELLO-archived-list",
                                "ArchivedList",
                                "list_closed",
                                "todo",
                                "Todo",
                                true,
                                false,
                                false)),
                Arguments.of(
                        "card in archived board",
                        card(
                                "card-8",
                                "TRELLO-archived-board",
                                "ArchivedBoard",
                                "board_closed",
                                "todo",
                                "Todo",
                                false,
                                true,
                                false)),
                Arguments.of(
                        "deleted card snapshot",
                        card("card-9", "TRELLO-deleted", "Deleted", "deleted", "todo", "Todo", false, false, false)));
    }

    private static Card card(
            String id,
            String identifier,
            String state,
            String stateSource,
            String listId,
            String listName,
            Boolean listClosed,
            Boolean boardClosed,
            boolean closed) {
        return new Card(
                id,
                identifier,
                identifier,
                "",
                null,
                state,
                stateSource,
                listId,
                listName,
                listClosed,
                "board-1",
                boardClosed,
                closed,
                null,
                identifier,
                null,
                null,
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-01-01T00:00:00Z"),
                null,
                null,
                BigDecimal.ONE);
    }

    private static String cardWithActions(String cardId, String actionsJson) {
        return """
                {"id":"%s","name":"Found","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"found","labels":[],"actions":%s}
                """.formatted(cardId, actionsJson);
    }

    private static String cardWithIdShort(String cardId, String idShortToken) {
        return """
                {"id":"%s","name":"Found","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"found","idShort":%s,"labels":[],"actions":[]}
                """.formatted(cardId, idShortToken);
    }

    /// Every request that reads a list of card payloads for a board fetch.
    private enum BoardCardFetch {
        CANDIDATES("input", "/1/boards/board-1/cards/open", "board-1", "list-todo", TrelloClient::fetchCandidateCards),
        TERMINAL_BOARD_CARDS(
                "terminal-input",
                "/1/boards/terminal-board/cards/all",
                "terminal-board",
                "terminal-done",
                TrelloClient::fetchTerminalCards),
        TERMINAL_ARCHIVED_LIST_CARDS(
                "terminal-input",
                "/1/lists/terminal-archived/cards",
                "terminal-board",
                "terminal-archived",
                TrelloClient::fetchTerminalCards);

        static final String MALFORMED_CARD_ID = "000000000000000000000201";
        static final String VALID_CARD_ID = "000000000000000000000202";

        private final String board;
        private final String path;
        private final String boardId;
        private final String listId;
        private final BiFunction<TrelloClient, EffectiveConfig, List<Card>> fetch;

        BoardCardFetch(
                String board,
                String path,
                String boardId,
                String listId,
                BiFunction<TrelloClient, EffectiveConfig, List<Card>> fetch) {
            this.board = board;
            this.path = path;
            this.boardId = boardId;
            this.listId = listId;
            this.fetch = fetch;
        }

        List<Card> cards(TrelloClient client, EffectiveConfig config) {
            return fetch.apply(client, config);
        }

        String cardJson(String cardId, String extraFields) {
            return """
                    {"id":"%s","name":"Card","idList":"%s","idBoard":"%s","closed":false,"labels":[]%s}
                    """.formatted(cardId, listId, boardId, extraFields);
        }
    }

    // Trello sets these fields, so a malformed value means Trello sent a payload this client does not
    // understand. Each constant replaces one field of an otherwise valid card.
    enum MalformedCardField {
        DUE("\"due\":\"not-a-date\""),
        DATE_LAST_ACTIVITY("\"dateLastActivity\":\"2026-02-24T20:79:12.000Z\""),
        COMMENT_DATE("\"actions\":[{\"id\":\"comment-1\",\"date\":\"yesterday\",\"data\":{\"text\":\"Looks good.\"}}]"),
        TEXT_POSITION("\"pos\":\"top\""),
        // Unlike a blank date, a blank position is not read as absent.
        BLANK_POSITION("\"pos\":\"\""),
        // Jackson reads a JSON number beyond the double range as infinity.
        OVERFLOWING_POSITION("\"pos\":1e400");

        static final String CARD_ID_PREFIX = "malformed-field-probe-";

        private final String jsonField;

        MalformedCardField(String jsonField) {
            this.jsonField = jsonField;
        }

        String cardId() {
            return CARD_ID_PREFIX + name();
        }

        static String cardJson(String cardId) {
            MalformedCardField field = valueOf(cardId.substring(CARD_ID_PREFIX.length()));
            return """
                    {"id":"%s","name":"Found","idList":"lookup-review","idBoard":"lookup-board","closed":false,"shortLink":"found","labels":[],%s}
                    """.formatted(cardId, field.jsonField);
        }
    }

    private static String idShortToken(String scenario) {
        // Raw JSON token for each idShort scenario. Strings are quoted so non-numeric input reaches the
        // client as a JSON string, exactly as a malformed Trello payload would deliver it.
        return switch (scenario) {
            case "whole" -> "7";
            case "whole-float" -> "7.0";
            case "fractional" -> "7.5";
            case "out-of-range" -> "9999999999";
            case "non-numeric" -> "\"abc\"";
            case "unsafe-text" -> "\"a\\\"b" + RIGHT_TO_LEFT_OVERRIDE + "\"";
            default -> throw new IllegalArgumentException("Unknown idShort scenario: " + scenario);
        };
    }

    private static String oldWorkpadActions() {
        return "[" + workpadAction() + "," + regularActions(20).substring(1);
    }

    private static String workpadAction() {
        return """
                {"id":"comment-workpad","date":"2026-02-25T20:00:00.000Z","data":{"text":"## Codex Workpad\\n\\nOlder plan"},"memberCreator":{"username":"codex"}}
                """;
    }

    private static String regularActions(int count) {
        return IntStream.range(0, count)
                .mapToObj(index -> """
                        {"id":"regular-%d","date":"2026-02-25T20:11:12.000Z","data":{"text":"Regular comment %d"},"memberCreator":{"username":"reviewer"}}
                        """.formatted(index, index))
                .collect(Collectors.joining(",", "[", "]"));
    }
}
