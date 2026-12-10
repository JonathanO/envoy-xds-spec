package net.woaf.jono.envoy.testing.conformance;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import org.junit.jupiter.api.Test;

/** Exercises the ADS listener across backend restarts with real loopback sockets. */
class AdsPortForwarderTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final int TIMEOUT_MILLIS = 5000;

    /** The frontend rejects clients before the first backend is attached. */
    @Test
    void rejectsClientsBeforeFirstAttach() throws IOException {
        try (var forwarder = AdsPortForwarder.open(); var client = new Socket()) {
            connect(client, forwarder.port());
            assertThat(client.getInputStream().read(), is(-1));
        }
    }

    /** The same frontend carries traffic to each backend and rejects connections while neither serves it. */
    @Test
    void keepsTheFrontendAcrossBackendRestarts() throws IOException {
        try (var firstBackend = new ServerSocket(0, 0, LOOPBACK);
             var secondBackend = new ServerSocket(0, 0, LOOPBACK);
             var forwarder = AdsPortForwarder.open();
             var firstClient = new Socket()) {
            firstBackend.setSoTimeout(TIMEOUT_MILLIS);
            secondBackend.setSoTimeout(TIMEOUT_MILLIS);
            int frontendPort = forwarder.port();
            forwarder.attach(firstBackend.getLocalPort());
            connect(firstClient, frontendPort);

            try (var peer = firstBackend.accept()) {
                peer.setSoTimeout(TIMEOUT_MILLIS);
                firstClient.getOutputStream().write(11);
                assertThat("client to first backend", peer.getInputStream().read(), is(11));
                peer.getOutputStream().write(12);
                assertThat("first backend to client", firstClient.getInputStream().read(), is(12));

                forwarder.disconnect();
                assertThat("detaches the client", firstClient.getInputStream().read(), is(-1));
                assertThat("detaches the backend", peer.getInputStream().read(), is(-1));
            }

            try (var detachedClient = new Socket()) {
                connect(detachedClient, frontendPort);
                assertThat("rejects clients while detached", detachedClient.getInputStream().read(), is(-1));
            }

            try (var secondClient = new Socket()) {
                forwarder.attach(secondBackend.getLocalPort());
                connect(secondClient, frontendPort);
                try (var peer = secondBackend.accept()) {
                    peer.setSoTimeout(TIMEOUT_MILLIS);
                    secondClient.getOutputStream().write(21);
                    assertThat("client to second backend", peer.getInputStream().read(), is(21));
                    peer.getOutputStream().write(22);
                    assertThat("second backend to client", secondClient.getInputStream().read(), is(22));
                }
            }
        }
    }

    /** A client that closes its connection causes the corresponding backend connection to close. */
    @Test
    void clientCloseDisconnectsTheBackend() throws IOException {
        try (var backend = new ServerSocket(0, 0, LOOPBACK);
             var forwarder = AdsPortForwarder.open();
             var client = new Socket()) {
            backend.setSoTimeout(TIMEOUT_MILLIS);
            forwarder.attach(backend.getLocalPort());
            connect(client, forwarder.port());

            try (var peer = backend.accept()) {
                peer.setSoTimeout(TIMEOUT_MILLIS);
                client.getOutputStream().write(31);
                assertThat("client to backend", peer.getInputStream().read(), is(31));

                client.close();
                assertThat("closes the backend after the client disconnects", peer.getInputStream().read(), is(-1));
            }
        }
    }

    /** A client sees EOF when the attached backend cannot be reached. */
    @Test
    void unavailableBackendClosesTheClient() throws IOException {
        try (var unavailableBackend = SocketChannel.open();
             var forwarder = AdsPortForwarder.open();
             var client = new Socket()) {
            // Reserve the backend port without listening so another process cannot take it.
            unavailableBackend.bind(new InetSocketAddress(LOOPBACK, 0));
            forwarder.attach(unavailableBackend.socket().getLocalPort());
            connect(client, forwarder.port());

            assertThat(client.getInputStream().read(), is(-1));
        }
    }

    /** Closing the forwarder drops an active pair and stops accepting connections on its port. */
    @Test
    void closeReleasesTheFrontendAndActiveConnection() throws IOException {
        try (var backend = new ServerSocket(0, 0, LOOPBACK);
             var forwarder = AdsPortForwarder.open();
             var client = new Socket();
             var probe = new Socket()) {
            backend.setSoTimeout(TIMEOUT_MILLIS);
            int frontendPort = forwarder.port();
            forwarder.attach(backend.getLocalPort());
            connect(client, frontendPort);

            try (var peer = backend.accept()) {
                peer.setSoTimeout(TIMEOUT_MILLIS);
                forwarder.close();

                assertThat("closes the client", client.getInputStream().read(), is(-1));
                assertThat("closes the backend", peer.getInputStream().read(), is(-1));
                var frontendAddress = new InetSocketAddress(LOOPBACK, frontendPort);
                assertThrows(ConnectException.class, () -> probe.connect(frontendAddress, TIMEOUT_MILLIS));
            }
        }
    }

    /** Connects to the stable frontend and bounds subsequent reads so a regression cannot hang the test. */
    private static void connect(Socket socket, int port) throws IOException {
        socket.connect(new InetSocketAddress(LOOPBACK, port), TIMEOUT_MILLIS);
        socket.setSoTimeout(TIMEOUT_MILLIS);
    }
}
