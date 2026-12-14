package run.fabian.daemon.sandboxidentity.adapter.sbx;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import run.fabian.daemon.sandboxidentity.application.port.SbxMcpGatewayPort.McpState;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SbxCliMcpGatewayAdapterTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void readsModeAndServersFromRealInspectOutput() throws Exception {
        // Shortened from `sbx inspect <name> --format json`, sbx 0.55.0 (2026-12-09).
        String json = """
                {"id":"cc8ec0e8-b7a5-4028-b26d-cc0ea893ad96","name":"idem-1","agent":"shell","state":"running",
                 "network_policy":{"scope":"global"},"mcp_gateway":true,"mcp_mode":"static",
                 "mcp_servers":["goversbx","goversbx-idem-1"],"runtime_mounts":[],"sessions":0}""";

        McpState state = SbxCliMcpGatewayAdapter.parse(json, mapper);

        assertTrue(state.isStatic());
        assertEquals(List.of("goversbx", "goversbx-idem-1"), state.servers());
    }

    @Test
    void aDynamicSandboxWithNothingAttachedIsNotStatic() throws Exception {
        McpState state = SbxCliMcpGatewayAdapter.parse("{\"mcp_mode\":\"dynamic\",\"mcp_servers\":[]}", mapper);

        assertFalse(state.isStatic());
        assertEquals(List.of(), state.servers());
    }

    @Test
    void outputWithoutAModeIsNotReadAsStatic() {
        // An sbx that does not report the mode (older than 0.54) must not pass the static guard.
        assertThrows(Exception.class, () -> SbxCliMcpGatewayAdapter.parse("{\"name\":\"old\"}", mapper));
    }
}
