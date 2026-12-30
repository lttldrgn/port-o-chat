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
package com.lttldrgn.portochat.client.mls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import com.lttldrgn.portochat.client.mls.EncryptedChat.ReceivedMessage;
import com.lttldrgn.portochat.client.mls.EncryptedChat.Status;
import com.lttldrgn.portochat.client.mls.EncryptedChat.UserKey;
import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import com.lttldrgn.portochat.server.GroupManager;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs clients against the server's group manager. Messages wait in queues, so
 * a test decides when they arrive and when timeouts happen.
 */
class EncryptedChatTest {

    private static final String CHANNEL = "#test";
    private static final String SECRET = "SECRET";
    private static final List<Logger> LOGGERS = List.of(
            Logger.getLogger("com.lttldrgn.portochat.client.mls"),
            Logger.getLogger(GroupManager.class.getName()));

    private final Map<User, Client> clients = new HashMap<>();
    private final List<Runnable> timeouts = new ArrayList<>();
    private final GroupManager server = new GroupManager(
            (user, message) -> clients.get(user).inbox.add(message),
            (task, delayMillis) -> timeouts.add(task));

    @BeforeEach
    void silenceLogs() {
        // Rejections are expected here
        LOGGERS.forEach(logger -> logger.setLevel(Level.OFF));
    }

    @AfterEach
    void restoreLogs() {
        LOGGERS.forEach(logger -> logger.setLevel(null));
    }

    @Test
    void messageStartsADirectConversation() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");

        // The first ones have to wait for the group
        assertTrue(alice.chat.send(bob.user.getId(), false, false, "one"));
        assertTrue(alice.chat.send(bob.user.getId(), false, true, "two"));
        deliverAll();
        assertTrue(bob.chat.send(alice.user.getId(), false, false, "three"));
        deliverAll();

        assertEquals(List.of(new ReceivedMessage("alice", "one", false, null),
                new ReceivedMessage("alice", "two", true, null)), bob.heard);
        assertEquals(List.of(new ReceivedMessage("bob", "three", false, null)), alice.heard);
    }

    @Test
    void bothCanStartADirectConversationAtOnce() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");

        alice.chat.send(bob.user.getId(), false, false, "from alice");
        bob.chat.send(alice.user.getId(), false, false, "from bob");
        deliverAll();

        assertEquals("from alice", bob.heard.get(0).text());
        assertEquals("from bob", alice.heard.get(0).text());
    }

    @Test
    void messageSentWhileJoiningAChannelArrives() {
        List<Client> all = joined("alice", "bob");
        Client carol = new Client("carol");
        carol.join();
        assertTrue(carol.chat.send(CHANNEL, true, false, "early"));

        deliverAll();

        for (Client client : all) {
            assertEquals(List.of(new ReceivedMessage("carol", "early", false, CHANNEL)), client.heard);
        }
    }

    @Test
    void changedKeyBlocksADirectConversationAndIsReportedOnce() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        alice.untrusted.add("bob");

        assertTrue(alice.chat.send(bob.user.getId(), false, false, "hello"));
        deliverAll();
        for (int i = 0; i < 3; i++) {
            fireTimeouts();
            deliverAll();
        }

        assertEquals(List.of("bob"), alice.reported);
        assertFalse(alice.chat.send(bob.user.getId(), false, false, "again"));
        assertTrue(bob.heard.isEmpty());
    }

    @Test
    void joinerWithAnUntrustedMemberDoesNotKeepRejoining() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        bob.untrusted.add("alice");

        alice.chat.send(bob.user.getId(), false, false, "hello");
        deliverAll(); // would never settle

        assertEquals(List.of("alice"), bob.reported);
        assertTrue(bob.heard.isEmpty());
        assertFalse(bob.chat.send(alice.user.getId(), false, false, "reply"));
    }

    @Test
    void trustedMessagesFlowAgainAfterTheKeyIsAccepted() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        alice.untrusted.add("bob");
        alice.chat.send(bob.user.getId(), false, false, "dropped");
        deliverAll();
        fireTimeouts();
        deliverAll();

        alice.untrusted.clear();
        fireTimeouts();
        deliverAll();

        assertTrue(alice.chat.send(bob.user.getId(), false, false, "hello"));
        deliverAll();
        assertEquals(List.of("hello"), bob.heard.stream().map(ReceivedMessage::text).toList());
    }

    @Test
    void statusFollowsTheConversation() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        String bobId = bob.user.getId();

        assertEquals(Status.NOT_STARTED, alice.chat.getStatus(bobId, false));
        alice.chat.send(bobId, false, false, "hello");
        assertEquals(Status.WAITING, alice.chat.getStatus(bobId, false));
        deliverAll();
        assertEquals(Status.ENCRYPTED, alice.chat.getStatus(bobId, false));
        assertEquals(Status.ENCRYPTED, bob.chat.getStatus(alice.user.getId(), false));

        alice.join();
        assertEquals(Status.WAITING, alice.chat.getStatus(CHANNEL, true));
        deliverAll();
        assertEquals(Status.ENCRYPTED, alice.chat.getStatus(CHANNEL, true));
    }

    @Test
    void acceptingAKeyRestoresADirectConversationThisClientCreated() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        alice.untrusted.add("bob");
        alice.chat.send(bob.user.getId(), false, false, "dropped");
        deliverAll();
        assertEquals(Status.BLOCKED, alice.chat.getStatus(bob.user.getId(), false));

        acceptChangedKey(alice, "bob");
        assertTrue(alice.chat.send(bob.user.getId(), false, false, "hello"));
        deliverAll(); // without waiting for a timeout

        assertEquals(List.of("hello"), bob.heard.stream().map(ReceivedMessage::text).toList());
        assertEquals(Status.ENCRYPTED, alice.chat.getStatus(bob.user.getId(), false));
    }

    @Test
    void acceptingAKeyRestoresADirectConversationThisClientWasAddedTo() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        bob.untrusted.add("alice");
        alice.chat.send(bob.user.getId(), false, false, "not readable");
        deliverAll();
        assertEquals(Status.BLOCKED, bob.chat.getStatus(alice.user.getId(), false));

        acceptChangedKey(bob, "alice");
        assertTrue(bob.chat.send(alice.user.getId(), false, false, "hello"));
        deliverAll();

        assertEquals(List.of("hello"), alice.heard.stream().map(ReceivedMessage::text).toList());
    }

    @Test
    void acceptingAKeyRestoresAChannel() {
        List<Client> all = joined("alice", "bob");
        Client bob = all.get(1);
        bob.untrusted.add("carol");
        Client carol = new Client("carol");
        carol.join();
        deliverAll();
        // alice let carol in, so bob had to leave
        assertEquals(Status.BLOCKED, bob.chat.getStatus(CHANNEL, true));
        assertFalse(bob.chat.send(CHANNEL, true, false, "not sent"));

        acceptChangedKey(bob, "carol");
        assertTrue(bob.chat.send(CHANNEL, true, false, "hello"));
        deliverAll();

        assertEquals("hello", carol.heard.get(0).text());
        assertEquals(Set.of("alice", "bob", "carol"), bob.chat.getMemberNames(CHANNEL, true));
    }

    private static void acceptChangedKey(Client client, String name) {
        UserKey key = client.chat.getKeys(List.of(name)).get(0);
        assertEquals("known", key.knownKey());
        assertTrue(client.chat.acceptKey(name, key.changedKey()));
        assertNull(client.chat.getKeys(List.of(name)).get(0).changedKey());
    }

    @Test
    void serverCannotAddSomeoneToADirectConversation() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        Client eve = new Client("eve");
        alice.chat.send(bob.user.getId(), false, false, "hello");
        deliverAll();
        ByteString group = bob.lastGroup;
        ByteString evePackage = eve.lastKeyPackage;

        alice.chat.handle(ProtoUtil.createMemberAddRequest(group, 99, "eve", evePackage));
        assertTrue(alice.outbox.isEmpty());
        // Nor by claiming that eve's key package is bob's
        alice.chat.handle(ProtoUtil.createMemberAddRequest(group, 99, "bob", evePackage));
        assertTrue(alice.outbox.isEmpty());

        assertEquals(Set.of("alice", "bob"), alice.chat.getMemberNames(bob.user.getId(), false));
    }

    @Test
    void welcomeForAnotherConversationThanAnnouncedIsRejected() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        Client eve = new Client("eve");
        // eve makes a group with bob, which the server presents as alice's
        eve.chat.send(bob.user.getId(), false, false, "I am alice");
        while (bob.inbox.stream().noneMatch(PortoChatMessage::hasGroupWelcome)) {
            eve.receive();
            eve.send();
            bob.send();
        }
        PortoChatMessage.Builder welcome = bob.inbox.stream()
                .filter(PortoChatMessage::hasGroupWelcome).findFirst().get().toBuilder();
        welcome.getGroupWelcomeBuilder().getTargetBuilder().setUserId(alice.user.getId());

        bob.chat.handle(welcome.build());

        assertNull(bob.chat.getMemberNames(alice.user.getId(), false));
    }

    @Test
    void partedChannelIsForgottenAndLateWelcomeIgnored() {
        List<Client> all = joined("alice", "bob");
        Client bob = all.get(1);

        bob.part();
        assertNull(bob.chat.getMemberNames(CHANNEL, true));
        bob.join();
        bob.sendAll();
        bob.part();
        deliverAll();

        assertNull(bob.chat.getMemberNames(CHANNEL, true));
        assertEquals(Set.of("alice"), all.get(0).chat.getMemberNames(CHANNEL, true));
    }

    @Test
    void damagedCommitLeadsToRejoin() {
        List<Client> all = joined("alice", "bob");
        Client bob = all.get(1);

        bob.chat.handle(ProtoUtil.createGroupCommitNotification(bob.lastGroup, 1,
                ByteString.copyFromUtf8("damaged")));
        assertNull(bob.chat.getMemberNames(CHANNEL, true));
        deliverAll();

        all.get(0).chat.send(CHANNEL, true, false, "welcome back");
        deliverAll();
        assertEquals("welcome back", bob.heard.get(0).text());
    }

    @Test
    void repeatedFailuresDoNotRejoinForever() {
        Client bob = joined("alice", "bob").get(1);
        PortoChatMessage badWelcome = PortoChatMessage.newBuilder().setGroupWelcome(
                bob.lastWelcome.getGroupWelcome().toBuilder()
                        .setWelcome(ByteString.copyFromUtf8("damaged"))).build();

        int answers = 0;
        for (int i = 0; i < 20; i++) {
            bob.chat.handle(badWelcome);
            answers += bob.outbox.size();
            bob.outbox.clear();
        }

        assertEquals(5, answers);
        assertFalse(bob.chat.send(CHANNEL, true, false, "nobody would get this"));
    }

    @Test
    void tooLongOrTooManyMessagesAreRefused() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        String id = bob.user.getId();

        assertFalse(alice.chat.send(id, false, false, "x".repeat(Settings.MAX_MESSAGE_LENGTH + 1)));
        String longest = "\u3042".repeat(Settings.MAX_MESSAGE_LENGTH);
        for (int i = 0; i < EncryptedChat.MAX_WAITING_MESSAGES; i++) {
            assertTrue(alice.chat.send(id, false, false, longest));
        }
        assertFalse(alice.chat.send(id, false, false, "one too many"));
        deliverAll();

        assertEquals(EncryptedChat.MAX_WAITING_MESSAGES, bob.heard.size());
        assertTrue(bob.largestReceived < 65535 - 100, "Largest message: " + bob.largestReceived);
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
    void randomActivityEndsWithEveryoneTalking(long seed) {
        Random random = new Random(seed);
        List<Client> connected = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            connected.add(new Client("user" + i));
        }

        for (int step = 0; step < 300; step++) {
            Client client = connected.get(random.nextInt(connected.size()));
            int action = random.nextInt(100);
            if (action < 42) {
                client.receive();
            } else if (action < 82) {
                client.send();
            } else if (action < 89) {
                if (client.inChannel) {
                    client.part();
                } else {
                    client.join();
                }
            } else if (action < 95) {
                Client other = connected.get(random.nextInt(connected.size()));
                if (other != client) {
                    client.chat.send(other.user.getId(), false, false, SECRET);
                } else if (client.inChannel) {
                    client.chat.send(CHANNEL, true, false, SECRET);
                }
            } else if (action < 98) {
                if (!timeouts.isEmpty()) {
                    timeouts.remove(random.nextInt(timeouts.size())).run();
                }
            } else {
                connected.remove(client);
                client.disconnect();
                connected.add(new Client("new" + step));
            }
        }
        connected.stream().filter(client -> !client.inChannel).forEach(Client::join);
        deliverAll();
        // Users that nobody could add meanwhile are retried
        fireTimeouts();
        deliverAll();

        Set<String> names = connected.stream().map(c -> c.user.getName()).collect(Collectors.toSet());
        for (Client client : connected) {
            assertEquals(names, client.chat.getMemberNames(CHANNEL, true));
            client.heard.clear();
        }
        for (Client client : connected) {
            assertTrue(client.chat.send(CHANNEL, true, false, SECRET));
            for (Client other : connected) {
                if (other != client) {
                    assertTrue(client.chat.send(other.user.getId(), false, false, SECRET));
                }
            }
        }
        deliverAll();
        for (Client client : connected) {
            for (Client other : connected) {
                int expected = (other == client ? 0 : 1);
                assertEquals(expected, Collections.frequency(client.heard,
                        new ReceivedMessage(other.user.getName(), SECRET, false, CHANNEL)));
                assertEquals(expected, Collections.frequency(client.heard,
                        new ReceivedMessage(other.user.getName(), SECRET, false, null)));
            }
        }
    }

    private List<Client> joined(String... names) {
        List<Client> joined = new ArrayList<>();
        for (String name : names) {
            Client client = new Client(name);
            client.join();
            deliverAll();
            joined.add(client);
        }
        return joined;
    }

    private void deliverAll() {
        boolean busy = true;
        int rounds = 0;
        while (busy) {
            assertTrue(rounds++ < 10000, "Clients and server never settle");
            busy = false;
            for (Client client : List.copyOf(clients.values())) {
                busy |= client.receive() | client.send();
            }
        }
    }

    private void fireTimeouts() {
        List<Runnable> due = List.copyOf(timeouts);
        timeouts.clear();
        due.forEach(Runnable::run);
    }

    private String usernameOf(String id) {
        return clients.keySet().stream().filter(user -> user.getId().equals(id))
                .map(User::getName).findFirst().orElse(null);
    }

    /** Trusts everybody except the given users, until their key is accepted */
    private static class TestKeys extends KnownKeys {
        private final Set<String> untrusted;

        TestKeys(Set<String> untrusted) {
            super(null, "");
            this.untrusted = untrusted;
        }

        @Override
        public boolean isTrusted(MlsMember member) {
            return !untrusted.contains(member.username());
        }

        @Override
        public String getKey(String username) {
            return "known";
        }

        @Override
        public boolean accept(MlsMember member) {
            untrusted.remove(member.username());
            return true;
        }
    }

    private class Client {
        private final User user = new User();
        private final Deque<PortoChatMessage> inbox = new ArrayDeque<>();
        private final Deque<Runnable> outbox = new ArrayDeque<>();
        private final Set<String> untrusted = new HashSet<>();
        private final List<String> reported = new ArrayList<>();
        private final List<ReceivedMessage> heard = new ArrayList<>();
        private final EncryptedChat chat;
        private boolean inChannel = false;
        private ByteString lastGroup;
        private ByteString lastKeyPackage;
        private PortoChatMessage lastWelcome;
        private int largestReceived = 0;

        Client(String name) {
            user.setName(name);
            clients.put(user, this);
            chat = new EncryptedChat(MlsIdentity.generate(name),
                    new TestKeys(untrusted),
                    EncryptedChatTest.this::usernameOf, this::queue, reported::add);
            chat.start();
        }

        private void queue(PortoChatMessage message) {
            // The server must never get to see the text
            assertFalse(message.toByteString().toStringUtf8().contains(SECRET));
            if (message.hasKeyPackageUpload()) {
                lastKeyPackage = message.getKeyPackageUpload().getKeyPackages(0);
            }
            outbox.add(() -> dispatch(message));
        }

        private void dispatch(PortoChatMessage message) {
            switch (message.getApplicationMessageCase()) {
                case KEYPACKAGEUPLOAD -> server.addKeyPackages(user,
                        message.getKeyPackageUpload().getKeyPackagesList());
                case OPENDIRECTGROUP -> clients.keySet().stream()
                        .filter(u -> u.getId().equals(message.getOpenDirectGroup().getUserId()))
                        .findFirst().ifPresent(other -> server.openDirectGroup(user, other));
                case GROUPCOMMIT -> server.handleCommit(user, message.getGroupCommit());
                case REJOINGROUP -> server.rejoin(user, message.getRejoinGroup().getGroupId());
                case CHATMESSAGE -> server.relayChat(user, message.getChatMessage());
                default -> throw new AssertionError("Unexpected " + message);
            }
        }

        void join() {
            inChannel = true;
            chat.channelJoined(CHANNEL);
            outbox.add(() -> server.channelJoined(CHANNEL, user));
        }

        void part() {
            inChannel = false;
            chat.channelParted(CHANNEL);
            outbox.add(() -> server.channelParted(CHANNEL, user));
        }

        void disconnect() {
            clients.remove(user);
            server.userDisconnected(user);
            clients.values().forEach(other -> other.chat.userGone(user.getId()));
        }

        boolean send() {
            Runnable next = outbox.poll();
            if (next != null) {
                next.run();
            }
            return next != null;
        }

        void sendAll() {
            while (send()) {
                // keep going
            }
        }

        boolean receive() {
            PortoChatMessage message = inbox.poll();
            if (message != null) {
                largestReceived = Math.max(largestReceived, message.getSerializedSize());
                if (message.hasChatMessage()) {
                    ReceivedMessage received = chat.receive(message.getChatMessage());
                    if (received != null) {
                        heard.add(received);
                    }
                } else {
                    if (message.hasGroupWelcome()) {
                        lastWelcome = message;
                        lastGroup = message.getGroupWelcome().getGroupId();
                    }
                    chat.handle(message);
                }
            }
            return message != null;
        }
    }
}
