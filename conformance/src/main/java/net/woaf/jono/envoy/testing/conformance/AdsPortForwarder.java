package net.woaf.jono.envoy.testing.conformance;

import com.google.common.base.Preconditions;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardSocketOptions;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.HashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Keeps Envoy's ADS port bound while the local gRPC server is stopped or replaced. */
final class AdsPortForwarder implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(AdsPortForwarder.class);
    /** Bounds the wait when a local backend drops the connection attempt instead of refusing it. */
    private static final int BACKEND_CONNECT_TIMEOUT_MILLIS = 2000;

    private final ServerSocketChannel listener;
    private final Selector selector;
    @GuardedBy("this")
    private final Set<Connection> connections = new HashSet<>();
    /** The backend port, or zero while detached. */
    @GuardedBy("this")
    private int targetPort;

    private AdsPortForwarder(ServerSocketChannel listener, Selector selector) {
        this.listener = listener;
        this.selector = selector;
    }

    /** Reserves an ephemeral port and starts accepting connections. Connections are rejected until a backend is attached. */
    static AdsPortForwarder open() throws IOException {
        var selector = Selector.open();
        @Nullable ServerSocketChannel listener = null;
        try {
            listener = ServerSocketChannel.open();
            listener.bind(new InetSocketAddress(0));
            listener.configureBlocking(false);
            listener.register(selector, SelectionKey.OP_ACCEPT);
            var forwarder = new AdsPortForwarder(listener, selector);
            startDaemon("ads-accept-" + forwarder.port(), forwarder::acceptConnections);
            return forwarder;
        } catch (IOException | RuntimeException | Error e) {
            if (listener != null) {
                closeResource(listener);
            }
            closeResource(selector);
            throw e;
        }
    }

    int port() {
        return listener.socket().getLocalPort();
    }

    /** Attaches a listening loopback backend. Requires the forwarder to be open and detached. */
    synchronized void attach(int port) throws IOException {
        Preconditions.checkArgument(port > 0 && port <= 65535, "Invalid ADS backend port: %s", port);
        Preconditions.checkState(targetPort == 0, "Disconnect the previous ADS backend before attaching a new one");
        // Discard clients already queued while detached, even if the accept thread has not run yet.
        @Nullable SocketChannel pending;
        while ((pending = listener.accept()) != null) {
            closeResource(pending);
        }
        targetPort = port;
    }

    /** Closes both ends of active connections, including pending backend connects, and rejects new clients. */
    synchronized void disconnect() {
        targetPort = 0;
        connections.forEach(Connection::close);
        connections.clear();
    }

    /** Releases the listening port and any active connections, unblocking the accept and relay threads. */
    @Override
    public synchronized void close() {
        closeResource(listener);
        closeResource(selector);
        disconnect();
    }

    /** Waits for clients without holding the monitor needed by attach, disconnect and close. */
    private void acceptConnections() {
        try {
            while (selector.isOpen()) {
                if (selector.select() > 0) {
                    selector.selectedKeys().clear();
                    acceptConnection();
                }
            }
        } catch (ClosedSelectorException ignored) {
            // Close can race with select or clearing the selected keys.
        } catch (IOException e) {
            log.warn("ADS forwarder on port {} stopped accepting connections", port(), e);
        } finally {
            close();
        }
    }

    /**
     * Rejects a waiting client or registers both channels before a worker connects to the backend.
     * A failed accept leaves the listener available for the next client.
     */
    private synchronized void acceptConnection() throws IOException {
        if (!listener.isOpen()) {
            return;
        }
        @Nullable SocketChannel client;
        try {
            client = listener.accept();
        } catch (IOException e) {
            if (listener.isOpen()) {
                log.debug("Could not accept an ADS client on port {}", port(), e);
            }
            return;
        }
        if (client == null) {
            return;
        }
        if (targetPort == 0) {
            closeResource(client);
            return;
        }
        SocketChannel backend;
        try {
            backend = SocketChannel.open();
        } catch (IOException | RuntimeException | Error e) {
            closeResource(client);
            throw e;
        }
        var connection = new Connection(client, backend);
        int backendPort = targetPort;
        connections.add(connection);
        try {
            startDaemon("ads-from-backend-" + port(), () -> forward(connection, backendPort));
        } catch (RuntimeException | Error e) {
            closeConnection(connection);
            throw e;
        }
    }

    /** Relays until either end disconnects, or closes the client if the backend cannot be reached promptly. */
    private void forward(Connection connection, int backendPort) {
        try {
            connection.client().setOption(StandardSocketOptions.TCP_NODELAY, true);
            connection.backend().setOption(StandardSocketOptions.TCP_NODELAY, true);
            var client = connection.client().socket();
            var backend = connection.backend().socket();
            backend.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), backendPort), BACKEND_CONNECT_TIMEOUT_MILLIS);
            startDaemon("ads-to-backend-" + port(), () -> relay(connection, client, backend));
            relay(connection, backend, client);
        } catch (IOException e) {
            log.debug("Could not connect the ADS forwarder to backend port {}", backendPort, e);
        } finally {
            closeConnection(connection);
        }
    }

    /** Copies one direction of the ADS transport; EOF or a socket error ends the connection in both directions. */
    private void relay(Connection connection, Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException ignored) {
            // The other relay or disconnect() can close the sockets while this relay is blocked on I/O.
        } finally {
            closeConnection(connection);
        }
    }

    /** Closes the pair once, whether a relay or the harness is the first to notice the disconnect. */
    private synchronized void closeConnection(Connection connection) {
        if (connections.remove(connection)) {
            connection.close();
        }
    }

    /** Starts a forwarder thread that does not keep the test JVM alive. */
    private static void startDaemon(String name, Runnable action) {
        var thread = new Thread(action, name);
        thread.setDaemon(true);
        thread.start();
    }

    /** Releases a forwarder resource without preventing the other resources from being closed. */
    private static void closeResource(Closeable resource) {
        try {
            resource.close();
        } catch (IOException e) {
            log.warn("Failed to close an ADS forwarder resource", e);
        }
    }

    /** Both channels for one client, including the open backend channel before it is connected. */
    private record Connection(SocketChannel client, SocketChannel backend) {

        /** Closes both sockets to unblock any connect or relay in progress. */
        void close() {
            closeResource(client);
            closeResource(backend);
        }
    }
}
