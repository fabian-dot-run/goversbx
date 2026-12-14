package run.fabian.daemon.userdefaults;

import org.junit.jupiter.api.Test;
import run.fabian.daemon.userdefaults.UserDefaultsEditor.Outcome;
import run.fabian.daemon.userdefaults.UserDefaultsEditor.UnusableFileException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Spec 0003 slice 3, scenarios S1-S8, and spec 0006 slice 1, S7 (the anchor), at the text level. */
class UserDefaultsEditorTest {

    private static final String KIT = "/opt/homebrew/opt/goversbx/share/goversbx/kits/goversbx";
    private static final String URL = "http://127.0.0.1:8787/mcp/setup";
    /** The goversbx MCP entry as goversbx writes it, on the default port. */
    private static final String ANCHOR = "mcp:\n  servers:\n    - name: goversbx\n      url: " + URL + "\n";
    private static final String FLOW_ANCHOR = "{name: goversbx, url: \"" + URL + "\"}";
    /** A file whose agent and kit entry are in order - what is left to look at is the anchor. */
    private static final String BASE = "agent: claude\nworkspace: .\nkits:\n  - source: " + KIT + "\n";

    private static UserDefaultsEditor editor() {
        return new UserDefaultsEditor(KIT, 8787, null);
    }

    private static UserDefaultsEditor editor(int port) {
        return new UserDefaultsEditor(KIT, port, null);
    }

    /** The edit gives {@code expected}, and that text needs no further change. */
    private static Outcome assertEdit(String expected, String original) {
        Outcome outcome = editor().edit(original);
        assertEquals(expected, outcome.text());
        Outcome again = editor().edit(expected);
        assertFalse(again.changed(), "a second run changes nothing");
        assertTrue(again.findings().isEmpty(), again.findings().toString());
        return outcome;
    }

    @Test
    void aMissingFileIsCreatedWithAgentWorkspaceTheKitAndTheAnchor() {
        Outcome outcome = new UserDefaultsEditor(KIT, 8787, "claude").create();

        assertEquals("""
                schemaVersion: "1"
                agent: claude
                workspace: ${{ env.projectDir }}
                kits:
                  - source: %s
                mcp:
                  servers:
                    - name: goversbx
                      url: http://127.0.0.1:8787/mcp/setup
                """.formatted(KIT), outcome.text());
        assertFalse(editor().edit(outcome.text()).changed(), "a created file needs no further change");
    }

    @Test
    void aMissingFileWithoutAnAgentIsNotCreated() {
        Outcome outcome = editor().create();

        assertTrue(outcome.agentMissing());
        assertFalse(outcome.changed());
    }

    @Test
    void theEntriesAreAppendedAndEveryOtherByteStays() {
        String original = """
                # my defaults
                schemaVersion: "1"
                agent: 'codex'   # quoted on purpose

                workspace: ${{ env.projectDir }}
                kits:
                  # browsers
                  - docker.io/sbx/playwright:1.61.1
                  - source: /Users/me/kits/other   # mine
                    args:
                      level: "3"

                # trailing comment
                env:
                  FOO: bar
                """;

        Outcome outcome = assertEdit(original.replace("      level: \"3\"\n", "      level: \"3\"\n  - source: " + KIT + "\n") + ANCHOR, original);

        assertEquals(List.of("goversbx kit added", "goversbx MCP entry added"), outcome.findings());
    }

    @Test
    void aStalePathIsCorrectedInPlace() {
        String original = """
                agent: claude
                workspace: .
                kits:
                  - docker.io/sbx/playwright:1.61.1
                  - source: "/Users/me/IdeaProjects/goversbx/sandbox-kit/kits/goversbx"  # checkout
                    args: {gitlabUrl: "https://gitlab.example.com"}
                  - other
                """ + ANCHOR;

        Outcome outcome = assertEdit(original.replace("\"/Users/me/IdeaProjects/goversbx/sandbox-kit/kits/goversbx\"", KIT), original);

        assertEquals(1, outcome.findings().size());
        assertTrue(outcome.findings().get(0).startsWith("goversbx kit path corrected to " + KIT));
    }

    @Test
    void aPlainStringEntryIsCorrectedToo() {
        String original = "agent: claude\nworkspace: .\nkits:\n- /old/kits/goversbx/\n- other\n" + ANCHOR;

        assertEdit("agent: claude\nworkspace: .\nkits:\n- " + KIT + "\n- other\n" + ANCHOR, original);
    }

    @Test
    void ofSeveralEntriesTheFirstIsKeptWithItsExtraKeys() {
        String original = """
                agent: claude
                workspace: .
                kits:
                  - /old/kits/goversbx
                  # between
                  - source: %s
                    args:
                      gitlabUrl: https://gitlab.example.com
                  - other
                """.formatted(KIT) + ANCHOR;

        Outcome outcome = assertEdit("""
                agent: claude
                workspace: .
                kits:
                  - %s
                  # between
                  - other
                """.formatted(KIT) + ANCHOR, original);

        assertEquals(2, outcome.findings().size());
    }

    @Test
    void theFirstOfSeveralKeepsItsOtherArgs() {
        String original = """
                agent: claude
                workspace: .
                kits:
                  - source: %s
                    args:
                      gitlabUrl: https://gitlab.example.com
                  - %s
                """.formatted(KIT, KIT) + ANCHOR;

        assertEdit("""
                agent: claude
                workspace: .
                kits:
                  - source: %s
                    args:
                      gitlabUrl: https://gitlab.example.com
                """.formatted(KIT) + ANCHOR, original);
    }

    /** 0.8.0: the kit has no daemonPort/daemonHost any more; an entry that pins one is rewritten. */
    @Test
    void theArgsTheKitNoLongerHasAreRemovedAndOtherArgsStay() {
        String head = "agent: claude\nworkspace: .\nkits:\n  - source: " + KIT + "\n";
        String only = head + "    args:\n      daemonPort: \"9001\"\n  - other\n" + ANCHOR;
        String both = head + "    args:\n      daemonHost: gateway.internal\n      daemonPort: \"9001\"\n" + ANCHOR;
        String withOthers = head + "    args:\n      daemonPort: \"9001\"  # was moved\n      gitlabUrl: https://gitlab.example.com\n      daemonHost: h\n" + ANCHOR;
        String flowArgs = head + "    args: {daemonPort: \"9001\"}\n  - other\n" + ANCHOR;
        String flowArgsMixed = head + "    args: {daemonPort: \"9001\", gitlabUrl: \"https://g.example\", daemonHost: h}\n" + ANCHOR;
        String flowNeighbours = head + "    args: {gitlabUrl: \"https://g.example\", daemonHost: h, daemonPort: \"9001\"}\n" + ANCHOR;

        Outcome outcome = assertEdit(head + "  - other\n" + ANCHOR, only);
        assertEquals(List.of("daemonPort removed from the goversbx kit entry (the kit has no such arg any more)"), outcome.findings());
        assertEquals(2, assertEdit(head + ANCHOR, both).findings().size());
        assertEdit(head + "    args:\n      gitlabUrl: https://gitlab.example.com\n" + ANCHOR, withOthers);
        assertEdit(head + "  - other\n" + ANCHOR, flowArgs);
        assertEdit(head + "    args: {gitlabUrl: \"https://g.example\"}\n" + ANCHOR, flowArgsMixed);
        assertEdit(head + "    args: {gitlabUrl: \"https://g.example\"}\n" + ANCHOR, flowNeighbours);
    }

    @Test
    void theEntryGoversbxWroteIntoAFlowListLosesItsPortToo() {
        // What 0.7.0 wrote for a flow list and a daemon on another port.
        String original = "agent: claude\nworkspace: .\nkits: [a, {source: \"" + KIT + "\", args: {daemonPort: \"9001\"}}]\n" + ANCHOR;
        String stale = "agent: claude\nworkspace: .\nkits: [{source: /old/kits/goversbx, args: {daemonPort: \"9001\", gitlabUrl: \"https://g.example\"}}]\n" + ANCHOR;

        assertEdit("agent: claude\nworkspace: .\nkits: [a, {source: \"" + KIT + "\"}]\n" + ANCHOR, original);
        assertEdit("agent: claude\nworkspace: .\nkits: [{source: \"" + KIT + "\", args: {gitlabUrl: \"https://g.example\"}}]\n" + ANCHOR, stale);
    }

    @Test
    void aFileWithoutKitsGetsTheListAppended() {
        String original = "schemaVersion: \"1\"\nagent: claude\nworkspace: .";

        assertEdit(original + "\nkits:\n  - source: " + KIT + "\n" + ANCHOR, original);
        assertEdit("agent: claude\nworkspace: .\nkits:\n  - source: " + KIT + "\nenv:\n  A: b\n" + ANCHOR,
                "agent: claude\nworkspace: .\nkits:\nenv:\n  A: b\n");
    }

    @Test
    void flowListsAreExtendedInPlace() {
        assertEdit("agent: claude\nworkspace: .\nkits: [a, \"" + KIT + "\"]\n" + ANCHOR,
                "agent: claude\nworkspace: .\nkits: [a]\n" + ANCHOR);
        assertEdit("agent: claude\nworkspace: .\nkits: [\"" + KIT + "\"]\n" + ANCHOR,
                "agent: claude\nworkspace: .\nkits: []\n" + ANCHOR);
        assertEdit("agent: claude\nworkspace: .\nkits: [a, \"" + KIT + "\"]\n" + ANCHOR,
                "agent: claude\nworkspace: .\nkits: [a, /x/kits/goversbx]\n" + ANCHOR);
    }

    // ---- the anchor (spec 0006 slice 1, P3) ----

    @Test
    void theAnchorIsAddedNextToTheUsersOwnServers() {
        String mine = "    - name: mine   # keep\n      url: https://mcp.example.com/mcp\n      headers:\n        A: b\n";

        Outcome outcome = assertEdit(BASE + "mcp:\n  servers:\n" + mine + "    - name: goversbx\n      url: " + URL + "\n\n# end\n",
                BASE + "mcp:\n  servers:\n" + mine + "\n# end\n");
        assertEquals(List.of("goversbx MCP entry added"), outcome.findings());

        assertEdit(BASE + "mcp:\n  servers:\n  - goversbx-other\n  - name: goversbx-2\n    url: x\n  - name: goversbx\n    url: " + URL + "\n",
                BASE + "mcp:\n  servers:\n  - goversbx-other\n  - name: goversbx-2\n    url: x\n");
    }

    @Test
    void theAnchorFindsItsPlaceInAnMcpBlockWithoutServers() {
        assertEdit(BASE + "mcp:\n  other: 1\n  servers:\n    - name: goversbx\n      url: " + URL + "\nenv:\n  A: b\n",
                BASE + "mcp:\n  other: 1\nenv:\n  A: b\n");
        assertEdit(BASE + ANCHOR + "env:\n  A: b\n", BASE + "mcp:\nenv:\n  A: b\n");
        assertEdit(BASE + ANCHOR, BASE + "mcp:\n  servers:\n");
        assertEdit(BASE + ANCHOR, BASE + "mcp:\n  servers:");
    }

    @Test
    void flowStyleMcpIsExtendedInPlace() {
        assertEdit(BASE + "mcp: {servers: [{name: mine, url: \"https://x.example/mcp\"}, " + FLOW_ANCHOR + "]}\n",
                BASE + "mcp: {servers: [{name: mine, url: \"https://x.example/mcp\"}]}\n");
        assertEdit(BASE + "mcp: {servers: [" + FLOW_ANCHOR + "]}\n", BASE + "mcp: {}\n");
        assertEdit(BASE + "mcp: {a: b, servers: [" + FLOW_ANCHOR + "]}\n", BASE + "mcp: {a: b}\n");
        assertEdit(BASE + "mcp:\n  servers: [" + FLOW_ANCHOR + "]\n", BASE + "mcp:\n  servers: []\n");
    }

    @Test
    void theAnchorFollowsTheDaemonsPort() {
        String moved = "http://127.0.0.1:9001/mcp/setup";

        Outcome outcome = editor(9001).edit(BASE + ANCHOR + "env:\n  A: b\n");

        assertEquals(BASE + ANCHOR.replace(URL, moved) + "env:\n  A: b\n", outcome.text());
        assertEquals(List.of("goversbx MCP entry URL set to " + moved + " (was " + URL
                + ") - sandboxes created with the old URL have to be created again"), outcome.findings());
        assertFalse(editor(9001).edit(outcome.text()).changed());
        assertEquals(BASE + ANCHOR, editor().edit(outcome.text().replace("env:\n  A: b\n", "")).text(), "and back");

        assertEdit(BASE + "mcp:\n  servers:\n    - name: goversbx\n      url: " + URL + "  # ours\n      headers: {A: b}\n",
                BASE + "mcp:\n  servers:\n    - name: goversbx\n      url: \"https://somewhere.else/mcp\"  # ours\n      headers: {A: b}\n");
        assertEdit(BASE + "mcp: {servers: [" + FLOW_ANCHOR + "]}\n", BASE + "mcp: {servers: [{name: goversbx, url: http://old/mcp}]}\n");
    }

    @Test
    void anAnchorWithoutAUrlGetsOneAndDuplicatesGo() {
        assertEdit(BASE + "mcp:\n  servers:\n    - name: goversbx\n      url: " + URL + "\n    - name: z\n      url: u\n",
                BASE + "mcp:\n  servers:\n    - name: goversbx\n    - name: z\n      url: u\n");
        assertEdit(BASE + "mcp:\n  servers: [{name: goversbx, url: \"" + URL + "\"}]\n", BASE + "mcp:\n  servers: [{name: goversbx}]\n");

        Outcome outcome = assertEdit(BASE + "mcp:\n  servers:\n    - name: goversbx\n      url: " + URL + "\n    # between\n    - name: z\n      url: u\n",
                BASE + "mcp:\n  servers:\n    - name: goversbx\n      url: " + URL + "\n    # between\n    - name: goversbx\n      url: http://127.0.0.1:1/mcp/setup\n    - name: z\n      url: u\n");
        assertEquals(List.of("duplicate goversbx MCP entry removed"), outcome.findings());
    }

    @Test
    void anMcpBlockThatCannotBeEditedIsRefused() {
        assertThrows(UnusableFileException.class, () -> editor().edit(BASE + "mcp: nope\n"), "mcp is a string");
        assertThrows(UnusableFileException.class, () -> editor().edit(BASE + "mcp:\n  - a\n"), "mcp is a list");
        assertThrows(UnusableFileException.class, () -> editor().edit(BASE + "mcp:\n  servers: nope\n"), "servers is a string");
        assertThrows(UnusableFileException.class, () -> editor().edit(BASE + "mcp:\n  servers:\n    a: b\n"), "servers is a mapping");
        assertThrows(UnusableFileException.class,
                () -> editor().edit(BASE + "mcp:\n  servers:\n    - name: goversbx\n      url: [a]\n"), "url is a list");
        assertThrows(UnusableFileException.class,
                () -> editor().edit(BASE + "mcp:\n  servers: [{name: goversbx, url: \"" + URL + "\"}, {name: goversbx}]\n"), "duplicates in a flow list");
    }

    // ---- the rest of the file ----

    @Test
    void anEmptyOrCommentOnlyFileIsFilled() {
        UserDefaultsEditor withAgent = new UserDefaultsEditor(KIT, 8787, "claude");

        assertEquals("# mine\nschemaVersion: \"1\"\nagent: claude\nkits:\n  - source: " + KIT + "\n" + ANCHOR, withAgent.edit("# mine\n").text());
        assertTrue(editor().edit("").agentMissing());
    }

    @Test
    void whatCannotBeEditedIsRefused() {
        assertThrows(UnusableFileException.class, () -> editor().edit("agent: [claude\n"), "not YAML");
        assertThrows(UnusableFileException.class, () -> editor().edit("- a\n- b\n"), "top level is a list");
        assertThrows(UnusableFileException.class, () -> editor().edit("agent: claude\nkits:\n  a: b\n"), "kits is a mapping");
        assertThrows(UnusableFileException.class, () -> editor().edit("agent: claude\nkits: nope\n"), "kits is a string");
        assertThrows(UnusableFileException.class, () -> editor().edit("{agent: claude}\n"), "a flow mapping cannot take a key");
        assertThrows(UnusableFileException.class,
                () -> editor().edit("agent: claude\nkits:\n  - args:\n      daemonPort: \"1\"\n    source: " + KIT + "\n" + ANCHOR),
                "args on the entry's first line cannot be cut out");
        assertThrows(UnusableFileException.class,
                () -> editor().edit("agent: claude\nkits:\n  - source: " + KIT + "\n    args: nope\n" + ANCHOR), "args is a string");
    }

    @Test
    void aCorrectFileNeedsNothing() {
        Outcome outcome = editor().edit(BASE + ANCHOR);

        assertFalse(outcome.changed());
        assertTrue(outcome.findings().isEmpty());
        assertTrue(outcome.notes().isEmpty());
    }

    @Test
    void anExistingAgentIsNeverChangedAndAMissingOneIsWrittenOrAskedFor() {
        String withAgent = "agent: codex\nworkspace: .\nkits:\n  - " + KIT + "\n" + ANCHOR;
        String without = "workspace: .\nkits:\n  - " + KIT + "\n" + ANCHOR;

        Outcome kept = new UserDefaultsEditor(KIT, 8787, "claude").edit(withAgent);
        assertFalse(kept.changed());
        assertEquals(List.of("note: the default agent stays codex (not changed to claude)"), kept.notes());

        assertTrue(editor().edit(without).agentMissing());
        Outcome written = new UserDefaultsEditor(KIT, 8787, "claude").edit(without);
        assertEquals(without + "agent: claude\n", written.text());
        assertEquals(List.of("default agent set to claude"), written.findings());
    }

    @Test
    void aMissingWorkspaceIsAWarningNotAChange() {
        Outcome outcome = editor().edit("agent: claude\nkits:\n  - " + KIT + "\n" + ANCHOR);

        assertFalse(outcome.changed());
        assertTrue(outcome.findings().isEmpty());
        assertEquals(1, outcome.notes().size());
        assertTrue(outcome.notes().get(0).startsWith("warning: no 'workspace'"));
    }

    @Test
    void nonAsciiTextBeforeTheEntriesDoesNotShiftTheSplice() {
        String original = "# Grüße 🙂 von mir\nagent: claude\nworkspace: .\nkits:\n  - /älter/kits/goversbx  # 🙂\n  - other\n"
                + "mcp:\n  servers:\n    - name: goversbx  # 🙂\n      url: http://alt/mcp\n";

        assertEdit(original.replace("/älter/kits/goversbx", KIT).replace("http://alt/mcp", URL), original);
    }

    @Test
    void aPathThatNeedsQuotesIsQuoted() {
        String kit = "/Users/me/My Apps/share/goversbx/kits/goversbx";
        Outcome outcome = new UserDefaultsEditor(kit, 8787, null).edit("agent: claude\nworkspace: .\n");

        assertEquals("agent: claude\nworkspace: .\nkits:\n  - source: \"" + kit + "\"\n" + ANCHOR, outcome.text());
        assertEquals(List.of(kit), UserDefaultsEditor.kitSources(outcome.text()));
    }

    @Test
    void kitSourcesAndAgentAreRead() {
        String text = "agent: omp\nkits:\n  - a\n  - source: /b/kits/goversbx\n    args: {x: y}\n  - {nope: 1}\n";

        assertEquals(List.of("a", "/b/kits/goversbx"), UserDefaultsEditor.kitSources(text));
        assertEquals("omp", UserDefaultsEditor.agentOf(text).orElseThrow());
        assertTrue(UserDefaultsEditor.agentOf("workspace: .\n").isEmpty());
        assertTrue(UserDefaultsEditor.isGoversbxKit("/b/kits/goversbx/"));
        assertFalse(UserDefaultsEditor.isGoversbxKit("/b/kits/goversbx-old"));
    }
}
