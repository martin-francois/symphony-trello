package ch.fmartin.symphony.trello.workflow;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

public final class CodexSandboxPolicy {

    public static final String TYPE = "type";
    public static final String READ_ONLY = "readOnly";
    public static final String WORKSPACE_WRITE = "workspaceWrite";
    public static final String DANGER_FULL_ACCESS = "dangerFullAccess";
    /// The Codex `SandboxMode` value that `codex.thread_sandbox` uses for the same access level.
    public static final String DANGER_FULL_ACCESS_SANDBOX_MODE = "danger-full-access";
    public static final String NETWORK_ACCESS = "networkAccess";
    public static final String WRITABLE_ROOTS = "writableRoots";
    public static final String TURN_SANDBOX_POLICY = "turn_sandbox_policy";
    public static final String ADDITIONAL_WRITABLE_ROOTS = "additional_writable_roots";

    /// Only builds policy trees for [#bypassesSandbox]; it never reads or writes JSON text.
    private static final ObjectMapper POLICY_JSON = new JsonMapper();

    private CodexSandboxPolicy() {}

    public static void validateCodexSection(@Nullable Object codexValue) {
        validateCodexSection(codexValue, false);
    }

    public static void validateCodexSection(@Nullable Object codexValue, boolean forceDangerFullAccess) {
        if (codexValue == null) {
            return;
        }
        if (!(codexValue instanceof Map<?, ?> codex)) {
            throw invalid("codex must be an object.");
        }
        if (!forceDangerFullAccess && codex.containsKey(TURN_SANDBOX_POLICY)) {
            validateExplicitPolicy(codex.get(TURN_SANDBOX_POLICY));
        }
        if (!forceDangerFullAccess && codex.containsKey(ADDITIONAL_WRITABLE_ROOTS)) {
            validateAdditionalWritableRoots(codex.get(ADDITIONAL_WRITABLE_ROOTS));
        }
    }

    public static boolean hasExplicitPolicy(@Nullable Object codexValue) {
        return codexValue instanceof Map<?, ?> codex && codex.containsKey(TURN_SANDBOX_POLICY);
    }

    public static void validateExplicitPolicy(@Nullable Object value) {
        if (!(value instanceof Map<?, ?> policy) || policy.isEmpty()) {
            throw invalid("codex.turn_sandbox_policy must be an object with a supported type.");
        }
        Object type = policy.get(TYPE);
        if (!(type instanceof String typeName) || typeName.isBlank()) {
            throw invalid("codex.turn_sandbox_policy.type must be readOnly, workspaceWrite, or dangerFullAccess.");
        }
        validateSharedPolicyFields(policy);
        switch (typeName) {
            case READ_ONLY, WORKSPACE_WRITE, DANGER_FULL_ACCESS -> {
                // Supported as an explicit operator-selected policy.
            }
            default ->
                throw invalid("codex.turn_sandbox_policy.type must be readOnly, workspaceWrite, or dangerFullAccess.");
        }
    }

    public static @Nullable JsonNode effectivePolicy(
            ObjectMapper json,
            @Nullable Object configuredPolicy,
            List<Path> additionalWritableRoots,
            boolean forceDangerFullAccess) {
        validateResolvedPolicy(configuredPolicy, additionalWritableRoots, forceDangerFullAccess);
        if (forceDangerFullAccess) {
            ObjectNode danger = json.createObjectNode();
            danger.put(TYPE, DANGER_FULL_ACCESS);
            return danger;
        }

        if (additionalWritableRoots.isEmpty()) {
            return configuredPolicy == null ? null : json.valueToTree(configuredPolicy);
        }
        if (configuredPolicy == null) {
            ObjectNode policy = json.createObjectNode();
            policy.put(TYPE, WORKSPACE_WRITE);
            appendWritableRoots(policy, additionalWritableRoots);
            return policy;
        }
        ObjectNode policy = json.valueToTree(configuredPolicy);
        String type = policy.path(TYPE).asString("");
        if (DANGER_FULL_ACCESS.equals(type)) {
            return policy;
        }
        if (!WORKSPACE_WRITE.equals(type)) {
            throw invalid("additional writable roots require a workspaceWrite sandbox policy.");
        }
        appendWritableRoots(policy, additionalWritableRoots);
        return policy;
    }

    /// Whether Codex runs turns without its sandbox. It reads the turn policy that [#effectivePolicy]
    /// sends with every turn, so the answer cannot drift from what Codex receives. Without a turn
    /// policy, the thread sandbox applies.
    public static boolean bypassesSandbox(
            @Nullable Object threadSandbox,
            @Nullable Object configuredPolicy,
            List<Path> additionalWritableRoots,
            boolean forceDangerFullAccess) {
        JsonNode turnPolicy =
                effectivePolicy(POLICY_JSON, configuredPolicy, additionalWritableRoots, forceDangerFullAccess);
        if (turnPolicy == null) {
            return DANGER_FULL_ACCESS_SANDBOX_MODE.equals(threadSandbox);
        }
        return DANGER_FULL_ACCESS.equals(turnPolicy.path(TYPE).asString(""));
    }

    public static void validateResolvedPolicy(
            @Nullable Object configuredPolicy, List<Path> additionalWritableRoots, boolean forceDangerFullAccess) {
        if (forceDangerFullAccess) {
            return;
        }
        if (configuredPolicy != null) {
            validateExplicitPolicy(configuredPolicy);
        }
        if (additionalWritableRoots.isEmpty()) {
            return;
        }
        validateAdditionalWritableRootsPolicy(configuredPolicy);
    }

    private static void validateSharedPolicyFields(Map<?, ?> policy) {
        Object networkAccess = policy.get(NETWORK_ACCESS);
        if (networkAccess != null && !(networkAccess instanceof Boolean)) {
            throw invalid("codex.turn_sandbox_policy.networkAccess must be true or false.");
        }
        if (policy.containsKey(WRITABLE_ROOTS)) {
            validateStringList("codex.turn_sandbox_policy.writableRoots", policy.get(WRITABLE_ROOTS));
        }
    }

    private static void validateAdditionalWritableRoots(@Nullable Object value) {
        validateStringList("codex.additional_writable_roots", value);
    }

    private static void validateAdditionalWritableRootsPolicy(@Nullable Object policyValue) {
        if (policyValue == null) {
            return;
        }
        if (!(policyValue instanceof Map<?, ?> policy)) {
            return;
        }
        Object type = policy.get(TYPE);
        if (READ_ONLY.equals(type)) {
            throw invalid(
                    "codex.additional_writable_roots require a workspaceWrite or dangerFullAccess sandbox policy.");
        }
    }

    private static void validateStringList(String field, @Nullable Object value) {
        if (!(value instanceof List<?> items)) {
            throw invalid(field + " must be a list of paths.");
        }
        if (items.stream().anyMatch(CodexSandboxPolicy::invalidStringListItem)) {
            throw invalid(field + " must contain only non-blank path strings.");
        }
    }

    private static boolean invalidStringListItem(@Nullable Object item) {
        return !(item instanceof String text) || text.isBlank();
    }

    private static void appendWritableRoots(ObjectNode policy, List<Path> roots) {
        ArrayNode writableRoots = policy.withArray(WRITABLE_ROOTS);
        for (Path root : roots) {
            String text = root.toString();
            if (!containsText(writableRoots, text)) {
                writableRoots.add(text);
            }
        }
    }

    private static boolean containsText(ArrayNode values, String expected) {
        return StreamSupport.stream(values.spliterator(), false).anyMatch(value -> expected.equals(value.asString("")));
    }

    private static InvalidPolicyException invalid(String message) {
        return new InvalidPolicyException(message);
    }

    public static final class InvalidPolicyException extends RuntimeException {
        private InvalidPolicyException(String message) {
            super(message);
        }
    }
}
