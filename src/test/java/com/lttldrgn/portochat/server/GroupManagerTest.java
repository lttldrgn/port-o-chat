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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import com.lttldrgn.portochat.client.mls.MlsIdentity;
import com.lttldrgn.portochat.client.mls.MlsManager;
import com.lttldrgn.portochat.client.mls.MlsManager.DecryptedMessage;
import com.lttldrgn.portochat.client.mls.MlsManager.MembershipChange;
import com.lttldrgn.portochat.client.mls.MlsMember;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.CommitResult;
import com.lttldrgn.portochat.proto.Portochat.GroupCommit;
import com.lttldrgn.portochat.proto.Portochat.GroupTarget;
import com.lttldrgn.portochat.proto.Portochat.MembershipRequest;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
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
 * Runs the group manager against clients with real MLS groups. Messages wait
 * in queues, so a test decides when they arrive and when timeouts happen.
 */
class GroupManagerTest {

    private static final String CHANNEL = "#test";
    private static final Logger MLS_LOGGER = Logger.getLogger(MlsManager.class.getName());
    private static final Logger MANAGER_LOGGER = Logger.getLogger(GroupManager.class.getName());

    private final Map<User, Client> clients = new HashMap<>();
    private final List<Runnable> timeouts = new ArrayList<>();
    private final GroupManager manager = new GroupManager(
            (user, message) -> clients.get(user).inbox.add(message),
            (task, delayMillis) -> timeouts.add(task));

    @BeforeEach
    void silenceLogs() {
        // Rejections are expected here
        MLS_LOGGER.setLevel(Level.OFF);
        MANAGER_LOGGER.setLevel(Level.OFF);
    }

    @AfterEach
    void restoreLogs() {
        MLS_LOGGER.setLevel(null);
        MANAGER_LOGGER.setLevel(null);
    }

    @Test
    void channelMembersShareAGroup() {
        List<Client> all = joined("alice", "bob", "carol");

        assertInSameGroup(all);
        assertEveryoneCanTalk(all);
    }

    @Test
    void simultaneousJoinsAreAllAdded() {
        List<Client> all = List.of(new Client("a"), new Client("b"), new Client("c"), new Client("d"));
        all.forEach(client -> client.join(CHANNEL));

        deliverAll();

        assertInSameGroup(all);
    }

    @Test
    void userWithoutKeyPackagesIsLeftOut() {
        List<Client> all = joined("alice", "bob");
        User old = new User();
        old.setName("old");

        manager.channelJoined(CHANNEL, old);
        deliverAll();

        assertInSameGroup(all);
    }

    @Test
    void partedUserIsRemovedAndGetsNothingMore() {
        List<Client> all = joined("alice", "bob", "carol");
        Client bob = all.get(1);
        manager.channelParted(CHANNEL, bob.user);

        // Not even before the removal is committed
        all.get(0).say(CHANNEL, "secret");
        deliverAll();

        assertTrue(bob.heard.isEmpty());
        assertInSameGroup(List.of(all.get(0), all.get(2)));
        assertFalse(manager.relayChat(bob.user, ChatMessage.newBuilder()
                .setGroupId(all.get(0).groupId(CHANNEL)).build()));
    }

    @Test
    void userThatComesBackBeforeItsRemovalIsAddedAgain() {
        List<Client> all = joined("alice", "bob");
        Client bob = all.get(1);

        bob.part(CHANNEL);
        bob.join(CHANNEL);
        bob.sendAll();
        deliverAll();

        assertInSameGroup(all);
        assertEveryoneCanTalk(all);
    }

    @Test
    void disconnectedCommitterIsReplaced() {
        List<Client> all = joined("alice", "bob");
        Client carol = new Client("carol");
        carol.join(CHANNEL);
        carol.sendAll();
        assertTrue(all.get(0).inbox.peek().hasMembershipRequest());

        all.get(0).disconnect();
        deliverAll();

        assertInSameGroup(List.of(all.get(1), carol));
    }

    @Test
    void silentCommitterIsReplacedAndItsLateCommitRejected() {
        List<Client> all = joined("alice", "bob");
        Client alice = all.get(0);
        Client carol = new Client("carol");
        carol.join(CHANNEL);
        carol.sendAll();
        alice.receive(); // makes the commit but doesn't send it yet

        fireTimeouts();
        assertTrue(all.get(1).inbox.peek().hasMembershipRequest());
        alice.send();
        assertFalse(alice.inbox.peekLast().getCommitResult().getAccepted());
        deliverAll();

        List<Client> everyone = List.of(alice, all.get(1), carol);
        assertInSameGroup(everyone);
        assertEveryoneCanTalk(everyone);
    }

    @Test
    void commitForAReplacedRequestIsRejected() {
        List<Client> all = joined("alice", "bob");
        Client alice = all.get(0);
        Client carol = new Client("carol");
        carol.join(CHANNEL);
        carol.sendAll();
        alice.receive(); // commit that adds carol is on its way

        // Same committer and epoch, but now it should remove bob
        manager.channelParted(CHANNEL, carol.user);
        manager.channelParted(CHANNEL, all.get(1).user);
        deliverAll();

        assertInSameGroup(List.of(alice));
        assertFalse(carol.isIn(CHANNEL));
    }

    @Test
    void onlyTheAskedMemberCanCommit() {
        List<Client> all = joined("alice", "bob");
        Client carol = new Client("carol");
        carol.join(CHANNEL);
        carol.sendAll();
        MembershipRequest request = all.get(0).inbox.peek().getMembershipRequest();
        GroupCommit forged = GroupCommit.newBuilder().setGroupId(request.getGroupId())
                .setRequestId(request.getRequestId()).setEpoch(1)
                .setCommit(ByteString.copyFromUtf8("x")).setWelcome(ByteString.copyFromUtf8("x")).build();

        manager.handleCommit(all.get(1).user, forged);

        CommitResult result = all.get(1).inbox.peekLast().getCommitResult();
        assertFalse(result.getAccepted());
        assertEquals(request.getRequestId(), result.getRequestId());
        deliverAll();
        assertInSameGroup(List.of(all.get(0), all.get(1), carol));
    }

    @Test
    void userNobodyAddsDoesNotBlockOthersAndIsRetried() {
        List<Client> all = joined("alice", "bob");
        all.forEach(client -> client.untrusted.add("mallory"));
        Client mallory = new Client("mallory");
        mallory.join(CHANNEL);
        deliverAll();
        fireTimeouts();
        deliverAll();
        fireTimeouts();
        deliverAll();
        assertFalse(mallory.isIn(CHANNEL));
        assertEveryoneCanTalk(all);

        all.forEach(client -> client.untrusted.clear());
        fireTimeouts();
        deliverAll();

        assertInSameGroup(List.of(all.get(0), all.get(1), mallory));
    }

    @Test
    void groupIsReplacedWhenNobodyRemovesAUser() {
        List<Client> all = joined("alice", "bob", "carol");
        ByteString oldId = all.get(0).groupId(CHANNEL);
        all.get(0).silent = true;
        manager.channelParted(CHANNEL, all.get(1).user);
        deliverAll();
        all.get(2).silent = true;
        fireTimeouts();
        deliverAll();
        all.get(0).silent = false;
        all.get(2).silent = false;

        fireTimeouts();
        deliverAll();

        List<Client> remaining = List.of(all.get(0), all.get(2));
        assertInSameGroup(remaining);
        assertNotEquals(oldId, remaining.get(0).groupId(CHANNEL));
        assertEveryoneCanTalk(remaining);
    }

    @Test
    void lostClientIsAddedAgain() {
        List<Client> all = joined("alice", "bob");
        Client bob = all.get(1);

        manager.rejoin(bob.user, bob.groupId(CHANNEL));
        deliverAll();

        assertInSameGroup(all);
        assertEveryoneCanTalk(all);
    }

    @Test
    void renamedUserIsAddedUnderItsNewName() {
        List<Client> all = joined("alice", "bob");

        all.get(0).rename("alicia");
        deliverAll();

        assertInSameGroup(all);
        assertEveryoneCanTalk(all);
    }

    @Test
    void bothUsersOpeningADirectConversationShareOneGroup() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        alice.outbox.add(() -> manager.openDirectGroup(alice.user, bob.user));
        bob.outbox.add(() -> manager.openDirectGroup(bob.user, alice.user));

        deliverAll();

        assertEquals(alice.groupId(bob.user.getId()), bob.groupId(alice.user.getId()));
        alice.say(bob.user.getId(), "hi bob");
        deliverAll();
        assertEquals(List.of("alice: hi bob"), bob.heard);
        ByteString oldId = bob.groupId(alice.user.getId());

        // The conversation ends when one of them disconnects
        alice.disconnect();
        assertFalse(manager.relayChat(bob.user, ChatMessage.newBuilder().setGroupId(oldId).build()));
    }

    @Test
    void keyPackagesAreRequestedOnceWhenRunningLow() {
        Client alice = new Client("alice");
        Client bob = new Client("bob");
        deliverAll();
        bob.silent = true;
        for (int i = 0; i < 4; i++) {
            String channel = "#" + i;
            alice.join(channel);
            alice.sendAll();
            manager.channelJoined(channel, bob.user);
        }
        while (alice.receive() || alice.send()) {
            // bob doesn't answer
        }

        List<PortoChatMessage> requests = bob.inbox.stream()
                .filter(PortoChatMessage::hasKeyPackageRequest).toList();
        assertEquals(1, requests.size());
        assertEquals(GroupManager.KEY_PACKAGE_TARGET - (GroupManager.KEY_PACKAGE_MINIMUM - 1),
                requests.get(0).getKeyPackageRequest().getCount());
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
    void randomActivityEndsInOneWorkingGroup(long seed) {
        Random random = new Random(seed);
        List<Client> connected = new ArrayList<>();
        Set<Client> inChannel = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            connected.add(new Client("user" + i));
        }

        for (int step = 0; step < 250; step++) {
            Client client = connected.get(random.nextInt(connected.size()));
            int action = random.nextInt(100);
            if (action < 42) {
                client.receive();
            } else if (action < 84) {
                client.send();
            } else if (action < 92) {
                if (inChannel.add(client)) {
                    client.join(CHANNEL);
                } else {
                    inChannel.remove(client);
                    client.part(CHANNEL);
                }
            } else if (action < 95) {
                client.say(CHANNEL, "chatter");
            } else if (action < 98) {
                if (!timeouts.isEmpty()) {
                    timeouts.remove(random.nextInt(timeouts.size())).run();
                }
            } else {
                client.disconnect();
                inChannel.remove(client);
                connected.remove(client);
                connected.add(new Client("new" + step));
            }
        }
        for (Client client : connected) {
            if (inChannel.add(client)) {
                client.join(CHANNEL);
            }
        }
        deliverAll();
        // Users that nobody could add meanwhile are retried
        fireTimeouts();
        deliverAll();

        assertInSameGroup(connected);
        assertEveryoneCanTalk(connected);
    }

    private List<Client> joined(String... names) {
        List<Client> joined = new ArrayList<>();
        for (String name : names) {
            Client client = new Client(name);
            client.join(CHANNEL);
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

    private static void assertInSameGroup(List<Client> expected) {
        Set<String> names = expected.stream().map(c -> c.user.getName()).collect(Collectors.toSet());
        Client first = expected.get(0);
        for (Client client : expected) {
            assertTrue(client.isIn(CHANNEL), client.user + " is not in the group");
            assertEquals(first.groupId(CHANNEL), client.groupId(CHANNEL));
            byte[] id = client.groupId(CHANNEL).toByteArray();
            assertEquals(first.mls.getEpoch(id), client.mls.getEpoch(id));
            assertEquals(names, client.mls.getMembers(id).stream()
                    .map(MlsMember::username).collect(Collectors.toSet()));
        }
    }

    private void assertEveryoneCanTalk(List<Client> members) {
        members.forEach(client -> client.heard.clear());
        members.forEach(client -> client.say(CHANNEL, "hello"));
        deliverAll();
        for (Client client : members) {
            Set<String> expected = members.stream().filter(c -> c != client)
                    .map(c -> c.user.getName() + ": hello").collect(Collectors.toSet());
            assertEquals(expected, new HashSet<>(client.heard));
            assertEquals(expected.size(), client.heard.size());
        }
    }

    /**
     * A client as the server sees it, with the MLS side for real
     */
    private class Client {
        private final User user = new User();
        private final Deque<PortoChatMessage> inbox = new ArrayDeque<>();
        private final Deque<Runnable> outbox = new ArrayDeque<>();
        private final Map<String, ByteString> groups = new HashMap<>();
        private final Map<ByteString, Long> pendingRequests = new HashMap<>();
        private final Set<String> untrusted = new HashSet<>();
        private final List<String> heard = new ArrayList<>();
        private MlsManager mls;
        private boolean silent = false; // ignores membership requests

        Client(String name) {
            clients.put(user, this);
            user.setName(name);
            start();
        }

        private void start() {
            mls = new MlsManager(MlsIdentity.generate(user.getName()),
                    member -> !untrusted.contains(member.username()));
            uploadKeyPackages(5);
        }

        private void uploadKeyPackages(int count) {
            List<ByteString> keyPackages = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                keyPackages.add(ByteString.copyFrom(mls.createKeyPackage()));
            }
            outbox.add(() -> manager.addKeyPackages(user, keyPackages));
        }

        void rename(String name) {
            send();
            user.setName(name);
            groups.clear();
            manager.userRenamed(user);
            start();
        }

        void join(String channel) {
            outbox.add(() -> manager.channelJoined(channel, user));
        }

        void part(String channel) {
            forget(channel);
            outbox.add(() -> manager.channelParted(channel, user));
        }

        void disconnect() {
            clients.get(user).inbox.clear();
            outbox.clear();
            manager.userDisconnected(user);
        }

        void say(String target, String text) {
            if (isIn(target)) {
                ByteString id = groupId(target);
                byte[] encrypted = mls.encrypt(id.toByteArray(), ByteString.copyFromUtf8(text).toByteArray());
                assertNotNull(encrypted);
                outbox.add(() -> manager.relayChat(user, ChatMessage.newBuilder().setGroupId(id)
                        .setEncryptedContent(ByteString.copyFrom(encrypted)).build()));
            }
        }

        ByteString groupId(String target) {
            return groups.get(target);
        }

        boolean isIn(String target) {
            return groups.containsKey(target) && mls.isInGroup(groups.get(target).toByteArray());
        }

        private void forget(String target) {
            ByteString old = groups.remove(target);
            if (old != null) {
                mls.leaveGroup(old.toByteArray());
                pendingRequests.remove(old);
            }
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
                handle(message);
            }
            return message != null;
        }

        private void handle(PortoChatMessage message) {
            switch (message.getApplicationMessageCase()) {
                case KEYPACKAGEREQUEST -> uploadKeyPackages(message.getKeyPackageRequest().getCount());
                case CREATEGROUP -> {
                    ByteString id = message.getCreateGroup().getGroupId();
                    replace(message.getCreateGroup().getTarget(), id);
                    assertTrue(mls.createGroup(id.toByteArray()));
                }
                case GROUPWELCOME -> {
                    ByteString id = message.getGroupWelcome().getGroupId();
                    replace(message.getGroupWelcome().getTarget(), id);
                    byte[] joined = mls.joinGroup(message.getGroupWelcome().getWelcome().toByteArray());
                    if (joined != null) {
                        assertArrayEquals(id.toByteArray(), joined);
                    } else {
                        outbox.add(() -> manager.rejoin(user, id));
                    }
                }
                case MEMBERSHIPREQUEST -> handleRequest(message.getMembershipRequest());
                case COMMITRESULT -> {
                    CommitResult result = message.getCommitResult();
                    ByteString id = result.getGroupId();
                    if (pendingRequests.remove(id, result.getRequestId())) {
                        if (result.getAccepted()) {
                            assertTrue(mls.commitAccepted(id.toByteArray()));
                        } else {
                            mls.commitRejected(id.toByteArray());
                        }
                    }
                }
                case GROUPCOMMIT -> {
                    ByteString id = message.getGroupCommit().getGroupId();
                    if (mls.isInGroup(id.toByteArray())) {
                        pendingRequests.remove(id);
                        if (!mls.processCommit(id.toByteArray(), message.getGroupCommit().getCommit().toByteArray())) {
                            outbox.add(() -> manager.rejoin(user, id));
                        }
                    }
                }
                case CHATMESSAGE -> {
                    DecryptedMessage decrypted = mls.decrypt(
                            message.getChatMessage().getGroupId().toByteArray(),
                            message.getChatMessage().getEncryptedContent().toByteArray());
                    if (decrypted != null) {
                        heard.add(decrypted.sender().username() + ": "
                                + ByteString.copyFrom(decrypted.content()).toStringUtf8());
                    }
                }
                default -> throw new AssertionError("Unexpected " + message);
            }
        }

        private void replace(GroupTarget target, ByteString id) {
            String key = target.hasChannel() ? target.getChannel() : target.getUserId();
            forget(key);
            groups.put(key, id);
        }

        private void handleRequest(MembershipRequest request) {
            byte[] id = request.getGroupId().toByteArray();
            if (!silent && mls.isInGroup(id)) {
                mls.commitRejected(id);
                long epoch = mls.getEpoch(id);
                MembershipChange change = request.hasAdd()
                        ? mls.addMember(id, request.getAdd().getUserName(), request.getAdd().getKeyPackage().toByteArray())
                        : mls.removeMember(id, request.getRemove().getUserName());
                if (change != null) {
                    pendingRequests.put(request.getGroupId(), request.getRequestId());
                    GroupCommit commit = ProtoUtil.createGroupCommit(request.getGroupId(),
                            request.getRequestId(), epoch, ByteString.copyFrom(change.commit()),
                            change.welcome() != null ? ByteString.copyFrom(change.welcome()) : null)
                            .getGroupCommit();
                    outbox.add(() -> manager.handleCommit(user, commit));
                }
            }
        }
    }
}
