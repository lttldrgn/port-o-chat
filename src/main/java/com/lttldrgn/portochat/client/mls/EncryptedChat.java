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

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.lttldrgn.portochat.client.mls.MlsManager.DecryptedMessage;
import com.lttldrgn.portochat.client.mls.MlsManager.MembershipChange;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat.ChatContent;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.CommitResult;
import com.lttldrgn.portochat.proto.Portochat.CreateGroup;
import com.lttldrgn.portochat.proto.Portochat.GroupCommit;
import com.lttldrgn.portochat.proto.Portochat.GroupTarget;
import com.lttldrgn.portochat.proto.Portochat.GroupWelcome;
import com.lttldrgn.portochat.proto.Portochat.MembershipRequest;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The client's side of end-to-end encrypted chat on one server connection. It
 * makes the group changes the server asks for, and encrypts and decrypts the
 * chat messages.
 *
 * The server decides who is asked to join which group, so it isn't trusted to
 * say who a message is from or who can read a direct conversation.
 */
public class EncryptedChat {

    static final int KEY_PACKAGE_COUNT = 10;
    /** Leaves room in a network frame for the encryption and addressing */
    static final int MAX_TEXT_BYTES = 60000;
    static final int MAX_WAITING_MESSAGES = 100;
    private static final int MAX_REJOINS = 5;
    private static final Logger logger = Logger.getLogger(EncryptedChat.class.getName());

    private final String username;
    private final MlsMember self;
    private final KnownKeys knownKeys;
    private final MlsManager mls;
    private final Function<String, String> usernames;
    private final Consumer<PortoChatMessage> sender;
    private final Consumer<String> untrustedListener;

    private final Set<String> joinedChannels = new HashSet<>();
    private final Map<GroupTarget, Conversation> conversations = new HashMap<>();
    /** Users whose key was rejected during the current call */
    private final Set<String> rejected = new HashSet<>();
    /** Users to tell the listener about after the current call */
    private final Set<String> toReport = new HashSet<>();
    /** The last rejected key of each user that has one */
    private final Map<String, String> changedKeys = new HashMap<>();
    /** Rejected keys the listener knows about */
    private final Set<MlsMember> reported = new HashSet<>();

    /**
     * A decrypted chat message
     *
     * @param sender Name of the user that signed the message
     * @param text The message
     * @param isAction True if the message is an action
     * @param channel The channel, null for a direct message
     */
    public record ReceivedMessage(String sender, String text, boolean isAction, String channel) {
    }

    /** How well a conversation is protected at the moment */
    public enum Status {
        /** A direct conversation without messages so far */
        NOT_STARTED,
        /** Messages wait until the group is ready */
        WAITING,
        ENCRYPTED,
        /** No messages can be sent, usually because of a changed key */
        BLOCKED
    }

    /**
     * What is known about the key of a user
     *
     * @param username Name of the user
     * @param knownKey The trusted key in hex, null if there is none yet
     * @param changedKey Another key the user has now, null if there is none
     */
    public record UserKey(String username, String knownKey, String changedKey) {
    }

    /** A channel or a direct conversation */
    private static class Conversation {
        private ByteString groupId = null; // null while waiting for the server
        private Long requestId = null; // request our unconfirmed commit is for
        private final List<ChatContent> waiting = new ArrayList<>();
        private boolean blocked = false; // until there is a working group again
        private ByteString failedGroupId = null; // group we were in according to the server
        private final Set<String> refused = new HashSet<>(); // users we wouldn't add
        private int rejoins = 0; // since the last sign that the group works
    }

    /**
     * Creates the chat for a user that just logged in
     *
     * @param identity This user's identity
     * @param knownKeys Decides which keys to trust
     * @param usernames Finds a username by user id, returns null if unknown
     * @param sender Queues a message for the server. Must not block.
     * @param untrustedListener Gets the name of a user whose key was rejected
     */
    public EncryptedChat(MlsIdentity identity, KnownKeys knownKeys,
            Function<String, String> usernames, Consumer<PortoChatMessage> sender,
            Consumer<String> untrustedListener) {
        username = identity.getUsername();
        self = identity.toMember();
        this.knownKeys = knownKeys;
        mls = new MlsManager(identity, this::checkMember);
        this.usernames = usernames;
        this.sender = sender;
        this.untrustedListener = untrustedListener;
    }

    /**
     * Makes this client available for groups. Call this once the user list has
     * been requested, so users are known before the first group arrives.
     */
    public synchronized void start() {
        uploadKeyPackages(KEY_PACKAGE_COUNT);
    }

    /**
     * Call before asking the server to join a channel
     *
     * @param channel Name of the channel
     */
    public synchronized void channelJoined(String channel) {
        joinedChannels.add(channel);
    }

    /**
     * Call before telling the server that the user left a channel
     *
     * @param channel Name of the channel
     */
    public synchronized void channelParted(String channel) {
        joinedChannels.remove(channel);
        endConversation(channelTarget(channel));
    }

    /**
     * Call when another user has disconnected or doesn't exist
     *
     * @param userId Id of the user
     */
    public synchronized void userGone(String userId) {
        endConversation(userTarget(userId));
    }

    /**
     * Encrypts and sends a message. It waits here if the group isn't ready yet.
     *
     * @param destination Name of the channel or id of the user
     * @param isChannel True if the destination is a channel
     * @param isAction True if the message is an action
     * @param text The message
     *
     * @return false if the message can't be sent
     */
    public synchronized boolean send(String destination, boolean isChannel, boolean isAction,
            String text) {
        ChatContent content = ChatContent.newBuilder().setText(text).setIsAction(isAction).build();
        GroupTarget target = (isChannel ? channelTarget(destination) : userTarget(destination));
        boolean isNew = !conversations.containsKey(target);
        Conversation conversation = conversations.computeIfAbsent(target, k -> new Conversation());

        boolean sent = false;
        if (content.getSerializedSize() > MAX_TEXT_BYTES) {
            logger.log(Level.WARNING, "Message is too long to send");
        } else if (conversation.blocked) {
            logger.log(Level.WARNING, "Message not sent, because there is no usable encrypted group");
        } else if (isReady(target, conversation)) {
            sent = encryptAndSend(target, conversation, content);
        } else if (conversation.waiting.size() < MAX_WAITING_MESSAGES) {
            conversation.waiting.add(content);
            sent = true;
        } else {
            logger.log(Level.WARNING, "Too many messages are waiting for the encrypted group");
        }
        if (isNew && !isChannel) {
            sender.accept(ProtoUtil.createOpenDirectGroup(destination));
        }
        return sent;
    }

    /**
     * Decrypts a chat message
     *
     * @param message The encrypted message
     *
     * @return The message (null if it can't be decrypted)
     */
    public synchronized ReceivedMessage receive(ChatMessage message) {
        ReceivedMessage received = null;
        // Use our own idea of what the group is for, not what the message says
        GroupTarget target = findTarget(message.getGroupId());
        if (target != null) {
            DecryptedMessage decrypted = mls.decrypt(message.getGroupId().toByteArray(),
                    message.getEncryptedContent().toByteArray());
            if (decrypted != null) {
                conversations.get(target).rejoins = 0;
                try {
                    ChatContent content = ChatContent.parseFrom(decrypted.content());
                    received = new ReceivedMessage(decrypted.sender().username(),
                            content.getText(), content.getIsAction(),
                            target.hasChannel() ? target.getChannel() : null);
                } catch (InvalidProtocolBufferException ex) {
                    logger.log(Level.WARNING, "Ignoring malformed chat content", ex);
                }
            }
        } else {
            logger.log(Level.INFO, "Ignoring message for a group this client is not in");
        }
        return received;
    }

    /**
     * Gets how well a conversation is protected at the moment
     *
     * @param destination Name of the channel or id of the user
     * @param isChannel True if the destination is a channel
     *
     * @return The status
     */
    public synchronized Status getStatus(String destination, boolean isChannel) {
        GroupTarget target = (isChannel ? channelTarget(destination) : userTarget(destination));
        Conversation conversation = conversations.get(target);
        Status status;
        if (conversation == null) {
            // The server starts the group of a channel without being asked
            status = (isChannel ? Status.WAITING : Status.NOT_STARTED);
        } else if (conversation.blocked) {
            status = Status.BLOCKED;
        } else {
            status = (isReady(target, conversation) ? Status.ENCRYPTED : Status.WAITING);
        }
        return status;
    }

    /**
     * Gets the keys of users, so they can be compared with what those users see
     *
     * @param names The names of the users
     *
     * @return What is known about each key, in the same order
     */
    public synchronized List<UserKey> getKeys(Collection<String> names) {
        List<UserKey> keys = new ArrayList<>();
        for (String name : names) {
            keys.add(name.equals(username) ? new UserKey(name, self.signatureKey(), null)
                    : new UserKey(name, knownKeys.getKey(name), changedKeys.get(name)));
        }
        return keys;
    }

    /**
     * Trusts the changed key of a user, and restores the conversations that
     * were blocked because of it
     *
     * @param name The user
     * @param key The key that the user of this client has checked
     *
     * @return false if the key can't be stored
     */
    public synchronized boolean acceptKey(String name, String key) {
        boolean accepted = knownKeys.accept(new MlsMember(name, key));
        if (accepted) {
            changedKeys.remove(name, key);
            // Warn again if an earlier key comes back
            reported.removeIf(member -> member.username().equals(name));
            for (Conversation conversation : conversations.values()) {
                retry(conversation, name);
            }
        }
        return accepted;
    }

    /**
     * Asks the server for a working group if the conversation was waiting for a
     * key to be accepted
     *
     * @param conversation The conversation to check
     * @param acceptedName Name of the user whose key was accepted
     */
    private void retry(Conversation conversation, String acceptedName) {
        ByteString groupId = null;
        if (conversation.blocked && conversation.failedGroupId != null) {
            groupId = conversation.failedGroupId;
        } else if (conversation.groupId != null && conversation.refused.contains(acceptedName)
                && mls.getMembers(conversation.groupId.toByteArray()).size() == 1) {
            // With nobody else in the group, the server makes a new one right
            // away. Otherwise it tries to add the user again by itself.
            groupId = conversation.groupId;
            mls.leaveGroup(groupId.toByteArray());
            conversation.groupId = null;
        }
        if (groupId != null) {
            conversation.blocked = false;
            conversation.failedGroupId = null;
            conversation.requestId = null;
            conversation.rejoins = 0;
            sender.accept(ProtoUtil.createRejoinGroup(groupId));
        }
    }

    /**
     * Handles the messages the server uses to manage groups. Ignores others.
     *
     * @param message The message from the server
     */
    public void handle(PortoChatMessage message) {
        Set<String> untrusted;
        synchronized (this) {
            rejected.clear();
            switch (message.getApplicationMessageCase()) {
                case KEYPACKAGEREQUEST:
                    uploadKeyPackages(Math.min(KEY_PACKAGE_COUNT,
                            message.getKeyPackageRequest().getCount()));
                    break;
                case CREATEGROUP:
                    handleCreateGroup(message.getCreateGroup());
                    break;
                case GROUPWELCOME:
                    handleWelcome(message.getGroupWelcome());
                    break;
                case MEMBERSHIPREQUEST:
                    handleMembershipRequest(message.getMembershipRequest());
                    break;
                case COMMITRESULT:
                    handleCommitResult(message.getCommitResult());
                    break;
                case GROUPCOMMIT:
                    handleCommit(message.getGroupCommit());
                    break;
                default:
                    break;
            }
            untrusted = Set.copyOf(toReport);
            toReport.clear();
        }
        // Not while holding the lock, since the listener may need other locks
        untrusted.forEach(untrustedListener);
    }

    private void handleCreateGroup(CreateGroup createGroup) {
        GroupTarget target = createGroup.getTarget();
        if (isWanted(target)) {
            Conversation conversation = replaceGroup(target);
            if (mls.createGroup(createGroup.getGroupId().toByteArray())) {
                conversation.groupId = createGroup.getGroupId();
                sendWaiting(target, conversation);
            }
        }
    }

    private void handleWelcome(GroupWelcome welcome) {
        GroupTarget target = welcome.getTarget();
        if (isWanted(target)) {
            Conversation conversation = replaceGroup(target);
            // Our old membership may still be there under the same id
            mls.leaveGroup(welcome.getGroupId().toByteArray());
            byte[] joined = mls.joinGroup(welcome.getWelcome().toByteArray());
            if (joined != null && welcome.getGroupId().equals(ByteString.copyFrom(joined))) {
                conversation.groupId = welcome.getGroupId();
                if (hasOnlyExpectedMembers(target, conversation)) {
                    sendWaiting(target, conversation);
                }
            } else {
                if (joined != null) {
                    logger.log(Level.WARNING, "Welcome is for another group than announced");
                    mls.leaveGroup(joined);
                }
                groupFailed(conversation, welcome.getGroupId());
            }
        }
    }

    private void handleMembershipRequest(MembershipRequest request) {
        GroupTarget target = findTarget(request.getGroupId());
        if (target != null) {
            Conversation conversation = conversations.get(target);
            byte[] groupId = request.getGroupId().toByteArray();
            // This request replaces an earlier one that wasn't confirmed
            mls.commitRejected(groupId);
            conversation.requestId = null;

            long epoch = mls.getEpoch(groupId);
            MembershipChange change = null;
            if (request.hasRemove()) {
                change = mls.removeMember(groupId, request.getRemove().getUserName());
            } else if (isExpectedMember(target, request.getAdd().getUserName())) {
                change = mls.addMember(groupId, request.getAdd().getUserName(),
                        request.getAdd().getKeyPackage().toByteArray());
                if (change == null && !rejected.isEmpty()) {
                    conversation.refused.addAll(rejected);
                    if (!target.hasChannel()) {
                        block(conversation);
                    }
                }
            } else {
                logger.log(Level.WARNING, "Refusing to add {0} to a direct conversation",
                        request.getAdd().getUserName());
            }
            // Without an answer the server asks somebody else
            if (change != null) {
                conversation.requestId = request.getRequestId();
                sender.accept(ProtoUtil.createGroupCommit(request.getGroupId(),
                        request.getRequestId(), epoch, ByteString.copyFrom(change.commit()),
                        change.welcome() != null ? ByteString.copyFrom(change.welcome()) : null));
            }
        }
    }

    private void handleCommitResult(CommitResult result) {
        GroupTarget target = findTarget(result.getGroupId());
        Conversation conversation = conversations.get(target);
        // Ignore the result of a commit that was already dropped
        if (conversation != null && conversation.requestId != null
                && conversation.requestId == result.getRequestId()) {
            conversation.requestId = null;
            if (result.getAccepted()) {
                if (mls.commitAccepted(result.getGroupId().toByteArray())) {
                    conversation.blocked = false;
                    sendWaiting(target, conversation);
                } else {
                    mls.leaveGroup(result.getGroupId().toByteArray());
                    conversation.groupId = null;
                    groupFailed(conversation, result.getGroupId());
                }
            } else {
                mls.commitRejected(result.getGroupId().toByteArray());
            }
        }
    }

    private void handleCommit(GroupCommit commit) {
        GroupTarget target = findTarget(commit.getGroupId());
        if (target != null) {
            Conversation conversation = conversations.get(target);
            byte[] groupId = commit.getGroupId().toByteArray();
            conversation.requestId = null;
            if (mls.processCommit(groupId, commit.getCommit().toByteArray())) {
                conversation.rejoins = 0;
                hasOnlyExpectedMembers(target, conversation);
            } else {
                mls.leaveGroup(groupId);
                conversation.groupId = null;
                groupFailed(conversation, commit.getGroupId());
            }
        }
    }

    /**
     * Asks to be added again after a group failed, unless that would fail again
     *
     * @param conversation The conversation of the group
     * @param groupId The id the server knows the group by
     */
    private void groupFailed(Conversation conversation, ByteString groupId) {
        conversation.failedGroupId = groupId;
        if (!rejected.isEmpty()) {
            block(conversation);
        } else if (conversation.rejoins < MAX_REJOINS) {
            conversation.rejoins++;
            sender.accept(ProtoUtil.createRejoinGroup(groupId));
        } else {
            logger.log(Level.SEVERE, "Giving up on joining the encrypted group");
            block(conversation);
        }
    }

    /**
     * Stops sending until there is a working group again. Drops the waiting
     * messages, so they don't turn up much later.
     *
     * @param conversation The conversation to block
     */
    private void block(Conversation conversation) {
        conversation.blocked = true;
        conversation.waiting.clear();
    }

    private void uploadKeyPackages(int count) {
        List<ByteString> keyPackages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] keyPackage = mls.createKeyPackage();
            if (keyPackage != null) {
                keyPackages.add(ByteString.copyFrom(keyPackage));
            }
        }
        sender.accept(ProtoUtil.createKeyPackageUpload(keyPackages));
    }

    /**
     * Checks the key of a member, and remembers it if it was rejected
     *
     * @param member The member to check
     *
     * @return true if the key is trusted
     */
    private boolean checkMember(MlsMember member) {
        boolean trusted = knownKeys.isTrusted(member);
        if (trusted) {
            changedKeys.remove(member.username());
        } else {
            rejected.add(member.username());
            changedKeys.put(member.username(), member.signatureKey());
            // The server keeps trying, which shouldn't repeat the warning
            if (reported.add(member)) {
                toReport.add(member.username());
            }
        }
        return trusted;
    }

    /**
     * A group is ready if messages in it reach somebody. Being alone in a
     * channel is fine, but in a direct conversation the other user is missing.
     *
     * @param target What the conversation is for
     * @param conversation The conversation to check
     *
     * @return true if messages can be sent now
     */
    private boolean isReady(GroupTarget target, Conversation conversation) {
        return conversation.groupId != null && (target.hasChannel()
                || mls.getMembers(conversation.groupId.toByteArray()).size() > 1);
    }

    /**
     * Sends the messages that were waiting, if the group is ready now
     *
     * @param target What the conversation is for
     * @param conversation The conversation
     */
    private void sendWaiting(GroupTarget target, Conversation conversation) {
        if (isReady(target, conversation)) {
            for (ChatContent content : conversation.waiting) {
                encryptAndSend(target, conversation, content);
            }
            conversation.waiting.clear();
        }
    }

    /**
     * Encrypts a message and sends it to the group
     *
     * @param target What the conversation is for
     * @param conversation A conversation that is ready
     * @param content The message
     *
     * @return false if it can't be encrypted, in which case nothing is sent
     */
    private boolean encryptAndSend(GroupTarget target, Conversation conversation,
            ChatContent content) {
        byte[] encrypted = mls.encrypt(conversation.groupId.toByteArray(), content.toByteArray());
        if (encrypted != null) {
            // The server fills in the sender
            sender.accept(ProtoUtil.createEncryptedChatMessage("",
                    target.hasChannel() ? target.getChannel() : target.getUserId(),
                    target.hasChannel(), conversation.groupId, ByteString.copyFrom(encrypted)));
        }
        return encrypted != null;
    }

    /**
     * Makes sure that the server didn't get anybody else into a direct
     * conversation. Leaves the group if it did.
     *
     * @param target What the conversation is for
     * @param conversation A conversation that has a group
     *
     * @return false if the group had an unexpected member
     */
    private boolean hasOnlyExpectedMembers(GroupTarget target, Conversation conversation) {
        boolean expected = true;
        for (MlsMember member : mls.getMembers(conversation.groupId.toByteArray())) {
            expected &= isExpectedMember(target, member.username());
        }
        if (!expected) {
            logger.log(Level.SEVERE, "Leaving a direct conversation with an unexpected member");
            mls.leaveGroup(conversation.groupId.toByteArray());
            conversation.groupId = null;
            block(conversation);
        }
        return expected;
    }

    /**
     * Checks whether a user belongs in a conversation
     *
     * @param target What the conversation is for
     * @param name Name of the user
     *
     * @return true for anybody in a channel, but only for the two users in a
     *         direct conversation
     */
    private boolean isExpectedMember(GroupTarget target, String name) {
        return target.hasChannel() || name.equals(username)
                || name.equals(usernames.apply(target.getUserId()));
    }

    /**
     * Checks whether this client still wants a group
     *
     * @param target What the group is for
     *
     * @return false for a group that arrives after the user left the channel
     */
    private boolean isWanted(GroupTarget target) {
        boolean wanted = (target.hasChannel() ? joinedChannels.contains(target.getChannel())
                : usernames.apply(target.getUserId()) != null);
        if (!wanted) {
            logger.log(Level.INFO, "Ignoring group for unknown channel or user");
        }
        return wanted;
    }

    /**
     * Leaves the current group of a conversation, and gets ready for a new one
     *
     * @param target What the group is for
     *
     * @return The conversation, which still has its waiting messages
     */
    private Conversation replaceGroup(GroupTarget target) {
        Conversation conversation = conversations.computeIfAbsent(target, k -> new Conversation());
        if (conversation.groupId != null) {
            mls.leaveGroup(conversation.groupId.toByteArray());
        }
        conversation.groupId = null;
        conversation.requestId = null;
        conversation.blocked = false;
        conversation.failedGroupId = null;
        conversation.refused.clear();
        return conversation;
    }

    /**
     * Forgets a conversation, its group and its waiting messages
     *
     * @param target What the conversation is for
     */
    private void endConversation(GroupTarget target) {
        Conversation conversation = conversations.remove(target);
        if (conversation != null && conversation.groupId != null) {
            mls.leaveGroup(conversation.groupId.toByteArray());
        }
    }

    /**
     * Finds what a group is for
     *
     * @param groupId The id of the group
     *
     * @return The channel or user (null if this client is not in the group)
     */
    private GroupTarget findTarget(ByteString groupId) {
        GroupTarget target = null;
        for (Map.Entry<GroupTarget, Conversation> entry : conversations.entrySet()) {
            if (groupId.equals(entry.getValue().groupId)) {
                target = entry.getKey();
            }
        }
        return target;
    }

    private static GroupTarget channelTarget(String channel) {
        return GroupTarget.newBuilder().setChannel(channel).build();
    }

    private static GroupTarget userTarget(String userId) {
        return GroupTarget.newBuilder().setUserId(userId).build();
    }

    /**
     * Gives tests the members of a group
     *
     * @param destination Name of the channel or id of the user
     * @param isChannel True if the destination is a channel
     *
     * @return The names (null if there is no group)
     */
    synchronized Set<String> getMemberNames(String destination, boolean isChannel) {
        Conversation conversation = conversations.get(
                isChannel ? channelTarget(destination) : userTarget(destination));
        Set<String> names = null;
        if (conversation != null && conversation.groupId != null) {
            names = new HashSet<>();
            for (MlsMember member : mls.getMembers(conversation.groupId.toByteArray())) {
                names.add(member.username());
            }
        }
        return names;
    }
}
