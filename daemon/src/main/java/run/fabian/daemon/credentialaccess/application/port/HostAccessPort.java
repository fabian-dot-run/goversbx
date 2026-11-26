package run.fabian.daemon.credentialaccess.application.port;

/** Driven port: lets the sandbox reach the provider host (adapter: {@code networkaccess.api}). */
public interface HostAccessPort {

    void allow(String sandbox, String host, String reason);
}
