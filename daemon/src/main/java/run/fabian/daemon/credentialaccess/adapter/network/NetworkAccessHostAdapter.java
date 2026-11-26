package run.fabian.daemon.credentialaccess.adapter.network;

import run.fabian.daemon.credentialaccess.application.port.HostAccessPort;
import run.fabian.daemon.networkaccess.api.NetworkAccessApi;
import run.fabian.daemon.networkaccess.api.NetworkAccessRequestView;

/**
 * {@link HostAccessPort} on the published {@code networkaccess} surface: the provider host is opened
 * as an already-approved network grant, visible in the network-access history.
 */
public final class NetworkAccessHostAdapter implements HostAccessPort {

    private final NetworkAccessApi networkAccess;

    public NetworkAccessHostAdapter(NetworkAccessApi networkAccess) {
        this.networkAccess = networkAccess;
    }

    @Override
    public void allow(String sandbox, String host, String reason) {
        NetworkAccessRequestView view = networkAccess.allowHost(sandbox, host, reason);
        if (Boolean.FALSE.equals(view.sbxApplied())) {
            throw new IllegalStateException("sbx could not open " + host + " for sandbox " + sandbox);
        }
    }
}
