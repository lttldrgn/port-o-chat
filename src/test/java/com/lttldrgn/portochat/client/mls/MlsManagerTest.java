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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.mls.GroupKeySet;
import org.bouncycastle.mls.TreeKEM.LeafIndex;
import org.bouncycastle.mls.TreeKEM.LeafNode;
import org.bouncycastle.mls.TreeKEM.LifeTime;
import org.bouncycastle.mls.codec.AuthenticatedContent;
import org.bouncycastle.mls.codec.Capabilities;
import org.bouncycastle.mls.codec.Credential;
import org.bouncycastle.mls.codec.FramedContent;
import org.bouncycastle.mls.codec.KeyPackage;
import org.bouncycastle.mls.codec.MLSInputStream;
import org.bouncycastle.mls.codec.MLSMessage;
import org.bouncycastle.mls.codec.MLSOutputStream;
import org.bouncycastle.mls.codec.PrivateMessage;
import org.bouncycastle.mls.codec.Proposal;
import org.bouncycastle.mls.codec.Sender;
import org.bouncycastle.mls.codec.WireFormat;
import org.bouncycastle.mls.crypto.Secret;
import org.bouncycastle.mls.protocol.Group;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.lttldrgn.portochat.client.mls.MlsManager.DecryptedMessage;
import com.lttldrgn.portochat.client.mls.MlsManager.MembershipChange;

/**
 * Tests group membership, encryption and the rejection of forged data
 */
class MlsManagerTest {

    private static final byte[] GROUP = {1, 2, 3};

    private final AtomicLong clock = new AtomicLong();
    private MlsIdentity aliceIdentity;
    private MlsIdentity bobIdentity;
    private MlsIdentity carolIdentity;
    private MlsManager alice;
    private MlsManager bob;
    private MlsManager carol;
    private final Logger mlsLogger = Logger.getLogger(MlsManager.class.getName());
    private final List<LogRecord> logged = new ArrayList<>();
    private final Handler logHandler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void captureLog() {
        mlsLogger.addHandler(logHandler);
        mlsLogger.setUseParentHandlers(false);
    }

    @AfterEach
    void releaseLog() {
        mlsLogger.removeHandler(logHandler);
        mlsLogger.setUseParentHandlers(true);
    }

    @BeforeEach
    void createClients() throws Exception {
        aliceIdentity = MlsIdentity.generate("alice");
        bobIdentity = MlsIdentity.generate("bob");
        carolIdentity = MlsIdentity.generate("carol");
        alice = client(aliceIdentity);
        bob = client(bobIdentity);
        carol = client(carolIdentity);
    }

    @Test
    void messagesReachEveryMemberWithTheirSender() throws Exception {
        createGroupOfThree();

        byte[] message = bob.encrypt(GROUP, bytes("hello"));

        for (MlsManager receiver : List.of(alice, carol)) {
            DecryptedMessage decrypted = receiver.decrypt(GROUP, message);
            assertEquals("hello", text(decrypted));
            assertEquals(bobIdentity.toMember(), decrypted.sender());
        }
    }

    @Test
    void everyoneAgreesOnMembersAndEpoch() throws Exception {
        createGroupOfThree();

        List<MlsMember> expected = List.of(aliceIdentity.toMember(),
                bobIdentity.toMember(), carolIdentity.toMember());
        for (MlsManager member : List.of(alice, bob, carol)) {
            assertEquals(expected, member.getMembers(GROUP));
            assertEquals(2, member.getEpoch(GROUP));
        }
    }

    @Test
    void joinerCannotReadEarlierMessages() throws Exception {
        createGroupOfTwo();
        byte[] message = alice.encrypt(GROUP, bytes("before carol"));
        add(alice, carol, bob);

        assertRejected("unknown or expired epoch",
                carol.decrypt(GROUP, message));
    }

    @Test
    void removedMemberCannotReadLaterMessages() throws Exception {
        createGroupOfThree();
        MembershipChange change = alice.removeMember(GROUP, "bob");
        assertNull(change.welcome());
        carol.processCommit(GROUP, change.commit());
        alice.commitAccepted(GROUP);

        assertRejected("Unable to process commit",
                bob.processCommit(GROUP, change.commit()));
        byte[] message = alice.encrypt(GROUP, bytes("bob is gone"));
        assertEquals("bob is gone", text(carol.decrypt(GROUP, message)));
        assertRejected("unknown or expired epoch",
                bob.decrypt(GROUP, message));
    }

    @Test
    void removedMemberCanBeAddedAgain() throws Exception {
        createGroupOfThree();
        carol.processCommit(GROUP, alice.removeMember(GROUP, "bob").commit());
        alice.commitAccepted(GROUP);
        bob = client(bobIdentity);

        add(alice, bob, carol);

        assertEquals("back", text(carol.decrypt(GROUP, bob.encrypt(GROUP, bytes("back")))));
    }

    @Test
    void replayedAndTamperedMessagesAreRejected() throws Exception {
        createGroupOfTwo();
        byte[] message = alice.encrypt(GROUP, bytes("once"));
        bob.decrypt(GROUP, message);
        assertRejected("Unable to decrypt message",
                bob.decrypt(GROUP, message));

        byte[] tampered = alice.encrypt(GROUP, bytes("tampered"));
        tampered[tampered.length - 1] ^= 1;
        assertRejected("Unable to decrypt message",
                bob.decrypt(GROUP, tampered));

        assertEquals("next", text(bob.decrypt(GROUP, alice.encrypt(GROUP, bytes("next")))));
    }

    @Test
    void garbageIsRejected() throws Exception {
        createGroupOfTwo();
        byte[] garbage = {0, 1, 0, 2, 127, 127};

        assertRejected("Malformed message",
                bob.decrypt(GROUP, garbage));
        assertRejected("Malformed message",
                bob.decrypt(GROUP, new byte[0]));
        assertRejected("Malformed message",
                bob.processCommit(GROUP, garbage));
        assertRejected("Malformed message",
                bob.addMember(GROUP, "carol", garbage));
        assertRejected("Malformed message",
                bob.joinGroup(garbage));
    }

    @Test
    void messagesForOtherGroupsAreRejected() throws Exception {
        createGroupOfTwo();
        byte[] otherGroup = {9};
        bob.createGroup(otherGroup);
        byte[] message = alice.encrypt(GROUP, bytes("hi"));

        assertRejected("Message is for another group",
                bob.decrypt(otherGroup, message));
        assertRejected("Not in group",
                carol.decrypt(GROUP, message));
    }

    @Test
    void memberCannotForgeAnotherSender() throws Exception {
        createGroupOfThree();

        // Derived separately from carol's own keys, which works while she
        // hasn't sent or received anything in this epoch
        Group group = carol.getCurrentGroup(GROUP);
        GroupKeySet keys = group.getKeySchedule().getEncryptionKeys(group.getTree().getSize());

        // Control: a message built this way is accepted with the real sender
        byte[] genuine = forge(group, keys, carolIdentity, 2);
        assertEquals(carolIdentity.toMember(), bob.decrypt(GROUP, genuine).sender());

        byte[] forged = forge(group, keys, carolIdentity, 0);
        assertRejected("Message signature failed to verify", bob.decrypt(GROUP, forged));
    }

    @Test
    void lateMessagesAreAcceptedForAWhile() throws Exception {
        createGroupOfTwo();
        byte[] first = alice.encrypt(GROUP, bytes("first"));
        byte[] second = alice.encrypt(GROUP, bytes("second"));
        add(alice, carol, bob);

        clock.addAndGet(MlsManager.OLD_EPOCH_LIFETIME_NANOS);
        assertEquals("first", text(bob.decrypt(GROUP, first)));
        clock.incrementAndGet();
        assertRejected("unknown or expired epoch",
                bob.decrypt(GROUP, second));
    }

    @Test
    void rejectedCommitChangesNothing() throws Exception {
        createGroupOfTwo();
        alice.addMember(GROUP, "carol", carol.createKeyPackage());
        assertRejected("Another membership change is pending",
                alice.removeMember(GROUP, "bob"));
        assertEquals("still here", text(bob.decrypt(GROUP, alice.encrypt(GROUP, bytes("still here")))));

        alice.commitRejected(GROUP);

        assertEquals(1, alice.getEpoch(GROUP));
        assertRejected("No membership change is pending",
                alice.commitAccepted(GROUP));
        add(alice, carol, bob);
        assertEquals("ok", text(carol.decrypt(GROUP, bob.encrypt(GROUP, bytes("ok")))));
    }

    @Test
    void losingACommitRaceFollowsTheWinner() throws Exception {
        createGroupOfThree();
        MlsManager dave = client(MlsIdentity.generate("dave"));
        MembershipChange winner = alice.addMember(GROUP, "dave", dave.createKeyPackage());
        bob.removeMember(GROUP, "carol");

        bob.processCommit(GROUP, winner.commit());
        carol.processCommit(GROUP, winner.commit());
        alice.commitAccepted(GROUP);
        dave.joinGroup(winner.welcome());

        assertRejected("No membership change is pending",
                bob.commitAccepted(GROUP));
        assertEquals("hi", text(dave.decrypt(GROUP, bob.encrypt(GROUP, bytes("hi")))));
    }

    @Test
    void untrustedUserCannotBeAdded() throws Exception {
        alice = new MlsManager(aliceIdentity, member -> !member.username().equals("bob"));
        alice.createGroup(GROUP);

        assertRejected("Untrusted key for bob",
                alice.addMember(GROUP, "bob", bob.createKeyPackage()));

        assertEquals(List.of(aliceIdentity.toMember()), alice.getMembers(GROUP));
        // The failed change isn't left pending
        assertNotNull(alice.addMember(GROUP, "carol", carol.createKeyPackage()));
    }

    @Test
    void untrustedUserAddedBySomeoneElseIsRejected() throws Exception {
        bob = new MlsManager(bobIdentity, member -> !member.username().equals("carol"));
        createGroupOfTwo();
        MembershipChange change = alice.addMember(GROUP, "carol", carol.createKeyPackage());

        assertRejected("Untrusted key for carol",
                bob.processCommit(GROUP, change.commit()));
        assertEquals(1, bob.getEpoch(GROUP));
    }

    @Test
    void joinerRejectsGroupWithUntrustedMember() throws Exception {
        bob = new MlsManager(bobIdentity, member -> !member.username().equals("alice"));
        alice.createGroup(GROUP);
        MembershipChange change = alice.addMember(GROUP, "bob", bob.createKeyPackage());

        assertRejected("Untrusted key for alice",
                bob.joinGroup(change.welcome()));
        assertFalse(bob.isInGroup(GROUP));
    }

    @Test
    void nameAlreadyInGroupIsRejected() throws Exception {
        createGroupOfTwo();
        MlsManager impostor = client(MlsIdentity.generate("bob"));

        assertRejected("Duplicate member bob",
                alice.addMember(GROUP, "bob", impostor.createKeyPackage()));
    }

    @Test
    void committerCannotChangeItsName() throws Exception {
        createGroupOfThree();
        byte[] leafSecret = new byte[32];
        new SecureRandom().nextBytes(leafSecret);
        Group.LeafNodeOptions rename = new Group.LeafNodeOptions(
                Credential.forBasic(bytes("dave")), new Capabilities(), new ArrayList<>());
        byte[] commit = MLSOutputStream.encode(carol.getCurrentGroup(GROUP).commit(
                new Secret(leafSecret), new Group.CommitOptions(List.of(), true, true, rename),
                new Group.MessageOptions(true, new byte[0], 0),
                new Group.CommitParameters(Group.NORMAL_COMMIT_PARAMS)).message);

        assertRejected("Committer changed its identity",
                bob.processCommit(GROUP, commit));
    }

    @Test
    void keyPackageSignedWithAnotherKeyIsRejected() throws Exception {
        // Mallory claims bob's public key without having his private key
        MlsIdentity mallory = MlsIdentity.generate("bob");
        byte[] keyPackage = replace(client(mallory).createKeyPackage(),
                mallory.getPublicKey(), bobIdentity.getPublicKey());
        alice.createGroup(GROUP);

        assertRejected("Invalid key package",
                alice.addMember(GROUP, "bob", keyPackage));
    }

    @Test
    void joinerRejectsGroupWithForgedMember() throws Exception {
        // Mallory starts a group containing a made-up leaf for bob
        MlsIdentity mallory = MlsIdentity.generate("mallory");
        AsymmetricCipherKeyPair malloryLeafKey = MlsManager.SUITE.getHPKE().generatePrivateKey();
        Group group = new Group(GROUP, MlsManager.SUITE, malloryLeafKey, mallory.getPrivateKey(),
                leaf(mallory, malloryLeafKey), new ArrayList<>());
        MlsIdentity fakeBob = MlsIdentity.generate("bob");
        byte[] forgedLeaf = replace(MLSOutputStream.encode(
                leaf(fakeBob, MlsManager.SUITE.getHPKE().generatePrivateKey())),
                fakeBob.getPublicKey(), bobIdentity.getPublicKey());
        group.getTree().addLeaf((LeafNode) MLSInputStream.decode(forgedLeaf, LeafNode.class));
        group.getTree().setHashAll();
        MLSMessage keyPackage = (MLSMessage) MLSInputStream.decode(
                carol.createKeyPackage(), MLSMessage.class);
        byte[] leafSecret = new byte[32];
        new SecureRandom().nextBytes(leafSecret);
        MLSMessage welcome = new MLSMessage(WireFormat.mls_welcome);
        welcome.welcome = group.commit(new Secret(leafSecret),
                new Group.CommitOptions(List.of(
                        Proposal.add(keyPackage.keyPackage)), true, true, null),
                new Group.MessageOptions(true, new byte[0], 0),
                new Group.CommitParameters(Group.NORMAL_COMMIT_PARAMS)).message.welcome;

        assertRejected("invalid signature",
                carol.joinGroup(MLSOutputStream.encode(welcome)));
    }

    @Test
    void keyPackageOfAnotherUserIsRejected() throws Exception {
        alice.createGroup(GROUP);

        assertRejected("Key package is not for bob",
                alice.addMember(GROUP, "bob", carol.createKeyPackage()));
    }

    @Test
    void keyPackageOnlyWorksOnce() throws Exception {
        alice.createGroup(GROUP);
        MembershipChange change = alice.addMember(GROUP, "bob", bob.createKeyPackage());
        bob.joinGroup(change.welcome());
        bob.leaveGroup(GROUP);

        assertRejected("not for this client",
                bob.joinGroup(change.welcome()));
        assertRejected("not for this client",
                carol.joinGroup(change.welcome()));
    }

    @Test
    void identityCanBeRestored() throws Exception {
        MlsIdentity restored = MlsIdentity.fromPrivateKey("bob", bobIdentity.getPrivateKey());

        assertEquals(bobIdentity.toMember(), restored.toMember());
        assertArrayEquals(bobIdentity.getPrivateKey(), restored.getPrivateKey());
        assertNull(MlsIdentity.fromPrivateKey("bob", new byte[3]));
    }

    @Test
    void clientsCanBeUsedOnDifferentThreads() throws Exception {
        List<Future<Integer>> results = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                results.add(threads.submit(MlsManagerTest::countDelivered));
            }
        }
        for (Future<Integer> result : results) {
            assertEquals(20, result.get());
        }
    }

    /**
     * Sends a message in each of 20 new groups
     *
     * @return How many of the messages arrived
     */
    private static int countDelivered() {
        MlsManager sender = new MlsManager(MlsIdentity.generate("sender"), member -> true);
        MlsManager receiver = new MlsManager(MlsIdentity.generate("receiver"), member -> true);
        int delivered = 0;
        for (byte i = 0; i < 20; i++) {
            byte[] group = {i};
            sender.createGroup(group);
            MembershipChange change = sender.addMember(group, "receiver", receiver.createKeyPackage());
            sender.commitAccepted(group);
            receiver.joinGroup(change.welcome());
            DecryptedMessage message = receiver.decrypt(group, sender.encrypt(group, bytes("hello")));
            if (message != null && text(message).equals("hello")) {
                delivered++;
            }
        }
        return delivered;
    }

    /**
     * Checks that a call failed, and for the expected reason
     *
     * @param reason Part of the logged message or of its exception's message
     * @param result What the call returned
     */
    private void assertRejected(String reason, Object result) {
        assertTrue(result == null || Boolean.FALSE.equals(result), "Not rejected: " + result);
        LogRecord last = logged.get(logged.size() - 1);
        String text = new SimpleFormatter().formatMessage(last)
                + (last.getThrown() != null ? " " + last.getThrown().getMessage() : "");
        assertTrue(text.contains(reason), text);
        logged.clear();
    }

    private MlsManager client(MlsIdentity identity) {
        return new MlsManager(identity, member -> true, clock::get);
    }

    private void createGroupOfTwo() throws Exception {
        alice.createGroup(GROUP);
        add(alice, bob);
    }

    private void createGroupOfThree() throws Exception {
        createGroupOfTwo();
        add(alice, carol, bob);
    }

    private String name(MlsManager client) {
        return (client == bob ? "bob" : "carol");
    }

    private void add(MlsManager committer, MlsManager joiner, MlsManager... others)
            throws Exception {
        MembershipChange change = committer.addMember(GROUP, name(joiner), joiner.createKeyPackage());
        for (MlsManager other : others) {
            assertTrue(other.processCommit(GROUP, change.commit()));
        }
        assertTrue(committer.commitAccepted(GROUP));
        assertArrayEquals(GROUP, joiner.joinGroup(change.welcome()));
    }

    private static LeafNode leaf(MlsIdentity identity, AsymmetricCipherKeyPair leafKey)
            throws Exception {
        return new LeafNode(MlsManager.SUITE,
                MlsManager.SUITE.getHPKE().serializePublicKey(leafKey.getPublic()),
                identity.getPublicKey(), Credential.forBasic(bytes(identity.getUsername())),
                new Capabilities(), new LifeTime(), new ArrayList<>(),
                identity.getPrivateKey());
    }

    /**
     * Swaps a key inside an encoded message
     *
     * @param data The encoded message
     * @param from The key to look for
     * @param to The key to put in its place
     *
     * @return A changed copy of the message
     */
    private static byte[] replace(byte[] data, byte[] from, byte[] to) {
        HexFormat hex = HexFormat.of();
        String original = hex.formatHex(data);
        String replaced = original.replace(hex.formatHex(from), hex.formatHex(to));
        assertNotEquals(original, replaced);
        return hex.parseHex(replaced);
    }

    /**
     * Builds a message with a chosen sender, signed with the identity's own key
     *
     * @param group The group to send to
     * @param keys The keys of the current epoch
     * @param identity The identity that signs the message
     * @param sender The leaf index to claim
     *
     * @return The encoded message
     *
     * @throws Exception If the message can't be built
     */
    private static byte[] forge(Group group, GroupKeySet keys, MlsIdentity identity,
            int sender) throws Exception {
        byte[] context = MLSOutputStream.encode(
                group.getGroupInfo(false).groupInfo.getGroupContext());
        FramedContent content = FramedContent.application(GROUP, group.getEpoch(),
                Sender.forMember(new LeafIndex(sender)), new byte[0], bytes("forged"));
        AuthenticatedContent signed = AuthenticatedContent.sign(WireFormat.mls_private_message,
                content, MlsManager.SUITE, identity.getPrivateKey(), context);
        MLSMessage message = new MLSMessage(WireFormat.mls_private_message);
        message.privateMessage = PrivateMessage.protect(signed, MlsManager.SUITE,
                keys, group.getKeySchedule().senderDataSecret.value(), 0, new SecureRandom());
        return MLSOutputStream.encode(message);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(DecryptedMessage message) {
        return new String(message.content(), StandardCharsets.UTF_8);
    }
}
