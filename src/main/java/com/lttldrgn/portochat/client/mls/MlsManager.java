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

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.mls.KeyGeneration;
import org.bouncycastle.mls.KeyScheduleEpoch;
import org.bouncycastle.mls.TreeKEM.LeafIndex;
import org.bouncycastle.mls.TreeKEM.LeafNode;
import org.bouncycastle.mls.TreeKEM.LifeTime;
import org.bouncycastle.mls.TreeKEM.TreeKEMPublicKey;
import org.bouncycastle.mls.codec.Capabilities;
import org.bouncycastle.mls.codec.ContentType;
import org.bouncycastle.mls.codec.Credential;
import org.bouncycastle.mls.codec.CredentialType;
import org.bouncycastle.mls.codec.KeyPackage;
import org.bouncycastle.mls.codec.MLSInputStream;
import org.bouncycastle.mls.codec.MLSMessage;
import org.bouncycastle.mls.codec.MLSOutputStream;
import org.bouncycastle.mls.codec.Proposal;
import org.bouncycastle.mls.codec.Welcome;
import org.bouncycastle.mls.codec.WireFormat;
import org.bouncycastle.mls.crypto.MlsCipherSuite;
import org.bouncycastle.mls.crypto.Secret;
import org.bouncycastle.mls.protocol.Group;

/**
 * Holds this client's end-to-end encrypted groups (MLS, RFC 9420). This is the
 * only class that deals with the Bouncy Castle group API, which leaves some
 * checks to its caller.
 *
 * Failures are logged and reported by returning null or false. Always check
 * the result: a null from encrypt must never lead to sending the plain text.
 *
 * Group state is only kept in memory. An instance is not thread safe:
 * EncryptedChat only calls it while holding its own lock. Different instances
 * can be used at the same time.
 */
public class MlsManager {

    private static final Logger logger = Logger.getLogger(MlsManager.class.getName());
    static final MlsCipherSuite SUITE =
            MlsCipherSuite.BCMLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519;
    /**
     * Held while using Bouncy Castle. Its cipher suites are static and keep the
     * state of the current calculation, so two threads would corrupt each
     * other's results, even in different groups or connections. Creating another
     * suite doesn't help, because decoded messages always use the static one.
     */
    private static final Object CRYPTO_LOCK = new Object();
    /** How long messages from before a membership change are still accepted */
    static final long OLD_EPOCH_LIFETIME_NANOS = TimeUnit.SECONDS.toNanos(60);
    /** How many earlier epochs are kept, however recent they are */
    static final int MAX_OLD_EPOCHS = 5;
    private static final byte[] EMPTY = new byte[0];

    private final MlsIdentity identity;
    private final MemberVerifier verifier;
    private final LongSupplier nanoClock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, GroupState> groups = new HashMap<>();
    private final List<OwnKeyPackage> unusedKeyPackages = new ArrayList<>();

    /**
     * Creates a manager that is not in any group
     *
     * @param identity The identity to use in every group
     * @param verifier Checks members before they are accepted into a group
     */
    public MlsManager(MlsIdentity identity, MemberVerifier verifier) {
        this(identity, verifier, System::nanoTime);
    }

    /**
     * Lets tests control the time
     *
     * @param identity The identity to use in every group
     * @param verifier Checks members before they are accepted into a group
     * @param nanoClock Returns the current time like System.nanoTime
     */
    MlsManager(MlsIdentity identity, MemberVerifier verifier, LongSupplier nanoClock) {
        this.identity = identity;
        this.verifier = verifier;
        this.nanoClock = nanoClock;
    }

    /**
     * A membership change made by this client. It takes effect once
     * {@link #commitAccepted} is called.
     *
     * @param commit Message for the existing members
     * @param welcome Message for the added member, null if nobody was added
     */
    public record MembershipChange(byte[] commit, byte[] welcome) {
    }

    /**
     * A decrypted message
     *
     * @param sender The member that signed the message
     * @param content The decrypted content
     */
    public record DecryptedMessage(MlsMember sender, byte[] content) {
    }

    /**
     * A published key package and the private keys needed to join with it
     *
     * @param keyPackage The published part
     * @param initKey The private key for reading a welcome
     * @param leafKey The key pair for the first place in the group
     */
    private record OwnKeyPackage(KeyPackage keyPackage, byte[] initKey,
            AsymmetricCipherKeyPair leafKey) {
    }

    private record OldEpoch(Group group, long replacedAtNanos) {
    }

    private static class GroupState {
        private Group current;
        private Group pending = null; // result of our own unconfirmed commit
        private final Deque<OldEpoch> oldEpochs = new ArrayDeque<>();

        /**
         * Creates the state of a group this client just created or joined
         *
         * @param group The group in its current epoch
         */
        GroupState(Group group) {
            current = group;
        }
    }

    /**
     * Creates a key package that another member can use to add this client to a
     * group. Each one can only be used once.
     *
     * @return The encoded key package (null if an error occurred)
     */
    public byte[] createKeyPackage() {
        byte[] encoded = null;
        synchronized (CRYPTO_LOCK) {
            try {
                AsymmetricCipherKeyPair initKey = SUITE.getHPKE().generatePrivateKey();
                AsymmetricCipherKeyPair leafKey = SUITE.getHPKE().generatePrivateKey();
                KeyPackage keyPackage = new KeyPackage(SUITE,
                        SUITE.getHPKE().serializePublicKey(initKey.getPublic()),
                        createLeafNode(leafKey), new ArrayList<>(), identity.getPrivateKey());
                encoded = MLSOutputStream.encode(MLSMessage.keyPackage(keyPackage));
                unusedKeyPackages.add(new OwnKeyPackage(keyPackage,
                        SUITE.getHPKE().serializePrivateKey(initKey.getPrivate()), leafKey));
            } catch (Exception ex) {
                logger.log(Level.SEVERE, "Unable to create key package", ex);
            }
        }
        return encoded;
    }

    /**
     * Creates a group with this client as its only member
     *
     * @param groupId The id of the group
     *
     * @return true if successful, false if already in the group or an error occurred
     */
    public boolean createGroup(byte[] groupId) {
        boolean created = false;
        synchronized (CRYPTO_LOCK) {
            if (isInGroup(groupId)) {
                logger.log(Level.WARNING, "Can't create group, already in it");
            } else {
                try {
                    AsymmetricCipherKeyPair leafKey = SUITE.getHPKE().generatePrivateKey();
                    Group group = new Group(groupId, SUITE, leafKey, identity.getPrivateKey(),
                            createLeafNode(leafKey), new ArrayList<>());
                    groups.put(key(groupId), new GroupState(group));
                    created = true;
                } catch (Exception ex) {
                    logger.log(Level.SEVERE, "Unable to create group", ex);
                }
            }
        }
        return created;
    }

    /**
     * Joins a group this client was added to
     *
     * @param welcomeMessage The welcome created by the member that added us
     *
     * @return The id of the joined group (null if the welcome isn't for us, or
     *         the group has an invalid or untrusted member)
     */
    public byte[] joinGroup(byte[] welcomeMessage) {
        byte[] joinedId = null;
        synchronized (CRYPTO_LOCK) {
            MLSMessage message = decode(welcomeMessage, WireFormat.mls_welcome);
            if (message != null) {
                try {
                    OwnKeyPackage own = takeKeyPackage(message.welcome);
                    if (own == null) {
                        logger.log(Level.WARNING, "Welcome is not for this client");
                    } else {
                        Group group = new Group(own.initKey(), own.leafKey(),
                                identity.getPrivateKey(), own.keyPackage(), message.welcome, null,
                                new HashMap<>(), new HashMap<>());
                        byte[] groupId = group.getGroupID().clone();
                        if (isInGroup(groupId)) {
                            logger.log(Level.WARNING, "Ignoring welcome, already in group");
                        } else if (hasValidLeafSignatures(group)
                                && areMembersValid(members(group), List.of())) {
                            // Bouncy Castle doesn't check either of these when joining
                            groups.put(key(groupId), new GroupState(group));
                            joinedId = groupId;
                        }
                    }
                } catch (Exception ex) {
                    logger.log(Level.WARNING, "Unable to join group", ex);
                }
            }
        }
        return joinedId;
    }

    /**
     * Prepares adding a member. Nothing changes until {@link #commitAccepted}.
     *
     * @param groupId The id of the group
     * @param username The name of the user to add
     * @param keyPackageMessage The new member's key package
     *
     * @return The messages to send (null if the key package is invalid or for
     *         another user, or the user isn't trusted or is already in the group)
     */
    public MembershipChange addMember(byte[] groupId, String username, byte[] keyPackageMessage) {
        MembershipChange change = null;
        synchronized (CRYPTO_LOCK) {
            GroupState state = state(groupId);
            MLSMessage message = decode(keyPackageMessage, WireFormat.mls_key_package);
            if (state != null && message != null) {
                try {
                    KeyPackage keyPackage = message.keyPackage;
                    MlsMember member = toMember(keyPackage.getLeafNode());
                    if (keyPackage.getSuite().getSuiteID() != SUITE.getSuiteID()
                            || !keyPackage.verify()) {
                        logger.log(Level.WARNING, "Invalid key package");
                    } else if (member == null || !member.username().equals(username)) {
                        logger.log(Level.WARNING, "Key package is not for {0}", username);
                    } else {
                        change = commit(state, Proposal.add(keyPackage));
                    }
                } catch (Exception ex) {
                    logger.log(Level.WARNING, "Invalid key package", ex);
                }
            }
        }
        return change;
    }

    /**
     * Prepares removing a member. Nothing changes until {@link #commitAccepted}.
     *
     * @param groupId The id of the group
     * @param username The name of the member to remove
     *
     * @return The messages to send (null if the member can't be removed)
     */
    public MembershipChange removeMember(byte[] groupId, String username) {
        MembershipChange change = null;
        synchronized (CRYPTO_LOCK) {
            GroupState state = state(groupId);
            if (state != null) {
                LeafIndex leaf = null;
                for (Map.Entry<Integer, MlsMember> entry : members(state.current).entrySet()) {
                    if (entry.getValue().username().equals(username)) {
                        leaf = new LeafIndex(entry.getKey());
                    }
                }
                if (leaf == null) {
                    logger.log(Level.WARNING, "Can't remove {0}, not in group", username);
                } else if (leaf.equals(state.current.getIndex())) {
                    logger.log(Level.WARNING, "A member can't remove itself");
                } else {
                    change = commit(state, Proposal.remove(leaf));
                }
            }
        }
        return change;
    }

    /**
     * Applies this client's own membership change, once the server has accepted it
     *
     * @param groupId The id of the group
     *
     * @return true if successful, false if there is no change waiting
     */
    public boolean commitAccepted(byte[] groupId) {
        boolean applied = false;
        GroupState state = state(groupId);
        if (state != null) {
            if (state.pending != null) {
                advance(state, state.pending);
                applied = true;
            } else {
                logger.log(Level.WARNING, "No membership change is pending");
            }
        }
        return applied;
    }

    /**
     * Drops this client's own membership change, because the server rejected it
     *
     * @param groupId The id of the group
     */
    public void commitRejected(byte[] groupId) {
        GroupState state = state(groupId);
        if (state != null) {
            state.pending = null;
        }
    }

    /**
     * Applies a membership change made by another member. This drops a pending
     * change of our own, since that was made for the replaced epoch.
     *
     * @param groupId The id of the group
     * @param commit The commit
     *
     * @return true if successful, false if the commit is invalid or adds an
     *         untrusted member. The client then stays in the old epoch, can't
     *         follow the group any more and has to rejoin.
     */
    public boolean processCommit(byte[] groupId, byte[] commit) {
        boolean applied = false;
        synchronized (CRYPTO_LOCK) {
            GroupState state = state(groupId);
            PrivateHeader header = parseHeader(commit, groupId, ContentType.COMMIT);
            if (state != null && header != null) {
                Group current = state.current;
                if (header.epoch() != current.getEpoch()) {
                    logger.log(Level.WARNING, "Commit is for another epoch");
                } else {
                    try {
                        Group next = current.handle(commit, null);
                        Map<Integer, MlsMember> before = members(current);
                        Map<Integer, MlsMember> after = members(next);
                        int committer = readSender(current, header);
                        if (areMembersValid(after, before.values())
                                && isSameMember(committer, before, after)) {
                            advance(state, next);
                            applied = true;
                        }
                    } catch (Exception ex) {
                        logger.log(Level.WARNING, "Unable to process commit", ex);
                    }
                }
            }
        }
        return applied;
    }

    /**
     * Encrypts a message to all other members
     *
     * @param groupId The id of the group
     * @param content The content to encrypt
     *
     * @return The encrypted message (null if not in the group or an error occurred)
     */
    public byte[] encrypt(byte[] groupId, byte[] content) {
        byte[] encrypted = null;
        synchronized (CRYPTO_LOCK) {
            GroupState state = state(groupId);
            if (state != null) {
                try {
                    encrypted = MLSOutputStream.encode(state.current.protect(EMPTY, content, 0));
                } catch (Exception ex) {
                    logger.log(Level.SEVERE, "Unable to encrypt message", ex);
                }
            }
        }
        return encrypted;
    }

    /**
     * Decrypts a message from another member. Each message can only be
     * decrypted once.
     *
     * @param groupId The id of the group
     * @param message The encrypted message
     *
     * @return The content and the member that sent it (null if the message
     *         isn't a valid one from a member)
     */
    public DecryptedMessage decrypt(byte[] groupId, byte[] message) {
        DecryptedMessage decrypted = null;
        synchronized (CRYPTO_LOCK) {
            GroupState state = state(groupId);
            PrivateHeader header = parseHeader(message, groupId, ContentType.APPLICATION);
            if (state != null && header != null) {
                Group group = findEpoch(state, header.epoch());
                if (group == null) {
                    logger.log(Level.WARNING, "Message is from an unknown or expired epoch");
                } else {
                    try {
                        // This also checks that the member named in the sender data
                        // signed the message, so the sender can be relied on afterwards
                        byte[] content = group.unprotect(
                                (MLSMessage) MLSInputStream.decode(message, MLSMessage.class))[1];
                        MlsMember sender = members(group).get(readSender(group, header));
                        decrypted = new DecryptedMessage(sender, content);
                    } catch (Exception ex) {
                        logger.log(Level.WARNING, "Unable to decrypt message", ex);
                    }
                }
            }
        }
        return decrypted;
    }

    /**
     * Checks whether this client is in a group
     *
     * @param groupId The id of the group
     *
     * @return true if this client is in the group
     */
    public boolean isInGroup(byte[] groupId) {
        return groups.containsKey(key(groupId));
    }

    /**
     * Gets the members of a group
     *
     * @param groupId The id of the group
     *
     * @return The current members, including this client (null if not in the
     *         group)
     */
    public List<MlsMember> getMembers(byte[] groupId) {
        GroupState state = state(groupId);
        return (state != null ? new ArrayList<>(members(state.current).values()) : null);
    }

    /**
     * Gets how far a group has progressed
     *
     * @param groupId The id of the group
     *
     * @return The current epoch, which goes up with every membership change (-1 if
     *         not in the group)
     */
    public long getEpoch(byte[] groupId) {
        GroupState state = state(groupId);
        return (state != null ? state.current.getEpoch() : -1);
    }

    /**
     * Forgets a group and its keys. Another member still has to remove this
     * client from it.
     *
     * @param groupId The id of the group
     */
    public void leaveGroup(byte[] groupId) {
        groups.remove(key(groupId));
    }

    /**
     * Gives tests access to the state needed to forge messages
     *
     * @param groupId The id of the group
     *
     * @return Bouncy Castle's group (null if not in the group)
     */
    Group getCurrentGroup(byte[] groupId) {
        GroupState state = state(groupId);
        return (state != null ? state.current : null);
    }

    private LeafNode createLeafNode(AsymmetricCipherKeyPair leafKey) throws Exception {
        return new LeafNode(SUITE, SUITE.getHPKE().serializePublicKey(leafKey.getPublic()),
                identity.getPublicKey(),
                Credential.forBasic(identity.getUsername().getBytes(StandardCharsets.UTF_8)),
                new Capabilities(), new LifeTime(), new ArrayList<>(), identity.getPrivateKey());
    }

    /**
     * Finds the key package a welcome was made for. It counts as used from
     * then on, even if joining fails.
     *
     * @param welcome The welcome from the member that added this client
     *
     * @return The key package (null if the welcome is for none of them)
     *
     * @throws Exception If a key package can't be encoded
     */
    private OwnKeyPackage takeKeyPackage(Welcome welcome) throws Exception {
        OwnKeyPackage own = null;
        for (OwnKeyPackage candidate : unusedKeyPackages) {
            if (welcome.find(candidate.keyPackage()) != -1) {
                own = candidate;
                break;
            }
        }
        unusedKeyPackages.remove(own);
        return own;
    }

    private MembershipChange commit(GroupState state, Proposal proposal) {
        MembershipChange change = null;
        if (state.pending != null) {
            logger.log(Level.WARNING, "Another membership change is pending");
        } else {
            try {
                byte[] leafSecret = new byte[SUITE.getKDF().getHashLength()];
                random.nextBytes(leafSecret);
                // Include the tree so new members don't have to fetch it, and
                // always replace our own keys
                Group.CommitOptions options =
                        new Group.CommitOptions(List.of(proposal), true, true, null);
                Group.GroupWithMessage result = state.current.commit(new Secret(leafSecret),
                        options, new Group.MessageOptions(true, EMPTY, 0),
                        new Group.CommitParameters(Group.NORMAL_COMMIT_PARAMS));
                if (areMembersValid(members(result.group), members(state.current).values())) {
                    byte[] welcome = null;
                    if (proposal.getAdd() != null) {
                        MLSMessage welcomeMessage = new MLSMessage(WireFormat.mls_welcome);
                        welcomeMessage.welcome = result.message.welcome;
                        welcome = MLSOutputStream.encode(welcomeMessage);
                    }
                    change = new MembershipChange(
                            MLSOutputStream.encode(result.message), welcome);
                    state.pending = result.group;
                }
            } catch (Exception ex) {
                logger.log(Level.WARNING, "Unable to change group members", ex);
            }
        }
        return change;
    }

    private void advance(GroupState state, Group next) {
        state.oldEpochs.addFirst(new OldEpoch(state.current, nanoClock.getAsLong()));
        if (state.oldEpochs.size() > MAX_OLD_EPOCHS) {
            state.oldEpochs.removeLast();
        }
        state.current = next;
        state.pending = null;
    }

    /**
     * Finds the keys for messages from the current or a recent epoch
     *
     * @param state The state of the group
     * @param epoch The epoch a message was sent in
     *
     * @return The group as it was in the epoch (null if unknown or expired)
     */
    private Group findEpoch(GroupState state, long epoch) {
        long now = nanoClock.getAsLong();
        state.oldEpochs.removeIf(old -> now - old.replacedAtNanos() > OLD_EPOCH_LIFETIME_NANOS);

        Group group = (state.current.getEpoch() == epoch ? state.current : null);
        Iterator<OldEpoch> oldEpochs = state.oldEpochs.iterator();
        while (group == null && oldEpochs.hasNext()) {
            Group old = oldEpochs.next().group();
            if (old.getEpoch() == epoch) {
                group = old;
            }
        }
        return group;
    }

    private GroupState state(byte[] groupId) {
        GroupState state = groups.get(key(groupId));
        if (state == null) {
            logger.log(Level.WARNING, "Not in group");
        }
        return state;
    }

    private static String key(byte[] groupId) {
        return HexFormat.of().formatHex(groupId);
    }

    /**
     * Decodes a message from the network
     *
     * @param data The encoded message
     * @param expected The type the message should have
     *
     * @return The message (null if it is malformed or of another type)
     */
    private static MLSMessage decode(byte[] data, WireFormat expected) {
        MLSMessage message = null;
        try {
            message = (MLSMessage) MLSInputStream.decode(data, MLSMessage.class);
            if (message.wireFormat != expected) {
                logger.log(Level.WARNING, "Unexpected message type {0}", message.wireFormat);
                message = null;
            }
        } catch (Exception ex) {
            logger.log(Level.WARNING, "Malformed message", ex);
        }
        return message;
    }

    /**
     * Lists the members of a group
     *
     * @param group The group to list
     *
     * @return The members of the group by leaf index. The value is null for a
     *         member without a usable name, which areMembersValid rejects.
     */
    private static Map<Integer, MlsMember> members(Group group) {
        Map<Integer, MlsMember> members = new TreeMap<>();
        TreeKEMPublicKey tree = group.getTree();
        for (int i = 0; i < tree.getSize().leafCount(); i++) {
            LeafNode leaf = tree.getLeafNode(new LeafIndex(i));
            if (leaf != null) {
                members.put(i, toMember(leaf));
            }
        }
        return members;
    }

    private static MlsMember toMember(LeafNode leaf) {
        MlsMember member = null;
        if (leaf.getCredentialType() == CredentialType.basic) {
            try {
                // Unlike new String(), this fails for invalid UTF-8. Replacing
                // it would let different names look the same.
                String username = StandardCharsets.UTF_8.newDecoder().decode(
                        ByteBuffer.wrap(leaf.getCredential().getIdentity())).toString();
                if (!username.isEmpty()) {
                    member = new MlsMember(username,
                            HexFormat.of().formatHex(leaf.getSignatureKey()));
                }
            } catch (CharacterCodingException ex) {
                logger.log(Level.WARNING, "Username is not valid UTF-8", ex);
            }
        }
        return member;
    }

    private static boolean hasValidLeafSignatures(Group group) throws Exception {
        boolean valid = true;
        TreeKEMPublicKey tree = group.getTree();
        for (int i = 0; valid && i < tree.getSize().leafCount(); i++) {
            LeafNode leaf = tree.getLeafNode(new LeafIndex(i));
            valid = (leaf == null || leaf.verify(SUITE, leaf.toBeSigned(group.getGroupID(), i)));
        }
        if (!valid) {
            logger.log(Level.WARNING, "Group has a member with an invalid signature");
        }
        return valid;
    }

    /**
     * Checks that names and keys are usable and unique, and that new members
     * are trusted
     *
     * @param members The members to check
     * @param known Members that were checked before
     *
     * @return true if all members are acceptable
     */
    private boolean areMembersValid(Map<Integer, MlsMember> members, Collection<MlsMember> known) {
        boolean valid = true;
        Set<String> usernames = new HashSet<>();
        Set<String> signatureKeys = new HashSet<>();
        // Check all names before asking the verifier, which may remember what it's asked
        for (MlsMember member : members.values()) {
            if (member == null) {
                logger.log(Level.WARNING, "Group has a member without a valid name");
                valid = false;
            } else if (!usernames.add(member.username())
                    || !signatureKeys.add(member.signatureKey())) {
                logger.log(Level.WARNING, "Duplicate member {0}", member.username());
                valid = false;
            }
        }

        MlsMember self = identity.toMember();
        Iterator<MlsMember> remaining = members.values().iterator();
        while (valid && remaining.hasNext()) {
            MlsMember member = remaining.next();
            if (!member.equals(self) && !known.contains(member) && !verifier.isTrusted(member)) {
                logger.log(Level.WARNING, "Untrusted key for {0}", member.username());
                valid = false;
            }
        }
        return valid;
    }

    /**
     * A commit replaces the committer's leaf. Checks that it wasn't used to
     * take on another name or key.
     *
     * @param leaf The leaf index of the committer
     * @param before The members before the commit
     * @param after The members after the commit
     *
     * @return true if the name and the key are still the same
     */
    private static boolean isSameMember(int leaf, Map<Integer, MlsMember> before,
            Map<Integer, MlsMember> after) {
        boolean same = before.get(leaf).equals(after.get(leaf));
        if (!same) {
            logger.log(Level.WARNING, "Committer changed its identity");
        }
        return same;
    }

    /**
     * The unencrypted fields of a PrivateMessage (RFC 9420 section 6.3)
     *
     * @param groupId The id of the group
     * @param epoch The epoch the message was sent in
     * @param contentType Whether it holds a chat message or a commit
     * @param encryptedSenderData The encrypted leaf index of the sender
     * @param ciphertext The encrypted content
     */
    private record PrivateHeader(byte[] groupId, long epoch, byte contentType,
            byte[] encryptedSenderData, byte[] ciphertext) {
    }

    /**
     * Reads the unencrypted fields of a message
     *
     * @param data The encoded message
     * @param groupId The id the message should have
     * @param expected The content type the message should have
     *
     * @return The header (null if the message is malformed, of another type or for
     *         another group)
     */
    private static PrivateHeader parseHeader(byte[] data, byte[] groupId, ContentType expected) {
        PrivateHeader header = null;
        MLSMessage message = decode(data, WireFormat.mls_private_message);
        if (message != null && message.getContentType() != expected) {
            logger.log(Level.WARNING, "Unexpected content type {0}", message.getContentType());
        } else if (message != null) {
            try {
                MLSInputStream stream = new MLSInputStream(data);
                stream.read(short.class); // version
                stream.read(short.class); // wire format
                byte[] messageGroupId = stream.readOpaque();
                long epoch = (long) stream.read(long.class);
                byte contentType = (byte) stream.read(byte.class);
                stream.readOpaque(); // authenticated data
                if (Arrays.equals(messageGroupId, groupId)) {
                    header = new PrivateHeader(messageGroupId, epoch, contentType,
                            stream.readOpaque(), stream.readOpaque());
                } else {
                    logger.log(Level.WARNING, "Message is for another group");
                }
            } catch (Exception ex) {
                logger.log(Level.WARNING, "Malformed message", ex);
            }
        }
        return header;
    }

    /**
     * Reads who sent a message (RFC 9420 section 6.3.2). Bouncy Castle uses
     * this to check the signature but doesn't return it. Any member can write
     * any sender here, so only use this after the signature has been verified.
     *
     * @param group The group in the epoch of the message
     * @param header The unencrypted fields of the message
     *
     * @return The leaf index of the sender
     *
     * @throws Exception If the sender can't be decrypted
     */
    private static int readSender(Group group, PrivateHeader header) throws Exception {
        MLSOutputStream authenticatedData = new MLSOutputStream();
        authenticatedData.writeOpaque(header.groupId());
        authenticatedData.write(header.epoch());
        authenticatedData.write(header.contentType());
        KeyGeneration keys = KeyScheduleEpoch.senderDataKeys(SUITE,
                group.getKeySchedule().senderDataSecret.value().clone(), header.ciphertext());
        byte[] senderData = SUITE.getAEAD().open(keys.key, keys.nonce,
                authenticatedData.toByteArray(), header.encryptedSenderData());
        // Starts with the leaf index, followed by the generation and reuse guard
        return ByteBuffer.wrap(senderData).getInt();
    }
}
