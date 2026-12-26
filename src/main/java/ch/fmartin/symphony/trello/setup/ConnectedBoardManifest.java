package ch.fmartin.symphony.trello.setup;

import ch.fmartin.symphony.trello.telemetry.BoardOperation;
import ch.fmartin.symphony.trello.telemetry.TelemetryService;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

record ConnectedBoardManifest(List<ConnectedBoard> boards) {
    static final String FILE_NAME = "connected-boards.json";
    /// The top-level member that holds the rows; its presence marks a file as connected-board data.
    static final String BOARDS_FIELD = "boards";

    ConnectedBoardManifest {
        boards = boards == null ? List.of() : List.copyOf(boards);
    }

    ConnectedBoardManifest withBoard(ConnectedBoard board) {
        return new ConnectedBoardManifest(Stream.concat(
                        boards.stream().filter(existing -> !sameBoardOrWorkflow(existing, board)), Stream.of(board))
                .toList());
    }

    List<ConnectedBoard> boardsReplacedBy(ConnectedBoard board) {
        return boards.stream()
                .filter(existing -> sameBoardOrWorkflow(existing, board))
                .toList();
    }

    /// Adds the board: the resulting manifest, the rows it replaces, and whether the board counts as
    /// newly connected. A replaced row with the same board id means the board was already connected;
    /// replacing only a workflow-path collision or nothing at all is a new registration.
    Registration register(ConnectedBoard board) {
        List<ConnectedBoard> replacedBoards = boardsReplacedBy(board);
        List<ConnectedBoard> disconnectedBoards = replacedBoards.stream()
                .filter(replaced -> !replaced.boardId().equals(board.boardId()))
                .toList();
        boolean newRegistration = disconnectedBoards.size() == replacedBoards.size();
        return new Registration(withBoard(board), replacedBoards, disconnectedBoards, newRegistration);
    }

    /// @param disconnectedBoards the replaced rows that belong to other Trello boards
    record Registration(
            ConnectedBoardManifest manifest,
            List<ConnectedBoard> replacedBoards,
            List<ConnectedBoard> disconnectedBoards,
            boolean newRegistration) {
        /// Names each other board that lost its connection. The URL tells boards with the same name
        /// apart.
        void printDisconnectedBoards(PrintStream out) {
            for (ConnectedBoard board : disconnectedBoards) {
                out.println("Replaced the connection of " + DisplayNames.quotedName(board.boardName()) + " ("
                        + DisplayNames.escapedText(board.boardUrl())
                        + "), because the new connection uses its workflow path.");
            }
        }

        /// Counts the operation once, for a board that was not connected before. A re-import or a
        /// regenerated workflow for a connected board counts nothing.
        void count(TelemetryService telemetry, BoardOperation operation) {
            if (newRegistration) {
                telemetry.recordSuccessfulOperation(operation);
            }
        }
    }

    ConnectedBoardManifest withoutBoard(String boardId) {
        return new ConnectedBoardManifest(boards.stream()
                .filter(board -> !board.boardId().equals(boardId))
                .toList());
    }

    /// The boards that stay connected when a new connection takes the workflow path. Their workflow
    /// paths and server ports stay reserved, also while a file is missing or a worker is stopped.
    ConnectedBoardManifest withoutWorkflow(Path workflowPath) {
        return new ConnectedBoardManifest(boards.stream()
                .filter(board -> !matchesWorkflow(board, workflowPath))
                .toList());
    }

    Set<Integer> serverPorts() {
        return boards.stream().map(ConnectedBoard::serverPort).collect(Collectors.toUnmodifiableSet());
    }

    Optional<ConnectedBoard> findByBoard(String selector) {
        return findAllByBoard(selector).stream().findFirst();
    }

    List<ConnectedBoard> findAllByBoard(String selector) {
        if (selector == null || selector.isBlank()) {
            return List.of();
        }
        List<ConnectedBoard> exactMatches = boards.stream()
                .filter(board -> matchesExactBoardSelector(board, selector))
                .toList();
        if (!exactMatches.isEmpty()) {
            return exactMatches;
        }
        String parsed = TrelloBoardIds.parseConnectedBoardSelector(selector);
        return boards.stream()
                .filter(board -> matchesParsedBoardSelector(board, selector, parsed))
                .toList();
    }

    private static boolean matchesExactBoardSelector(ConnectedBoard board, String selector) {
        return equalsIgnoreCase(board.boardName(), selector)
                || equalsIgnoreCase(board.boardId(), selector)
                || equalsIgnoreCase(board.boardKey(), selector);
    }

    private static boolean matchesParsedBoardSelector(ConnectedBoard board, String selector, String parsed) {
        return equalsIgnoreCase(TrelloBoardIds.parseStoredBoardUrl(board.boardUrl()), selector)
                || matchesBoardIdentifier(board, parsed);
    }

    private static boolean matchesBoardIdentifier(ConnectedBoard board, String identifier) {
        return equalsIgnoreCase(board.boardId(), identifier)
                || equalsIgnoreCase(board.boardKey(), identifier)
                || equalsIgnoreCase(TrelloBoardIds.parseStoredBoardUrl(board.boardUrl()), identifier);
    }

    private static boolean equalsIgnoreCase(String actual, String expected) {
        return actual != null && expected != null && actual.equalsIgnoreCase(expected);
    }

    /// The one connected board that a `--board` selector names; no match or several matches are
    /// expected selector errors.
    ConnectedBoard selectBoard(String selector) {
        return selectBoardIfPresent(selector).orElseThrow(ConnectedWorkflowResolver::notConnected);
    }

    Optional<ConnectedBoard> selectBoardIfPresent(String selector) {
        List<ConnectedBoard> matches = findAllByBoard(selector);
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        if (matches.size() > 1) {
            throw new TrelloBoardSetupException(
                    "setup_worker_board_ambiguous",
                    "Multiple connected boards match --board. Re-run with a board id, short link, or --workflow.");
        }
        return Optional.of(matches.getFirst());
    }

    /// An API-resolved identifier is never a user-facing board name or alias.
    Optional<ConnectedBoard> selectBoardIdIfPresent(String boardId) {
        List<ConnectedBoard> matches = boards.stream()
                .filter(board -> boardId.equals(board.boardId()))
                .limit(2)
                .toList();
        if (matches.size() > 1) {
            throw new TrelloBoardSetupException(
                    "setup_worker_board_ambiguous",
                    "cannot resolve connected board: repair duplicate board identifiers in the manifest");
        }
        return matches.stream().findFirst();
    }

    /// The connected board that a `--workflow` selector names, or empty for a workflow outside the
    /// manifest. Several rows for one workflow are a manifest error the user must repair.
    Optional<ConnectedBoard> selectWorkflow(Path workflowPath) {
        List<ConnectedBoard> matches = findAllByWorkflow(workflowPath);
        if (matches.size() > 1) {
            throw new TrelloBoardSetupException(
                    "setup_worker_workflow_ambiguous",
                    "Multiple connected-board rows reference --workflow. Repair "
                            + FILE_NAME
                            + ", then rerun the command.");
        }
        return matches.stream().findAny();
    }

    Optional<ConnectedBoard> findByWorkflow(Path workflowPath) {
        return findAllByWorkflow(workflowPath).stream().findFirst();
    }

    List<ConnectedBoard> findAllByWorkflow(Path workflowPath) {
        return boards.stream()
                .filter(board -> matchesWorkflow(board, workflowPath))
                .toList();
    }

    /// The connected board that uses the workflow path, unless the Trello board id or short link selects
    /// that same board.
    Optional<ConnectedBoard> otherBoardUsingWorkflow(Path workflowPath, String boardIdOrShortLink) {
        return findAllByWorkflow(workflowPath).stream()
                .filter(board -> !matchesBoardIdentifier(board, boardIdOrShortLink))
                .findAny();
    }

    /// The first generated workflow file name for the board that is free in the directory.
    Path freeWorkflowPath(Path directory, String boardName, String blankFallback) {
        int suffix = 1;
        Path candidate = directory.resolve(WorkflowFileNames.generatedFileName(boardName, blankFallback, suffix));
        while (workflowPathTaken(candidate)) {
            suffix++;
            candidate = directory.resolve(WorkflowFileNames.generatedFileName(boardName, blankFallback, suffix));
        }
        return candidate;
    }

    /// A path that a connected board references stays reserved while its file is missing. Taking it
    /// would replace that board's connection.
    boolean workflowPathTaken(Path workflowPath) {
        return Files.exists(workflowPath.toAbsolutePath().normalize(), LinkOption.NOFOLLOW_LINKS)
                || findByWorkflow(workflowPath).isPresent();
    }

    private static boolean matchesWorkflow(ConnectedBoard board, Path workflowPath) {
        Path managed = board.workflowPath();
        Path source = board.sourceWorkflowPath();
        return (managed != null && PathsEqual.samePath(managed, workflowPath))
                || (source != null && PathsEqual.samePath(source, workflowPath));
    }

    private static boolean sameBoardOrWorkflow(ConnectedBoard first, ConnectedBoard second) {
        return first.boardId().equals(second.boardId())
                || matchesWorkflow(first, second.workflowPath())
                || (second.sourceWorkflowPath() != null && matchesWorkflow(first, second.sourceWorkflowPath()));
    }
}
