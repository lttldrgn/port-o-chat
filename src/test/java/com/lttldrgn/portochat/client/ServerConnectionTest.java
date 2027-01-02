/*
 *  This file is a part of port-o-chat.
 * 
 *  port-o-chat is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.lttldrgn.portochat.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.encryption.EncryptionManager;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import com.lttldrgn.portochat.server.Server;
import java.io.DataOutputStream;
import java.io.File;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the client's connection, against sockets that act as a server and with
 * real clients on a real server
 */
class ServerConnectionTest {

    /** Keeps test keys out of the real settings */
    @TempDir
    private Path directory;

    @Test
    void listenerIsToldWhenServerClosesConnection() throws Exception {
        CompletableFuture<Object> lost = new CompletableFuture<>();
        ServerDataListener listener = listenFor("serverConnectionLost", lost);

        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection(directory);
            connection.addDataListener(listener);
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try {
                serverSocket.accept().close();
                assertSame(connection, lost.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    @Test
    void listenerIsToldWhenChannelDoesNotExist() throws Exception {
        CompletableFuture<Object> missing = new CompletableFuture<>();
        ServerDataListener listener = listenFor("channelDoesNotExist", missing);

        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection(directory);
            connection.addDataListener(listener);
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try (Socket client = serverSocket.accept()) {
                sendUnencrypted(client, ProtoUtil.createChannelDoesNotExistError("#gone"));
                assertEquals("#gone", missing.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    @Test
    void unencryptedMessagesAreIgnoredAfterKeyExchange() throws Exception {
        EncryptionManager encryption = EncryptionManager.getInstance();
        CompletableFuture<Object> missing = new CompletableFuture<>();
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection(directory);
            connection.setUsername("strict");
            connection.addDataListener(listenFor("channelDoesNotExist", missing));
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try (Socket client = serverSocket.accept()) {
                // Same process, so the client's public key is known here
                PublicKey clientKey = encryption.getClientPublicKey(encryption.getClientEncodedPublicKey());
                SecretKey key = encryption.generateServerSecretKey();
                sendUnencrypted(client, ProtoUtil.createHello(Settings.PROTOCOL_VERSION));
                sendUnencrypted(client, ProtoUtil.createSetServerSharedKey(
                        encryption.encryptSecretKeyWithPublicKey(key, clientKey)));

                sendUnencrypted(client, ProtoUtil.createChannelDoesNotExistError("#injected"));
                send(client, 1, encryption.encrypt(key,
                        new ProtoMessage(ProtoUtil.createChannelDoesNotExistError("#genuine")).toByteArray()));

                assertEquals("#genuine", missing.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    @Test
    void clientLogsInToRealServer() throws Exception {
        int port;
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            port = serverSocket.getLocalPort();
        }
        CompletableFuture<Object> loggedIn = new CompletableFuture<>();
        Server server = new Server();
        assertTrue(server.bind(port));
        try {
            ServerConnection connection = new ServerConnection(directory);
            connection.addDataListener(listenFor("handleServerConnection", loggedIn));
            connection.setUsername("realclient");
            connection.connectToServer(InetAddress.getLoopbackAddress().getHostAddress(), port);
            try {
                assertEquals("realclient", loggedIn.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        } finally {
            server.shutdown();
        }
    }

    @Test
    void listenerIsToldWhenUserNameIsInvalid() throws Exception {
        CompletableFuture<Object> invalid = new CompletableFuture<>();
        try (ChatServer server = new ChatServer()) {
            ServerConnection connection = new ServerConnection(directory);
            connection.addDataListener(listenFor("userNameInvalid", invalid));
            connection.setUsername("x".repeat(Settings.MAX_USER_NAME_LENGTH + 1));
            connection.connectToServer(InetAddress.getLoopbackAddress().getHostAddress(), server.port);
            try {
                invalid.get(10, TimeUnit.SECONDS);
            } finally {
                connection.disconnect();
            }
        }
    }

    @Test
    void clientsChatThroughRealServer() throws Exception {
        try (ChatServer server = new ChatServer()) {
            ChatClient alice = server.connect("alice", "alice-files");
            ChatClient bob = server.connect("bob", "bob-files");
            alice.waitForUser("bob", true);

            assertTrue(alice.sendTo("bob", "hi bob"));
            assertEquals("alice: hi bob (null)", bob.nextEvent());
            assertTrue(bob.sendTo("alice", "hi alice"));
            assertEquals("bob: hi alice (null)", alice.nextEvent());

            assertEquals("#e2e", alice.call("join", "#e2e"));
            assertEquals("#e2e", bob.call("join", "#e2e"));
            // Bob may not be in the group yet, then this has to wait
            assertEquals("true", bob.call("sendToChannel", "#e2e", "hi all"));
            assertEquals("bob: hi all (#e2e)", alice.nextEvent());

            assertTrue(alice.sendTo("alice", "note to self"));
            assertEquals("alice: note to self (null)", alice.nextEvent());
        }
    }

    @Test
    void returningUserIsOnlyTrustedWithTheSameKey() throws Exception {
        try (ChatServer server = new ChatServer()) {
            ChatClient alice = server.connect("alice", "alice-files");
            ChatClient bob = server.connect("bob", "bob-files");
            alice.waitForUser("bob", true);
            assertTrue(alice.sendTo("bob", "one"));
            assertEquals("alice: one (null)", bob.nextEvent());

            bob.call("disconnect");
            alice.waitForUser("bob", false);
            bob = server.connect("bob", "bob-files");
            alice.waitForUser("bob", true);
            assertTrue(alice.sendTo("bob", "two"));
            assertEquals("alice: two (null)", bob.nextEvent());

            bob.call("disconnect");
            alice.waitForUser("bob", false);
            bob = server.connect("bob", "other-files");
            alice.waitForUser("bob", true);
            alice.sendTo("bob", "three");
            assertEquals("not trusted: bob", alice.nextEvent());
            assertFalse(alice.sendTo("bob", "four"));
            assertNull(bob.call("event", "200"));

            // The new key is the one that bob's client shows
            assertEquals(bob.call("knownKey", "bob"), alice.call("changedKey", "bob"));
            assertEquals("true", alice.call("accept", "bob"));
            assertTrue(alice.sendTo("bob", "five"));
            assertEquals("alice: five (null)", bob.nextEvent());
            assertEquals(bob.call("knownKey", "bob"), alice.call("knownKey", "bob"));
        }
    }

    @Test
    void nothingIsSentWithoutAnIdentity() throws Exception {
        Files.writeString(directory.resolve("not-a-directory"), "");
        Logger logger = Logger.getLogger("com.lttldrgn.portochat.client.mls");
        logger.setLevel(Level.OFF);
        try (ChatServer server = new ChatServer()) {
            ChatClient alice = server.connect("alice", "not-a-directory");
            ChatClient bob = server.connect("bob", "bob-files");
            alice.waitForUser("bob", true);

            assertEquals("encryption unavailable", alice.nextEvent());
            assertFalse(alice.sendTo("bob", "secret"));
            assertNull(bob.call("event", "200"));
        } finally {
            logger.setLevel(null);
        }
    }

    @Test
    void listenerIsToldWhenServerRejectsVersion() throws Exception {
        assertIncompatible(ProtoUtil.createIncompatibleVersionError(Settings.PROTOCOL_VERSION + 1));
    }

    @Test
    void listenerIsToldWhenServerHasAnotherVersion() throws Exception {
        assertIncompatible(ProtoUtil.createHello(Settings.PROTOCOL_VERSION + 1));
    }

    @Test
    void listenerIsToldWhenServerHasNoVersion() throws Exception {
        // Older servers ignore the Hello and only answer the public key
        assertIncompatible(ProtoUtil.createSetServerSharedKey(new byte[]{1, 2, 3}));
    }

    /** A real server with real clients */
    private class ChatServer implements AutoCloseable {
        private final Server server = new Server();
        private final List<ChatClient> clients = new ArrayList<>();
        private final int port;

        ChatServer() throws Exception {
            try (ServerSocket serverSocket = new ServerSocket(0)) {
                port = serverSocket.getLocalPort();
            }
            assertTrue(server.bind(port));
        }

        ChatClient connect(String name, String files) throws Exception {
            ChatClient client = new ChatClient(name, directory.resolve(files), port);
            clients.add(client);
            client.waitForUser(name, true);
            return client;
        }

        @Override
        public void close() throws Exception {
            for (ChatClient client : clients) {
                client.close();
            }
            server.shutdown();
        }
    }

    /**
     * Runs an {@link IsolatedClient} in its own class loader. Clients can't
     * share a process otherwise, because the user list is a singleton.
     */
    private static class ChatClient {
        private final URLClassLoader loader;
        private final Function<String[], String> client;

        @SuppressWarnings("unchecked")
        ChatClient(String name, Path files, int port) throws Exception {
            List<URL> urls = new ArrayList<>();
            for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
                urls.add(Path.of(entry).toUri().toURL());
            }
            loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
            client = (Function<String[], String>) loader.loadClass(IsolatedClient.class.getName())
                    .getConstructor(String.class, Path.class, int.class)
                    .newInstance(name, files, port);
        }

        String call(String... command) {
            return client.apply(command);
        }

        boolean sendTo(String username, String text) {
            return Boolean.parseBoolean(call("sendTo", username, text));
        }

        String nextEvent() {
            return call("event", "10000");
        }

        void waitForUser(String username, boolean present) throws Exception {
            String expected = Boolean.toString(present);
            long end = System.currentTimeMillis() + 10000;
            while (!expected.equals(call("knows", username)) && System.currentTimeMillis() < end) {
                Thread.sleep(5);
            }
            assertEquals(expected, call("knows", username), username + " in user list");
        }

        void close() throws Exception {
            call("disconnect");
            loader.close();
        }
    }

    /** Only uses JDK classes in its interface, so other class loaders can call it */
    public static class IsolatedClient implements Function<String[], String> {
        private final ServerConnection connection;
        private boolean connected = true;
        /** Received messages and warnings */
        private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        /** Names of channels whose user list has arrived */
        private final BlockingQueue<String> channelLists = new LinkedBlockingQueue<>();

        public IsolatedClient(String name, Path files, int port) throws Exception {
            connection = new ServerConnection(files);
            connection.setUsername(name);
            connection.addDataListener((ServerDataListener) Proxy.newProxyInstance(
                    ServerDataListener.class.getClassLoader(),
                    new Class<?>[]{ServerDataListener.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "handleServerConnection" -> connection.sendUserListRequest();
                            case "receiveChatMessage" -> events.add(
                                    ((User) args[0]).getName() + ": " + args[2] + " (" + args[3] + ")");
                            case "userListReceived" -> {
                                if (!((String) args[1]).isEmpty()) {
                                    channelLists.add((String) args[1]);
                                }
                            }
                            case "userNotTrusted" -> events.add("not trusted: " + args[0]);
                            case "encryptionUnavailable" -> events.add("encryption unavailable");
                            default -> {
                                // Not needed
                            }
                        }
                        return null;
                    }));
            connection.connectToServer(InetAddress.getLoopbackAddress().getHostAddress(), port);
        }

        @Override
        public String apply(String[] command) {
            ServerDataStorage users = ServerDataStorage.getInstance();
            String result = null;
            switch (command[0]) {
                case "knows" -> result = Boolean.toString(users.getUserByName(command[1]) != null);
                case "sendTo" -> result = Boolean.toString(connection.sendMessage(
                        users.getUserByName(command[1]).getId(), false, false, command[2]));
                case "sendToChannel" -> result = Boolean.toString(
                        connection.sendMessage(command[1], true, false, command[2]));
                case "knownKey" -> result = connection.getKeys(List.of(command[1])).get(0).knownKey();
                case "changedKey" -> result = connection.getKeys(List.of(command[1])).get(0).changedKey();
                case "accept" -> result = Boolean.toString(connection.acceptKey(command[1],
                        connection.getKeys(List.of(command[1])).get(0).changedKey()));
                case "join" -> {
                    // The reply shows that the server has handled the join
                    connection.joinChannel(command[1]);
                    connection.requestUsersInChannel(command[1]);
                    result = poll(channelLists, 10000);
                }
                case "event" -> result = poll(events, Long.parseLong(command[1]));
                case "disconnect" -> {
                    if (connected) {
                        connected = false;
                        connection.disconnect();
                    }
                }
                default -> throw new IllegalArgumentException(command[0]);
            }
            return result;
        }

        private static String poll(BlockingQueue<String> queue, long timeoutMillis) {
            String result = null;
            try {
                result = queue.poll(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return result;
        }
    }

    private void assertIncompatible(PortoChatMessage reply) throws Exception {
        CompletableFuture<Object> incompatible = new CompletableFuture<>();
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection(directory);
            connection.addDataListener(listenFor("incompatibleServer", incompatible));
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try (Socket client = serverSocket.accept()) {
                sendUnencrypted(client, reply);
                assertSame(connection, incompatible.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    private static void sendUnencrypted(Socket client, PortoChatMessage message) throws Exception {
        send(client, 0, new ProtoMessage(message).toByteArray());
    }

    private static void send(Socket client, int encrypted, byte[] data) throws Exception {
        DataOutputStream out = new DataOutputStream(client.getOutputStream());
        out.writeShort(data.length + 1);
        out.writeByte(encrypted);
        out.write(data);
        out.flush();
    }

    /**
     * Creates a listener that completes the future with the named method's first argument,
     * or null if it has none
     *
     * @param methodName Name of the listener method to wait for
     * @param result The future to complete
     *
     * @return A listener that ignores all other methods
     */
    private static ServerDataListener listenFor(String methodName, CompletableFuture<Object> result) {
        return (ServerDataListener) Proxy.newProxyInstance(
                ServerDataListener.class.getClassLoader(),
                new Class<?>[]{ServerDataListener.class},
                (proxy, method, args) -> {
                    if (method.getName().equals(methodName)) {
                        result.complete(args != null ? args[0] : null);
                    }
                    return null;
                });
    }
}
