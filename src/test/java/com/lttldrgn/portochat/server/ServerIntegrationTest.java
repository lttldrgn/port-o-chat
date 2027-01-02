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
package com.lttldrgn.portochat.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.google.protobuf.ByteString;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.encryption.EncryptionManager;
import com.lttldrgn.portochat.common.network.ConnectionHandler;
import com.lttldrgn.portochat.common.protocol.DefaultData;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.common.protocol.ProtocolHandler;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.CreateGroup;
import com.lttldrgn.portochat.proto.Portochat.ErrorMessage;
import com.lttldrgn.portochat.proto.Portochat.GroupWelcome;
import com.lttldrgn.portochat.proto.Portochat.MembershipRequest;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import com.lttldrgn.portochat.proto.Portochat.UserData;

/**
 * Runs a real server and talks to it over sockets with minimal test clients.
 *
 * The server is shared by all tests, so every test uses its own user and
 * channel names. Each client socket is handled by its own server thread, so
 * tests use {@link TestClient#sync()} instead of sleeping: once the reply to
 * a request arrives, the server has finished everything that client sent
 * before it.
 */
class ServerIntegrationTest {

    private static final long TIMEOUT_MILLIS = 5000;
    private static final AtomicInteger nameCounter = new AtomicInteger();
    private static Server server;
    private static int port;

    private final List<TestClient> clients = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startServer() throws IOException {
        try (ServerSocket freePort = new ServerSocket(0)) {
            port = freePort.getLocalPort();
        }
        server = new Server();
        if (!server.bind(port)) {
            throw new IllegalStateException("Unable to bind test server to port " + port);
        }
    }

    @AfterAll
    static void stopServer() {
        server.shutdown();
    }

    @AfterEach
    void disconnectClients() {
        clients.forEach(TestClient::close);
    }

    @Test
    void userNameSetIncludesUserId() throws Exception {
        TestClient alice = registeredClient("alice");
        assertFalse(alice.id.isEmpty());
    }

    @Test
    void directMessageSenderComesFromSocket() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");

        alice.sendTo(bob, "hi bob");

        PortoChatMessage received = bob.waitFor(PortoChatMessage::hasChatMessage);
        assertEquals(alice.id, received.getChatMessage().getSenderId());
    }

    @Test
    void channelMessageSenderComesFromSocket() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");
        String channel = uniqueName("#chan");
        alice.join(channel);
        bob.join(channel);
        bob.waitForGroup(channel);

        alice.sendToChannel(channel, "hi channel");

        PortoChatMessage received = bob.waitFor(PortoChatMessage::hasChatMessage);
        assertEquals(alice.id, received.getChatMessage().getSenderId());
    }

    @Test
    void userNameLengthIsLimited() throws Exception {
        TestClient client = client();
        assertUserNameRejected(client, "");
        assertUserNameRejected(client, longName("u", Settings.MAX_USER_NAME_LENGTH + 1));

        // The same connection can try again
        client.register(longName("u", Settings.MAX_USER_NAME_LENGTH));
    }

    @Test
    void rejectedRenameKeepsOldName() throws Exception {
        TestClient alice = registeredClient("alice");
        assertUserNameRejected(alice, longName("a", Settings.MAX_USER_NAME_LENGTH + 1));

        alice.send(ProtoUtil.createUserListRequest());
        PortoChatMessage users = alice.waitFor(PortoChatMessage::hasUserList);
        assertTrue(users.getUserList().getUsersList().stream()
                .anyMatch(u -> u.getId().equals(alice.id) && u.getName().equals(alice.name)));
    }

    @Test
    void channelNameLengthIsLimited() throws Exception {
        TestClient alice = registeredClient("alice");
        String longest = longName("#", Settings.MAX_CHANNEL_NAME_LENGTH);
        String tooLong = longName("#", Settings.MAX_CHANNEL_NAME_LENGTH + 1);
        for (String channel : List.of("", tooLong)) {
            alice.send(ProtoUtil.createChannelJoinRequest(channel));
            PortoChatMessage error = alice.waitFor(PortoChatMessage::hasErrorMessage);
            assertEquals(ErrorMessage.ErrorType.InvalidChannelName,
                    error.getErrorMessage().getErrorType());
        }
        alice.join(longest);

        alice.send(ProtoUtil.createChannelListRequest());
        List<String> channels = alice.waitFor(PortoChatMessage::hasChannelList)
                .getChannelList().getChannels().getValuesList();
        assertTrue(channels.contains(longest));
        assertFalse(channels.contains(tooLong));
        assertFalse(channels.contains(""));
    }

    private static void assertUserNameRejected(TestClient client, String name) throws InterruptedException {
        client.send(ProtoUtil.createSetUserNameRequest(name));
        PortoChatMessage reply = client.waitFor(
                m -> m.hasErrorMessage() || m.hasNotification() && m.getNotification().hasUserNameSet());
        assertEquals(ErrorMessage.ErrorType.InvalidUserName, reply.getErrorMessage().getErrorType());
    }

    private static String longName(String prefix, int length) {
        String name = uniqueName(prefix);
        return name + "x".repeat(length - name.length());
    }

    @Test
    void chatFromUnregisteredUserIsDropped() throws Exception {
        TestClient bob = registeredClient("bob");
        TestClient unnamed = client();
        TestClient alice = registeredClient("alice");

        alice.sendTo(bob, "from alice");
        unnamed.sendChat(bob.id, false, alice.waitForGroup(bob.id), "who am I");
        unnamed.sync();
        alice.sendTo(bob, "alice again");

        assertEquals("from alice", bob.nextChatText());
        assertEquals("alice again", bob.nextChatText());
    }

    @Test
    void disconnectSentByClientIsIgnored() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");

        User fakeBob = new User();
        fakeBob.setId(bob.id);
        fakeBob.setName(bob.name);
        alice.send(ProtoUtil.createUserConnectionStatus(fakeBob, false));
        alice.sync();
        alice.sendTo(bob, "still there?");

        assertEquals("still there?", bob.nextChatText());
    }

    @Test
    void clientsOnlyGetIdAndNameOfOtherUsers() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");
        String channel = uniqueName("#chan");
        bob.join(channel);

        assertOnlyIdAndName(bob, alice.waitFor(m -> isConnectionStatus(m, bob, true))
                .getNotification().getUserConnectionStatus().getUser());

        alice.send(ProtoUtil.createUserListRequest());
        assertOnlyIdAndName(bob, findUser(bob, alice.waitFor(PortoChatMessage::hasUserList)));

        alice.send(ProtoUtil.createChannelUserListRequest(channel));
        assertOnlyIdAndName(bob, findUser(bob, alice.waitFor(m -> m.hasUserList()
                && m.getUserList().getChannel().equals(channel))));

        bob.close();
        assertOnlyIdAndName(bob, alice.waitFor(m -> isConnectionStatus(m, bob, false))
                .getNotification().getUserConnectionStatus().getUser());
    }

    @Test
    void messageToMissingUserReportsMissingUser() throws Exception {
        TestClient alice = registeredClient("alice");

        alice.sendChat("no-such-id", false, ByteString.copyFromUtf8("no-such-group"), "hello?");

        PortoChatMessage error = alice.waitFor(m -> m.hasNotification()
                && m.getNotification().hasUserDoesNotExist());
        assertEquals("no-such-id", error.getNotification().getUserDoesNotExist().getUser().getId());
    }

    @Test
    void nonMemberCannotPostToChannel() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");
        TestClient carol = registeredClient("carol");
        String channel = uniqueName("#chan");
        alice.join(channel);
        bob.join(channel);
        bob.waitForGroup(channel);

        carol.sendChat(channel, true, alice.waitForGroup(channel), "intruder");
        carol.sync();
        alice.sendToChannel(channel, "member");

        // the outgoing queue is first in first out, so the intruder message
        // would have arrived first
        assertEquals("member", bob.nextChatText());
    }

    @Test
    void joiningTwiceDeliversMessagesOnce() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");
        String channel = uniqueName("#chan");
        alice.join(channel);
        bob.join(channel);
        bob.join(channel);
        bob.waitForGroup(channel);

        alice.sendToChannel(channel, "once");
        alice.sendToChannel(channel, "end");

        assertEquals("once", bob.nextChatText());
        assertEquals("end", bob.nextChatText());
    }

    @Test
    void simultaneousJoinsAreAllRecorded() throws Exception {
        List<TestClient> joiners = new ArrayList<>();
        for (int c = 0; c < 8; c++) {
            joiners.add(registeredClient("joiner"));
        }

        for (int i = 0; i < 30; i++) {
            String channel = uniqueName("#race");
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (TestClient joiner : joiners) {
                threads.add(new Thread(() -> awaitThenSend(start, joiner,
                        ProtoUtil.createChannelJoinRequest(channel))));
            }
            threads.forEach(Thread::start);
            start.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
            for (TestClient joiner : joiners) {
                joiner.waitForGroup(channel);
            }

            TestClient sender = joiners.get(0);
            sender.sendToChannel(channel, "message " + i);
            for (TestClient receiver : joiners.subList(1, joiners.size())) {
                assertEquals("message " + i, receiver.nextChatText(),
                        receiver.name + " missing from " + channel);
            }
        }
    }

    @Test
    void concurrentChannelActivityKeepsClientsWorking() throws Exception {
        int clientCount = 6;
        int rounds = 300;
        String channelPrefix = uniqueName("#stress");
        List<TestClient> stressClients = new ArrayList<>();
        for (int c = 0; c < clientCount; c++) {
            stressClients.add(registeredClient("stress"));
        }

        List<Thread> threads = new ArrayList<>();
        for (TestClient client : stressClients) {
            threads.add(new Thread(() -> {
                for (int r = 0; r < rounds; r++) {
                    String channel = channelPrefix + (r % 3);
                    client.send(ProtoUtil.createChannelJoinRequest(channel));
                    client.sendChat(channel, true, ByteString.copyFromUtf8("group"), "spam " + r);
                    client.send(ProtoUtil.createChannelPartNotification(channel, client.id));
                }
            }));
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join();
        }

        // A reply proves the server thread for that client is still alive
        for (TestClient client : stressClients) {
            client.sync();
        }
    }

    @Test
    void staleClientsAreDisconnected() throws Exception {
        TestClient stale = registeredClient("stale");
        TestClient active = registeredClient("active");
        TestClient unnamed = client();
        unnamed.sync();
        long staleTime = System.currentTimeMillis();
        Thread.sleep(50);

        // answering a ping is what keeps a client from being stale
        active.send(ProtoUtil.createPong(0));
        active.sync();

        // stale and unnamed were last seen before staleTime, active after it
        server.removeStaleClients(staleTime + Server.CLIENT_TIMEOUT_MILLIS + 25);

        stale.waitForServerDisconnect();
        unnamed.waitForServerDisconnect();
        active.waitFor(m -> m.hasNotification()
                && m.getNotification().hasUserConnectionStatus()
                && !m.getNotification().getUserConnectionStatus().getConnected()
                && m.getNotification().getUserConnectionStatus().getUser().getId().equals(stale.id));

        active.send(ProtoUtil.createUserListRequest());
        PortoChatMessage userList = active.waitFor(PortoChatMessage::hasUserList);
        assertTrue(userList.getUserList().getUsersList().stream()
                .noneMatch(user -> user.getId().equals(stale.id)), "stale user still listed");
        assertTrue(userList.getUserList().getUsersList().stream()
                .anyMatch(user -> user.getId().equals(active.id)), "active user missing");
    }

    @Test
    void emptyFrameIsIgnored() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");

        alice.sendRawFrame(new byte[0]);
        alice.sync();
        alice.sendTo(bob, "after empty");

        assertEquals("after empty", bob.nextChatText());
    }

    @Test
    void garbageProtobufIsIgnored() throws Exception {
        TestClient alice = registeredClient("alice");
        byte[] garbage = new byte[10];
        Arrays.fill(garbage, (byte) 0xFF);

        alice.sendRawFrame(protoFrame(garbage.length, garbage));

        alice.sync();
    }

    @Test
    void invalidProtoMessageLengthsAreIgnored() throws Exception {
        TestClient alice = registeredClient("alice");
        byte[] body = {1, 2, 3};

        alice.sendRawFrame(protoFrame(-5, body));
        alice.sendRawFrame(protoFrame(Integer.MAX_VALUE, body));

        alice.sync();
    }

    @Test
    void helloIsAnsweredWithServerVersion() throws Exception {
        TestClient client = client();

        PortoChatMessage hello = client.waitFor(PortoChatMessage::hasHello);

        assertEquals(Settings.PROTOCOL_VERSION, hello.getHello().getProtocolVersion());
    }

    @Test
    void clientWithAnotherVersionIsRejected() throws Exception {
        TestClient client = clientWithoutHello();

        client.send(ProtoUtil.createHello(Settings.PROTOCOL_VERSION + 1));

        assertRejected(client);
    }

    @Test
    void clientWithoutVersionIsRejected() throws Exception {
        TestClient client = clientWithoutHello();
        String name = uniqueName("old");

        // Both messages are ignored, not just the first
        client.send(ProtoUtil.createSetUserNameRequest(name));
        client.send(ProtoUtil.createSetUserNameRequest(name));

        assertRejected(client);
        client().register(name);
    }

    private static void assertRejected(TestClient client) throws InterruptedException {
        PortoChatMessage error = client.waitFor(
                m -> m.hasErrorMessage() || m.hasNotification() && m.getNotification().hasUserNameSet());
        assertEquals(ErrorMessage.ErrorType.IncompatibleVersion,
                error.getErrorMessage().getErrorType());
        client.waitForServerDisconnect();
    }

    @Test
    void tooLongMessageIsDroppedWithoutBreakingTheConnection() throws Exception {
        TestClient alice = registeredClient("alice");
        TestClient bob = registeredClient("bob");

        alice.sendTo(bob, "x".repeat(70000));
        alice.sendTo(bob, "short");

        assertEquals("short", bob.nextChatText());
    }

    @Test
    void groupMessagesTravelBetweenClients() throws Exception {
        // The MLS data is opaque to the server, so any bytes will do
        ByteString data = ByteString.copyFromUtf8("opaque");
        TestClient alice = manualClient("alice");
        TestClient bob = manualClient("bob");
        for (TestClient client : List.of(alice, bob)) {
            client.send(ProtoUtil.createKeyPackageUpload(List.of(data, data, data, data)));
            client.sync();
        }

        alice.send(ProtoUtil.createOpenDirectGroup(bob.id));
        CreateGroup created = alice.waitFor(PortoChatMessage::hasCreateGroup).getCreateGroup();
        assertEquals(bob.id, created.getTarget().getUserId());
        MembershipRequest request =
                alice.waitFor(PortoChatMessage::hasMembershipRequest).getMembershipRequest();
        assertEquals(bob.name, request.getAdd().getUserName());
        assertEquals(data, request.getAdd().getKeyPackage());

        alice.send(ProtoUtil.createGroupCommit(created.getGroupId(), request.getRequestId(), 0, data, data));
        assertTrue(alice.waitFor(PortoChatMessage::hasCommitResult).getCommitResult().getAccepted());
        GroupWelcome welcome = bob.waitFor(PortoChatMessage::hasGroupWelcome).getGroupWelcome();
        assertEquals(created.getGroupId(), welcome.getGroupId());
        assertEquals(alice.id, welcome.getTarget().getUserId());

        bob.send(ProtoUtil.createEncryptedChatMessage("forged", "forged", true, created.getGroupId(), data));
        ChatMessage chat = alice.waitFor(PortoChatMessage::hasChatMessage).getChatMessage();
        assertEquals(bob.id, chat.getSenderId());
        assertEquals(alice.id, chat.getDestinationId());
        assertFalse(chat.getIsChannel());
        assertEquals(data, chat.getEncryptedContent());
    }

    @Test
    void leavingOrDisconnectingUsersAreRemovedFromTheGroup() throws Exception {
        ByteString data = ByteString.copyFromUtf8("opaque");
        String channel = uniqueName("#encrypted");
        List<TestClient> all = List.of(
                manualClient("alice"), manualClient("bob"), manualClient("carol"));
        TestClient alice = all.get(0);
        long epoch = 0;
        for (TestClient client : all) {
            client.send(ProtoUtil.createKeyPackageUpload(List.of(data, data, data, data)));
            client.join(channel);
            if (client != alice) {
                answerRequest(alice, epoch++, data);
                client.waitFor(PortoChatMessage::hasGroupWelcome);
            }
        }

        all.get(1).send(ProtoUtil.createChannelPartNotification(channel, all.get(1).id));
        assertEquals(all.get(1).name, answerRequest(alice, epoch++, null).getRemove().getUserName());
        all.get(2).close();
        assertEquals(all.get(2).name, answerRequest(alice, epoch, null).getRemove().getUserName());
    }

    private static MembershipRequest answerRequest(TestClient client, long epoch, ByteString welcome)
            throws InterruptedException {
        MembershipRequest request =
                client.waitFor(PortoChatMessage::hasMembershipRequest).getMembershipRequest();
        client.send(ProtoUtil.createGroupCommit(request.getGroupId(), request.getRequestId(), epoch,
                ByteString.copyFromUtf8("commit"), welcome));
        assertTrue(client.waitFor(PortoChatMessage::hasCommitResult).getCommitResult().getAccepted());
        return request;
    }

    @Test
    void unencryptedMessagesAreIgnoredAfterKeyExchange() throws Exception {
        EncryptionManager encryption = EncryptionManager.getInstance();
        String injected = uniqueName("injected");
        String genuine = uniqueName("genuine");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout((int) TIMEOUT_MILLIS);
            writeFrame(socket, null, ProtoUtil.createHello(Settings.PROTOCOL_VERSION));
            // There is no key yet, so this can't be read
            writeFrame(socket, encryption.generateServerSecretKey(),
                    ProtoUtil.createSetUserNameRequest(injected));
            writeFrame(socket, null, ProtoUtil.createSetPublicKey(encryption.getClientEncodedPublicKey()));
            PortoChatMessage reply = readFrame(socket, null);
            while (!reply.hasRequest()) {
                reply = readFrame(socket, null);
            }
            SecretKey key = encryption.decodeSecretKeyWithPrivateKey(
                    reply.getRequest().getByteData().toByteArray());
            // The server tells everybody about this user, and can't encrypt that for us yet
            registeredClient("alice");
            writeFrame(socket, null, ProtoUtil.createServerKeyAccepted(reply.getRequest().getRequestId()));

            writeFrame(socket, null, ProtoUtil.createSetUserNameRequest(injected));
            // Nor can the key be replaced
            writeFrame(socket, null, ProtoUtil.createSetPublicKey(encryption.getClientEncodedPublicKey()));
            writeFrame(socket, key, ProtoUtil.createSetPublicKey(encryption.getClientEncodedPublicKey()));
            writeFrame(socket, key, ProtoUtil.createSetUserNameRequest(genuine));

            // Skip what the server sent before it knew that we have the key
            do {
                reply = readFrame(socket, key);
            } while (reply == null);
            // From then on everything has to be encrypted
            while (reply != null && !(reply.hasNotification() && reply.getNotification().hasUserNameSet())) {
                reply = readFrame(socket, key);
            }
            assertNotNull(reply, "Unencrypted reply");
            assertEquals(genuine, reply.getNotification().getUserNameSet().getName());
        }
    }

    /**
     * Writes a message, encrypted unless the key is null
     *
     * @param socket The socket to write to
     * @param key The key to encrypt with, or null
     * @param message The message to write
     *
     * @throws IOException If the message can't be written
     */
    private static void writeFrame(Socket socket, SecretKey key, PortoChatMessage message)
            throws IOException {
        byte[] data = new ProtoMessage(message).toByteArray();
        if (key != null) {
            data = EncryptionManager.getInstance().encrypt(key, data);
        }
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeShort(data.length + 1);
        out.writeByte(key != null ? 1 : 0);
        out.write(data);
        out.flush();
    }

    /**
     * Reads a message
     *
     * @param socket The socket to read from
     * @param key The key to decrypt with, or null
     *
     * @return The message (null if it is not encrypted although there is a key)
     *
     * @throws IOException If no message arrives in time
     */
    private static PortoChatMessage readFrame(Socket socket, SecretKey key) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        byte[] frame = new byte[in.readUnsignedShort()];
        in.readFully(frame);
        PortoChatMessage message = null;
        if (frame[0] == (key != null ? 1 : 0)) {
            byte[] data = Arrays.copyOfRange(frame, 1, frame.length);
            if (key != null) {
                data = EncryptionManager.getInstance().decrypt(key, data);
            }
            message = ((ProtoMessage) ProtocolHandler.getInstance()
                    .processData(data, data.length).get(0)).getMessage();
        }
        return message;
    }

    @Test
    void invalidPublicKeyIsIgnored() throws Exception {
        TestClient unnamed = client();

        unnamed.send(ProtoUtil.createSetPublicKey(new byte[]{1, 2, 3}));
        unnamed.sync();

        unnamed.register(uniqueName("keyless"));
        assertFalse(unnamed.id.isEmpty());
    }

    /**
     * Builds a frame holding an unencrypted ProtoMessage with the given body
     *
     * @param bodyLength Body length to write, which doesn't have to be right
     * @param body The body bytes
     */
    private static byte[] protoFrame(int bodyLength, byte[] body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(0); // not encrypted
        out.writeByte(0); // ProtoMessage type
        out.writeInt(DefaultData.HEADER_LENGTH + 4 + body.length);
        out.writeLong(0); // time
        out.writeInt(bodyLength);
        out.write(body);
        return bytes.toByteArray();
    }

    private static void awaitThenSend(CountDownLatch start, TestClient client, PortoChatMessage message) {
        try {
            start.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        }
        client.send(message);
    }

    private static boolean isConnectionStatus(PortoChatMessage message, TestClient client,
            boolean connected) {
        return message.hasNotification()
                && message.getNotification().hasUserConnectionStatus()
                && message.getNotification().getUserConnectionStatus().getConnected() == connected
                && message.getNotification().getUserConnectionStatus().getUser().getId()
                        .equals(client.id);
    }

    private static UserData findUser(TestClient client, PortoChatMessage userList) {
        return userList.getUserList().getUsersList().stream()
                .filter(user -> user.getId().equals(client.id)).findFirst().orElseThrow();
    }

    /**
     * Checks that nothing else, such as the user's address, was sent. Fields
     * that aren't in the protocol would make the messages differ too.
     *
     * @param client The client the data is about
     * @param userData The data another client received
     */
    private static void assertOnlyIdAndName(TestClient client, UserData userData) {
        assertEquals(UserData.newBuilder().setId(client.id).setName(client.name).build(), userData);
    }

    private static String uniqueName(String prefix) {
        return prefix + nameCounter.incrementAndGet();
    }

    private TestClient client() throws IOException {
        TestClient client = clientWithoutHello();
        client.send(ProtoUtil.createHello(Settings.PROTOCOL_VERSION));
        return client;
    }

    private TestClient clientWithoutHello() throws IOException {
        TestClient client = new TestClient(port);
        clients.add(client);
        return client;
    }

    private TestClient registeredClient(String namePrefix) throws Exception {
        TestClient client = client();
        client.answersRequests = true;
        client.register(uniqueName(namePrefix));
        client.uploadKeyPackages(10);
        client.sync();
        return client;
    }

    /**
     * Creates a client that leaves the handling of groups to the test
     *
     * @param namePrefix Start of the user's name
     *
     * @return A registered client
     *
     * @throws Exception If the client can't log in
     */
    private TestClient manualClient(String namePrefix) throws Exception {
        TestClient client = client();
        client.register(uniqueName(namePrefix));
        return client;
    }

    /**
     * Minimal client that records every message the server sends it. It can
     * take part in groups, but only with stand-ins for the MLS data, which the
     * server can't tell apart. A welcome holds the epoch it leads to.
     */
    private static class TestClient {
        private final ConnectionHandler connection = new ConnectionHandler("TestClient");
        private final BlockingQueue<PortoChatMessage> inbox = new LinkedBlockingQueue<>();
        private String name;
        private String id;
        private volatile boolean answersRequests = false;
        /** Group ids by channel or user id, once other members can be reached */
        private final Map<String, ByteString> groups = new ConcurrentHashMap<>();
        private final Map<ByteString, String> targets = new ConcurrentHashMap<>();
        private final Map<ByteString, Long> epochs = new ConcurrentHashMap<>();

        TestClient(int port) throws IOException {
            connection.addListener(event -> {
                if (event.getData() instanceof ProtoMessage protoMessage
                        && protoMessage.getMessage() != null) {
                    if (answersRequests) {
                        handleGroupMessage(protoMessage.getMessage());
                    }
                    inbox.add(protoMessage.getMessage());
                }
            });
            connection.connect("127.0.0.1", port);
        }

        private void handleGroupMessage(PortoChatMessage message) {
            switch (message.getApplicationMessageCase()) {
                case KEYPACKAGEREQUEST -> uploadKeyPackages(message.getKeyPackageRequest().getCount());
                case CREATEGROUP -> {
                    CreateGroup created = message.getCreateGroup();
                    epochs.put(created.getGroupId(), 0L);
                    if (created.getTarget().hasChannel()) {
                        groups.put(created.getTarget().getChannel(), created.getGroupId());
                    } else {
                        // Not ready until the other user is in it
                        targets.put(created.getGroupId(), created.getTarget().getUserId());
                    }
                }
                case GROUPWELCOME -> {
                    GroupWelcome welcome = message.getGroupWelcome();
                    epochs.put(welcome.getGroupId(), Long.valueOf(welcome.getWelcome().toStringUtf8()));
                    groups.put(welcome.getTarget().hasChannel() ? welcome.getTarget().getChannel()
                            : welcome.getTarget().getUserId(), welcome.getGroupId());
                }
                case MEMBERSHIPREQUEST -> {
                    MembershipRequest request = message.getMembershipRequest();
                    long epoch = epochs.get(request.getGroupId());
                    send(ProtoUtil.createGroupCommit(request.getGroupId(), request.getRequestId(),
                            epoch, ByteString.copyFromUtf8("commit"), request.hasAdd()
                                    ? ByteString.copyFromUtf8(Long.toString(epoch + 1)) : null));
                }
                case COMMITRESULT -> {
                    ByteString groupId = message.getCommitResult().getGroupId();
                    if (message.getCommitResult().getAccepted()) {
                        epochs.merge(groupId, 1L, Long::sum);
                        if (targets.containsKey(groupId)) {
                            groups.put(targets.get(groupId), groupId);
                        }
                    }
                }
                case GROUPCOMMIT -> epochs.merge(message.getGroupCommit().getGroupId(), 1L, Long::sum);
                default -> {
                    // Not about groups
                }
            }
        }

        void uploadKeyPackages(int count) {
            send(ProtoUtil.createKeyPackageUpload(
                    Collections.nCopies(count, ByteString.copyFromUtf8("key package"))));
        }

        /**
         * Waits until this client is in the group of a channel or user id
         *
         * @param target Name of the channel or id of the user
         *
         * @return The id of the group
         *
         * @throws InterruptedException If the test is interrupted
         */
        ByteString waitForGroup(String target) throws InterruptedException {
            long end = System.currentTimeMillis() + TIMEOUT_MILLIS;
            while (!groups.containsKey(target) && System.currentTimeMillis() < end) {
                Thread.sleep(2);
            }
            ByteString group = groups.get(target);
            return group != null ? group : fail(name + " is not in a group for " + target);
        }

        void sendTo(TestClient other, String text) throws InterruptedException {
            if (!groups.containsKey(other.id)) {
                send(ProtoUtil.createOpenDirectGroup(other.id));
            }
            sendChat(other.id, false, waitForGroup(other.id), text);
        }

        void sendToChannel(String channel, String text) throws InterruptedException {
            sendChat(channel, true, waitForGroup(channel), text);
        }

        void sendChat(String destination, boolean isChannel, ByteString groupId, String text) {
            send(ProtoUtil.createEncryptedChatMessage("spoofed", destination, isChannel, groupId,
                    ByteString.copyFromUtf8(text)));
        }

        void send(PortoChatMessage message) {
            connection.writeData(new ProtoMessage(message));
        }

        /**
         * Writes a frame straight to the socket, bypassing the handlers.
         * Syncs first so nothing queued is written at the same time.
         */
        void sendRawFrame(byte[] frame) throws IOException, InterruptedException {
            sync();
            DataOutputStream out = new DataOutputStream(
                    connection.getClientSocket().getOutputStream());
            out.writeShort(frame.length);
            out.write(frame);
            out.flush();
        }

        void register(String userName) throws InterruptedException {
            send(ProtoUtil.createSetUserNameRequest(userName));
            PortoChatMessage nameSet = waitFor(m -> m.hasNotification()
                    && m.getNotification().hasUserNameSet());
            name = userName;
            id = nameSet.getNotification().getUserNameSet().getId();
        }

        void join(String channel) throws InterruptedException {
            send(ProtoUtil.createChannelJoinRequest(channel));
            sync();
        }

        /**
         * Waits until the server has handled everything sent so far
         */
        void sync() throws InterruptedException {
            send(ProtoUtil.createChannelListRequest());
            waitFor(PortoChatMessage::hasChannelList);
        }

        /**
         * Waits for the server to close this client's connection. The
         * connection handler reports that as a connection status without
         * a user, unlike the server's notifications about other users.
         */
        void waitForServerDisconnect() throws InterruptedException {
            waitFor(m -> m.hasNotification()
                    && m.getNotification().hasUserConnectionStatus()
                    && !m.getNotification().getUserConnectionStatus().hasUser());
        }

        String nextChatText() throws InterruptedException {
            return waitFor(PortoChatMessage::hasChatMessage).getChatMessage()
                    .getEncryptedContent().toStringUtf8();
        }

        /**
         * Returns the next message matching the condition, skipping others
         */
        PortoChatMessage waitFor(Predicate<PortoChatMessage> condition) throws InterruptedException {
            long end = System.currentTimeMillis() + TIMEOUT_MILLIS;
            long remaining;
            while ((remaining = end - System.currentTimeMillis()) > 0) {
                PortoChatMessage message = inbox.poll(remaining, TimeUnit.MILLISECONDS);
                if (message != null && condition.test(message)) {
                    return message;
                }
            }
            return fail("Timed out waiting for a message from the server");
        }

        void close() {
            connection.disconnect();
        }
    }
}
