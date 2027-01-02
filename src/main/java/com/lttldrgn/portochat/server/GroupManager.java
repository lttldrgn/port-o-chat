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

import com.google.protobuf.ByteString;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.GroupCommit;
import com.lttldrgn.portochat.proto.Portochat.GroupTarget;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps the end-to-end encrypted groups in line with who is in each channel or
 * direct conversation. The server can't change a group itself, so it asks a
 * member to do it, one change at a time. It only passes on the encrypted data
 * and can't read any of it.
 *
 * Every client's thread and the timer call in here. All access is guarded by one
 * lock, including queueing the outgoing messages, so that every member gets
 * commits and chat messages in the same order. Don't use synchronized for this:
 * before Java 24, a virtual thread that blocks inside it (on logging, for
 * example) keeps its carrier thread, which can deadlock the whole server.
 */
public class GroupManager {

    /** Runs a task after a delay */
    @FunctionalInterface
    public interface Scheduler {
        /**
         * Runs a task later on another thread
         *
         * @param task The task to run
         * @param delayMillis How long to wait in milliseconds
         */
        void schedule(Runnable task, long delayMillis);
    }

    /** How long a member gets to make a commit before another one is asked */
    static final long COMMIT_TIMEOUT_MILLIS = 5000;
    /** When to try again to add a user that no member would add */
    static final long RETRY_ADD_MILLIS = 60000;
    /** Number of key packages to ask a client for */
    static final int KEY_PACKAGE_TARGET = 10;
    /** Ask for more key packages when fewer than this are left */
    static final int KEY_PACKAGE_MINIMUM = 3;
    private static final int MAX_KEY_PACKAGES = 100;
    private static final int MAX_KEY_PACKAGE_LENGTH = 4096;

    private static final Logger logger = Logger.getLogger(GroupManager.class.getName());

    /** Guards everything in this class */
    private final ReentrantLock lock = new ReentrantLock();
    private final BiConsumer<User, PortoChatMessage> sender;
    private final Scheduler scheduler;
    private final Map<String, EncryptedGroup> channelGroups = new HashMap<>();
    /** Direct conversations by the two users in them */
    private final Map<Set<User>, EncryptedGroup> directGroups = new HashMap<>();
    /** Only has users that uploaded key packages, so only those take part in groups */
    private final Map<User, KeyPackages> keyPackages = new HashMap<>();
    private long nextRequestId = 1;

    /**
     * Creates a manager without any groups
     *
     * @param sender Queues a message for a user. Must not block.
     * @param scheduler Runs the timeouts
     */
    public GroupManager(BiConsumer<User, PortoChatMessage> sender, Scheduler scheduler) {
        this.sender = sender;
        this.scheduler = scheduler;
    }

    /**
     * The key packages of a user, each of which can add the user to one group
     */
    private static class KeyPackages {
        private final Deque<ByteString> unused = new ArrayDeque<>();
        private boolean requested = false;
    }

    /** A user that is in the MLS group */
    private static class Member {
        private final String name; // the name the user was added with
        private boolean lost = false; // the client no longer has the group's keys

        /**
         * Creates a member that can use the group
         *
         * @param name The name the user was added with
         */
        Member(String name) {
            this.name = name;
        }
    }

    /** A membership change a member was asked to make */
    private static class Change {
        private long requestId;
        private final User subject;
        private final String subjectName;
        private final ByteString keyPackage; // null to remove the subject
        private User committer = null;
        private final Set<User> failedCommitters = new HashSet<>();

        /**
         * Creates a change that no member was asked to make yet
         *
         * @param subject The user to add or remove
         * @param subjectName The name to add or remove the user with
         * @param keyPackage The key package for adding the user, null to remove the
         *         user
         */
        Change(User subject, String subjectName, ByteString keyPackage) {
            this.subject = subject;
            this.subjectName = subjectName;
            this.keyPackage = keyPackage;
        }

        /**
         * Tells the two kinds of changes apart
         *
         * @return true to add the subject, false to remove it
         */
        boolean isAdd() {
            return keyPackage != null;
        }
    }

    /**
     * A group of a channel or a direct conversation
     */
    private static class EncryptedGroup {
        private final String channel; // null for a direct conversation
        /** The users that should be in the group */
        private final Set<User> users = new LinkedHashSet<>();
        /** The users that are in the group, longest member first */
        private final Map<User, Member> members = new LinkedHashMap<>();
        /** Users that no member would add */
        private final Set<User> blocked = new HashSet<>();
        private ByteString id = null; // null while there is nobody to create it
        private long epoch = 0;
        private Change change = null;

        /**
         * Creates a group without users
         *
         * @param channel Name of the channel, null for a direct conversation
         */
        EncryptedGroup(String channel) {
            this.channel = channel;
        }

        /**
         * Checks whether a member belongs in the group and can still use it
         *
         * @param user The user to check
         *
         * @return true if the member can change the group and send messages
         */
        boolean isActive(User user) {
            Member member = members.get(user);
            return member != null && !member.lost && users.contains(user)
                    && member.name.equals(currentName(user));
        }

        /**
         * Finds the name a user has now
         *
         * @param user The user, maybe with an older name
         *
         * @return The name (null if the user shouldn't be in the group)
         */
        private String currentName(User user) {
            // The user may have been passed in as a copy with an older name
            String name = null;
            for (User current : users) {
                if (current.equals(user)) {
                    name = current.getName();
                }
            }
            return name;
        }

        /**
         * Describes what the group is for, as one of its users sees it
         *
         * @param receiver The user that gets the description
         *
         * @return The channel, or the other user of a direct conversation
         */
        GroupTarget targetFor(User receiver) {
            GroupTarget.Builder target = GroupTarget.newBuilder();
            if (channel != null) {
                target.setChannel(channel);
            } else {
                target.setUserId(otherUser(receiver).getId());
            }
            return target.build();
        }

        /**
         * Finds the other user of a direct conversation
         *
         * @param user One of the users
         *
         * @return The other user, or the same one if there is no other
         */
        User otherUser(User user) {
            User other = user;
            for (User candidate : users) {
                if (!candidate.equals(user)) {
                    other = candidate;
                }
            }
            return other;
        }
    }

    /**
     * Stores key packages for adding the user to groups
     *
     * @param user The user that uploaded them
     * @param uploaded The key packages
     */
    public void addKeyPackages(User user, List<ByteString> uploaded) {
        lock.lock();
        try {
            if (user.getName() == null) {
                logger.log(Level.WARNING, "Ignoring key packages from unregistered user {0}", user);
                return;
            }
            KeyPackages stored = keyPackages.computeIfAbsent(user, k -> new KeyPackages());
            stored.requested = false;
            for (ByteString keyPackage : uploaded) {
                if (stored.unused.size() < MAX_KEY_PACKAGES && !keyPackage.isEmpty()
                        && keyPackage.size() <= MAX_KEY_PACKAGE_LENGTH) {
                    stored.unused.add(keyPackage);
                } else {
                    logger.log(Level.WARNING, "Ignoring key package from {0}", user);
                }
            }
            for (EncryptedGroup group : groupsOf(user)) {
                group.blocked.remove(user);
                update(group);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Call after a user joined a channel
     *
     * @param channel Name of the channel
     * @param user The user that joined
     */
    public void channelJoined(String channel, User user) {
        lock.lock();
        try {
            EncryptedGroup group = channelGroups.computeIfAbsent(channel, EncryptedGroup::new);
            group.users.add(user);
            update(group);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Call after a user left a channel
     *
     * @param channel Name of the channel
     * @param user The user that left
     */
    public void channelParted(String channel, User user) {
        lock.lock();
        try {
            EncryptedGroup group = channelGroups.get(channel);
            if (group != null) {
                removeUser(group, user);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Starts an encrypted conversation between two users, unless there is one
     *
     * @param user The user that starts the conversation
     * @param other The user to talk to
     */
    public void openDirectGroup(User user, User other) {
        lock.lock();
        try {
            if (user.equals(other)) {
                logger.log(Level.INFO, "{0} tried to start a conversation with itself", user);
                return;
            }
            Set<User> pair = Set.of(user, other);
            if (!directGroups.containsKey(pair)) {
                EncryptedGroup group = new EncryptedGroup(null);
                group.users.add(user);
                group.users.add(other);
                directGroups.put(pair, group);
                update(group);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Call after a user changed its name. Members are identified by name, so
     * the user is added again under the new one.
     *
     * @param user The user, with the new name
     */
    public void userRenamed(User user) {
        lock.lock();
        try {
            // They were made for the old name
            keyPackages.remove(user);
            for (EncryptedGroup group : groupsOf(user)) {
                Member member = group.members.get(user);
                if (member != null) {
                    member.lost = true;
                }
                update(group);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Call after a user disconnected
     *
     * @param user The user that disconnected
     */
    public void userDisconnected(User user) {
        lock.lock();
        try {
            keyPackages.remove(user);
            for (EncryptedGroup group : groupsOf(user)) {
                if (group.channel == null) {
                    directGroups.remove(Set.copyOf(group.users));
                    group.users.clear();
                    group.change = null;
                } else {
                    removeUser(group, user);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Handles a client that can't follow a group any more
     *
     * @param user The user of the client
     * @param groupId The id of the group
     */
    public void rejoin(User user, ByteString groupId) {
        lock.lock();
        try {
            EncryptedGroup group = findGroup(groupId);
            Member member = (group != null ? group.members.get(user) : null);
            if (member != null) {
                member.lost = true;
                group.blocked.remove(user);
                update(group);
            } else {
                logger.log(Level.INFO, "{0} tried to rejoin a group it is not in", user);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Handles the commit a member made for a membership request. The first
     * commit that answers the current request is accepted, any other isn't.
     *
     * @param user The member that made the commit
     * @param commit The commit, with a welcome if it adds a user
     */
    public void handleCommit(User user, GroupCommit commit) {
        lock.lock();
        try {
            EncryptedGroup group = findGroup(commit.getGroupId());
            Change change = (group != null ? group.change : null);
            boolean accepted = change != null && change.requestId == commit.getRequestId()
                    && user.equals(change.committer) && commit.getEpoch() == group.epoch
                    && !commit.getCommit().isEmpty()
                    && change.isAdd() != commit.getWelcome().isEmpty();
            sender.accept(user, ProtoUtil.createCommitResult(commit, accepted));
            if (accepted) {
                applyChange(group, commit);
            } else {
                logger.log(Level.INFO, "Rejected commit from {0}", user);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Passes an encrypted message on to the other members of its group
     *
     * @param user The user that sent the message
     * @param message The message, of which only the group and the content are used
     *
     * @return false if the user isn't in the group
     */
    public boolean relayChat(User user, ChatMessage message) {
        lock.lock();
        try {
            EncryptedGroup group = findGroup(message.getGroupId());
            boolean allowed = group != null && group.isActive(user);
            if (allowed) {
                // Fill in the rest ourselves rather than trusting the client
                boolean isChannel = group.channel != null;
                String destination = (isChannel ? group.channel : group.otherUser(user).getId());
                sendToOthers(group, user, ProtoUtil.createEncryptedChatMessage(user.getId(),
                        destination, isChannel, group.id, message.getEncryptedContent()));
            }
            return allowed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Applies an accepted commit, and passes it on to the other members
     *
     * @param group The group to change
     * @param commit The commit that was accepted
     */
    private void applyChange(EncryptedGroup group, GroupCommit commit) {
        Change change = group.change;
        group.change = null;
        if (!change.isAdd()) {
            // It must not get the commit, or anything after it
            group.members.remove(change.subject);
        }
        sendToOthers(group, change.committer, ProtoUtil.createGroupCommitNotification(
                group.id, group.epoch, commit.getCommit()));
        if (change.isAdd()) {
            group.members.put(change.subject, new Member(change.subjectName));
            sender.accept(change.subject, ProtoUtil.createGroupWelcome(group.id,
                    group.targetFor(change.subject), commit.getWelcome()));
        }
        group.epoch++;
        // There may now be a member that is willing to add them
        group.blocked.clear();
        update(group);
    }

    /**
     * Takes a user out of a channel group
     *
     * @param group The group of the channel
     * @param user The user that left
     */
    private void removeUser(EncryptedGroup group, User user) {
        group.users.remove(user);
        group.blocked.remove(user);
        Member member = group.members.get(user);
        if (member != null) {
            // If the user comes back it needs to be added again, even if
            // nobody has removed it by then
            member.lost = true;
        }
        update(group);
    }

    /**
     * Starts the next step that brings the members of the group in line with
     * the users that should be in it. Call this after every change to either.
     *
     * @param group The group to update
     */
    private void update(EncryptedGroup group) {
        if (group.users.isEmpty()) {
            group.change = null;
            channelGroups.remove(group.channel, group);
        } else {
            checkCurrentChange(group);
            if (group.change == null) {
                if (group.members.keySet().stream().noneMatch(group::isActive)) {
                    createGroup(group, Set.of());
                }
                if (group.id != null) {
                    startNextChange(group);
                }
            }
        }
    }

    /**
     * Drops the current change if it is no longer wanted, or asks another
     * member if the one that was asked can't do it any more
     *
     * @param group The group to check
     */
    private void checkCurrentChange(EncryptedGroup group) {
        Change change = group.change;
        if (change != null) {
            if (change.isAdd() && !change.subjectName.equals(group.currentName(change.subject))) {
                group.change = null;
            } else if (!group.isActive(change.committer)) {
                askNextCommitter(group);
            }
        }
    }

    /**
     * Starts over with a new group that only has its creator in it
     *
     * @param group The group to start over
     * @param avoid Users that should only create it if nobody else can
     */
    private void createGroup(EncryptedGroup group, Set<User> avoid) {
        group.id = null;
        group.epoch = 0;
        group.change = null;
        group.members.clear();
        group.blocked.clear();

        User creator = null;
        for (User user : group.users) {
            if (keyPackages.containsKey(user)
                    && (creator == null || avoid.contains(creator) && !avoid.contains(user))) {
                creator = user;
            }
        }
        if (creator != null) {
            // Random, so it can't be confused with an earlier group
            group.id = ByteString.copyFromUtf8(UUID.randomUUID().toString());
            group.members.put(creator, new Member(creator.getName()));
            sender.accept(creator, ProtoUtil.createCreateGroup(group.id, group.targetFor(creator)));
        }
    }

    /**
     * Starts the next change that is needed, if there is one
     *
     * @param group The group, without a change in progress
     */
    private void startNextChange(EncryptedGroup group) {
        // Remove users first, so they can't read any more messages
        for (Map.Entry<User, Member> entry : group.members.entrySet()) {
            if (group.change == null && !group.isActive(entry.getKey())) {
                group.change = new Change(entry.getKey(), entry.getValue().name, null);
            }
        }
        for (User user : group.users) {
            if (group.change == null && !group.members.containsKey(user)
                    && !group.blocked.contains(user)) {
                ByteString keyPackage = takeKeyPackage(user);
                if (keyPackage != null) {
                    group.change = new Change(user, user.getName(), keyPackage);
                }
            }
        }
        if (group.change != null) {
            askNextCommitter(group);
        }
    }

    /**
     * Asks a member that hasn't failed yet to make the current change
     *
     * @param group The group, with a change in progress
     */
    private void askNextCommitter(EncryptedGroup group) {
        Change change = group.change;
        change.committer = null;
        for (User user : group.members.keySet()) {
            if (change.committer == null && group.isActive(user)
                    && !change.failedCommitters.contains(user)) {
                change.committer = user;
            }
        }

        if (change.committer != null) {
            change.requestId = nextRequestId++;
            long requestId = change.requestId;
            sender.accept(change.committer, change.isAdd()
                    ? ProtoUtil.createMemberAddRequest(group.id, requestId, change.subjectName, change.keyPackage)
                    : ProtoUtil.createMemberRemoveRequest(group.id, requestId, change.subjectName));
            scheduler.schedule(() -> commitTimedOut(group, requestId), COMMIT_TIMEOUT_MILLIS);
        } else if (change.isAdd()) {
            logger.log(Level.WARNING, "No member could add {0}", change.subject);
            group.change = null;
            block(group, change.subject);
            update(group);
        } else {
            // The user must not stay in the group, so continue without it in a new one
            logger.log(Level.WARNING, "No member could remove {0}, replacing the group",
                    change.subject);
            createGroup(group, change.failedCommitters);
            update(group);
        }
    }

    /**
     * Stops trying to add a user for a while
     *
     * @param group The group
     * @param user The user that no member would add
     */
    private void block(EncryptedGroup group, User user) {
        group.blocked.add(user);
        scheduler.schedule(() -> retryAdd(group, user), RETRY_ADD_MILLIS);
    }

    /**
     * Tries again to add a user that no member would add
     *
     * @param group The group
     * @param user The user to add
     */
    private void retryAdd(EncryptedGroup group, User user) {
        lock.lock();
        try {
            if (group.blocked.remove(user)) {
                update(group);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Asks another member if a change wasn't made in time
     *
     * @param group The group
     * @param requestId The request that should have been answered by now
     */
    private void commitTimedOut(EncryptedGroup group, long requestId) {
        lock.lock();
        try {
            Change change = group.change;
            if (change != null && change.requestId == requestId) {
                logger.log(Level.WARNING, "{0} did not commit in time", change.committer);
                change.failedCommitters.add(change.committer);
                askNextCommitter(group);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes a key package that was not used yet, and asks the client for more if
     * there are only a few left
     *
     * @param user The user to add to a group
     *
     * @return A key package of the user (null if there is none)
     */
    private ByteString takeKeyPackage(User user) {
        ByteString keyPackage = null;
        KeyPackages stored = keyPackages.get(user);
        if (stored != null) {
            keyPackage = stored.unused.poll();
            if (stored.unused.size() < KEY_PACKAGE_MINIMUM && !stored.requested) {
                stored.requested = true;
                sender.accept(user, ProtoUtil.createKeyPackageRequest(
                        KEY_PACKAGE_TARGET - stored.unused.size()));
            }
        }
        return keyPackage;
    }

    /**
     * Sends a message to all active members except one
     *
     * @param group The group
     * @param user The member to leave out
     * @param message The message to send
     */
    private void sendToOthers(EncryptedGroup group, User user, PortoChatMessage message) {
        for (User member : group.members.keySet()) {
            if (!member.equals(user) && group.isActive(member)) {
                sender.accept(member, message);
            }
        }
    }

    /**
     * Finds the groups a user should be in
     *
     * @param user The user
     *
     * @return A new list, so the groups can be changed while going through it
     */
    private List<EncryptedGroup> groupsOf(User user) {
        List<EncryptedGroup> groups = new ArrayList<>(channelGroups.values());
        groups.addAll(directGroups.values());
        groups.removeIf(group -> !group.users.contains(user));
        return groups;
    }

    /**
     * Finds a group by its id
     *
     * @param groupId The id of the group
     *
     * @return The group (null if there is none, or it was replaced)
     */
    private EncryptedGroup findGroup(ByteString groupId) {
        EncryptedGroup found = null;
        for (EncryptedGroup group : channelGroups.values()) {
            if (Objects.equals(group.id, groupId)) {
                found = group;
            }
        }
        for (EncryptedGroup group : directGroups.values()) {
            if (Objects.equals(group.id, groupId)) {
                found = group;
            }
        }
        return found;
    }
}
