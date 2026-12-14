package run.fabian.daemon.mcp;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Sends the response headers of a server-to-client stream ({@code GET} on the MCP endpoint) at
 * once. The SDK's transport opens the stream but writes nothing until the first event, so a client
 * that waits for the headers waits forever - the sbx MCP gateway does exactly that right after
 * {@code initialize}, and {@code sbx create}, {@code sbx mcp load} and {@code sbx exec} hung on it
 * (found by the e2e suite on sbx 0.55.0, 2026-12-09).
 */
final class HeaderFlushingServlet extends HttpServlet {

    private final HttpServlet delegate;

    HeaderFlushingServlet(HttpServlet delegate) {
        this.delegate = delegate;
    }

    @Override
    public void init(ServletConfig config) throws ServletException {
        super.init(config);
        delegate.init(config);
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        delegate.service(request, response);
        if ("GET".equals(request.getMethod()) && request.isAsyncStarted() && !response.isCommitted()) {
            response.flushBuffer();
        }
    }

    @Override
    public void destroy() {
        delegate.destroy();
        super.destroy();
    }
}
