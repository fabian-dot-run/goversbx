package run.fabian.daemon.e2e;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What `sbx create claude --static-mcp goversbx --kit goversbx` must have done inside the sandbox -
 * nothing here was installed by hand. The sandbox's own environment is the oracle (files,
 * `claude mcp list`). Since 0.8 (spec 0006 slice 1, P5/P6) the kit registers no endpoint with the
 * agent and opens no network rule: the tools come through sbx's `mcp-gateway`, and the kit brings
 * the skill, the rule in ~/.claude/CLAUDE.md and the git credential helper.
 */
@Order(2)
@ExtendWith(E2eSuite.class)
class ClaudeKitTest {

    private final E2eEnvironment env = E2eEnvironment.get();

    /** P5: the daemon listens on the host's loopback for the gateway only, and the kit allows no route to it. */
    @Test
    void noSandboxReachesTheDaemonDirectly() {
        for (Sandbox sandbox : new Sandbox[] {env.a, env.b}) {
            String health = sandbox.daemonHealth();
            assertFalse(health.contains("\"ok\""), sandbox + " reaches the daemon's MCP listener directly at "
                    + env.config.daemonUrlFromSandbox() + " - only the sbx MCP gateway on the host should: " + health);
            System.out.println("    direct call from " + sandbox + ": " + health.lines().findFirst().orElse("<nothing>"));
        }
    }

    @Test
    void sandboxTrafficGoesThroughTheSbxProxy() {
        // Without the proxy there is no policy at all - nothing an approval could open.
        String proxy = env.a.sh("echo \"${HTTP_PROXY:-${http_proxy:-unset}}\"").lastLine();
        assertTrue(!proxy.equals("unset") && proxy.startsWith("http"), "no HTTP_PROXY inside " + env.a + ": " + proxy);
    }

    @Test
    void theSandboxHasAnMcpGatewayForTheAgent() {
        String gateway = env.a.sh("echo \"${MCP_GATEWAY_URL:-unset}\"").lastLine();
        assertTrue(gateway.startsWith("http"), "no MCP_GATEWAY_URL inside " + env.a + ": " + gateway);
    }

    @Test
    void claudeSeesTheGatewayAndNoEndpointOfTheKit() {
        Sbx.Result list = env.a.bash(Map.of(), Duration.ofMinutes(2), "claude mcp list 2>&1");
        assertFalse(list.output().contains("goversbx-network"), "claude mcp list still shows a goversbx-network entry:\n" + list.output());
        // sbx wires its gateway into Claude Code itself; the goversbx tools arrive through it.
        assertTrue(list.output().contains("mcp-gateway"), "claude mcp list does not show sbx's mcp-gateway:\n" + list.output());
    }

    @Test
    void theKitWritesNoMcpEntryAndNoPlaceholderIntoClaudesConfig() {
        String claudeJson = env.a.readFile("/home/agent/.claude.json");
        assertFalse(claudeJson.contains("goversbx-network"), "~/.claude.json has a goversbx-network entry:\n" + claudeJson);
        assertFalse(claudeJson.contains("X-Goversbx-Sandbox-Name") || claudeJson.contains("goversbx-sandbox-identity-placeholder"),
                "~/.claude.json carries the identity header of the pre-0.8 kit:\n" + claudeJson);
    }

    @Test
    void kitInstalledTheSkill() {
        String skill = "/home/agent/.claude/skills/goversbx-network-access/SKILL.md";
        assertTrue(env.a.fileExists(skill), "skill missing at " + skill);
        String text = env.a.readFile(skill);
        assertTrue(text.contains("request_network_access"), "skill file does not mention the tool");
        assertFalse(text.contains("goversbx-network` MCP server") || text.contains("mcp__goversbx-network"),
                "the skill still names the tools with the old server prefix");
    }

    @Test
    void kitWroteTheUserMemoryRule() {
        String memory = env.a.readFile("/home/agent/.claude/CLAUDE.md");
        assertTrue(memory.contains("<!-- goversbx:start -->") && memory.contains("request_network_access"),
                "~/.claude/CLAUDE.md has no goversbx rule - Claude would follow the sandbox's own 'ask the user to approve' text:\n" + memory);
        assertTrue(memory.contains("mcp-gateway") && memory.contains("goversbx_setup"),
                "the rule does not say that the tools come through mcp-gateway and that goversbx_setup brings them:\n" + memory);
    }

    @Test
    void kitSetTheGitCredentialHelper() {
        String helper = env.a.sh("cd / && git config --get-all credential.https://gitlab.com.helper 2>&1 || true").output();
        assertTrue(helper.contains("goversbx-gitlab-token-placeholder-v1"), "no goversbx git credential helper for https://gitlab.com in " + env.a + ": " + helper);
    }
}
