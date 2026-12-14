package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The outcome of one MCP {@code tools/call} made from inside a sandbox: the first text content and
 * the {@code isError} flag, parsed from either a plain JSON-RPC response or the SSE framing the
 * sbx MCP gateway answers in.
 */
record ToolResult(String text, boolean isError, String raw) {

    static ToolResult parse(String body, long rpcId) {
        JsonNode message = response(body, rpcId);
        if (message.has("error")) {
            return new ToolResult(message.path("error").toString(), true, body);
        }
        JsonNode content = message.path("result").path("content");
        if (!content.isArray() || content.isEmpty()) {
            return fail("no content in tool result: " + message);
        }
        return new ToolResult(content.get(0).path("text").asText(), message.path("result").path("isError").asBoolean(false), body);
    }

    /** The JSON-RPC response with this id, from a plain JSON body or from SSE {@code data:} lines. */
    static JsonNode response(String body, long rpcId) {
        String trimmed = body.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("NO-SESSION") || trimmed.equals("NO-GATEWAY")) {
            return fail("MCP call produced no response (" + (trimmed.isEmpty() ? "empty body"
                    : trimmed.equals("NO-GATEWAY") ? "MCP_GATEWAY_URL is not set inside the sandbox"
                    : "initialize returned no session id: " + trimmed)
                    + ") - is the sbx MCP gateway reachable from the sandbox?");
        }
        JsonNode message = null;
        if (trimmed.startsWith("{")) {
            message = Daemon.parse(trimmed);
        } else {
            for (String line : trimmed.split("\n")) {
                if (line.startsWith("data:")) {
                    JsonNode candidate = Daemon.parse(line.substring(5).strip());
                    if (candidate.path("id").asLong(-1) == rpcId) {
                        message = candidate;
                    }
                }
            }
        }
        if (message == null) {
            return fail("no JSON-RPC response with id " + rpcId + " in: " + body);
        }
        return message;
    }

    /**
     * A JSON-RPC error instead of a tool result: the call never reached a tool. From the sbx gateway
     * that is its own trouble with the backend ("session not found", "client is closing", "unknown tool").
     */
    boolean isRpcError() {
        return isError && text.startsWith("{") && text.contains("\"code\"") && text.contains("\"message\"");
    }

    static final String NO_ANSWER = "<no answer: the call through the gateway timed out>";

    /** The call got no answer at all within its time (curl gave up inside the sandbox). */
    boolean timedOut() {
        return text.equals(NO_ANSWER);
    }

    boolean says(String needle) {
        return text.contains(needle);
    }

    /** The requestId the daemon appends to every Approved/Denied/Still pending answer. */
    String requestId() {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("requestId=\"?([0-9a-f-]{36})").matcher(text);
        return m.find() ? m.group(1) : fail("no requestId in tool result: " + text);
    }

    @Override
    public String toString() {
        return (isError ? "[error] " : "") + text;
    }
}
