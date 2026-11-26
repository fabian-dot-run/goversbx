package run.fabian.daemon.credentialaccess.adapter.network;

import org.junit.jupiter.api.Test;
import run.fabian.daemon.networkaccess.adapter.persistence.InMemoryRequestRepository;
import run.fabian.daemon.networkaccess.api.RequestStatus;
import run.fabian.daemon.networkaccess.application.NetworkAccessService;
import run.fabian.daemon.networkaccess.application.port.SbxPolicyPort;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NetworkAccessHostAdapterTest {

    private static final class FakeSbx implements SbxPolicyPort {
        final List<String> hosts = new CopyOnWriteArrayList<>();
        boolean applied = true;

        @Override
        public Result allowNetwork(String sandboxName, String host) {
            hosts.add(sandboxName + " " + host);
            return new Result(applied, "out");
        }
    }

    @Test
    void allowOpensTheHostAsAnApprovedGrant() {
        FakeSbx sbx = new FakeSbx();
        NetworkAccessService network = new NetworkAccessService(new InMemoryRequestRepository(), sbx);

        new NetworkAccessHostAdapter(network).allow("sb", "gitlab.example.com", "GitLab credential");

        assertEquals(List.of("sb gitlab.example.com"), sbx.hosts);
        assertEquals("GitLab credential", network.list(RequestStatus.APPROVED).getFirst().reason());
    }

    @Test
    void allowFailsWhenSbxDidNotApplyThePolicy() {
        FakeSbx sbx = new FakeSbx();
        sbx.applied = false;
        NetworkAccessService network = new NetworkAccessService(new InMemoryRequestRepository(), sbx);

        assertThrows(IllegalStateException.class,
                () -> new NetworkAccessHostAdapter(network).allow("sb", "gitlab.example.com", "GitLab credential"));
    }
}
