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
package com.lttldrgn.portochat.common.protocol;

import com.google.protobuf.ByteString;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.proto.Portochat.ChannelJoin;
import com.lttldrgn.portochat.proto.Portochat.ChannelList;
import com.lttldrgn.portochat.proto.Portochat.ChannelPart;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.ErrorMessage;
import com.lttldrgn.portochat.proto.Portochat.GroupCommit;
import com.lttldrgn.portochat.proto.Portochat.GroupTarget;
import com.lttldrgn.portochat.proto.Portochat.Notification;
import com.lttldrgn.portochat.proto.Portochat.Ping;
import com.lttldrgn.portochat.proto.Portochat.Pong;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import com.lttldrgn.portochat.proto.Portochat.Request;
import com.lttldrgn.portochat.proto.Portochat.Response;
import com.lttldrgn.portochat.proto.Portochat.UserConnectionStatus;
import com.lttldrgn.portochat.proto.Portochat.UserData;
import com.lttldrgn.portochat.proto.Portochat.UserList;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Class to assist in making protobuf messages
 * @author Brandon
 */
public class ProtoUtil {
    /**
     * Create the message that starts a connection
     * @param protocolVersion Protocol version of the sender
     * @return PortoChatMessage
     */
    public static PortoChatMessage createHello(int protocolVersion) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getHelloBuilder().setProtocolVersion(protocolVersion);
        return appMessage.build();
    }

    /**
     * Create an IncompatibleVersion error
     * @param protocolVersion Protocol version of the server
     * @return PortoChatMessage
     */
    public static PortoChatMessage createIncompatibleVersionError(int protocolVersion) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getErrorMessageBuilder().setErrorType(ErrorMessage.ErrorType.IncompatibleVersion)
                .setAdditionalMessage(Integer.toString(protocolVersion));
        return appMessage.build();
    }

    public static PortoChatMessage createChannelListRequest() {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = Request.newBuilder();
        request.setRequestType(Request.RequestType.ChannelList);
        appMessage.setRequest(request);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelList(List<String> channels) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        ChannelList.Builder channelBuilder = ChannelList.newBuilder();
        channelBuilder.getChannelsBuilder().addAllValues(channels);
        appMessage.setChannelList(channelBuilder);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelUserListRequest(String channelName) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = Request.newBuilder();
        request.setRequestType(Request.RequestType.ChannelUserList);
        request.getStringRequestDataBuilder().setValue(channelName);
        appMessage.setRequest(request);
        return appMessage.build();
    }

    public static PortoChatMessage createUserListRequest() {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = Request.newBuilder();
        request.setRequestType(Request.RequestType.UserList);
        appMessage.setRequest(request);
        return appMessage.build();
    }

    public static PortoChatMessage createSetUserNameRequest(String username) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = Request.newBuilder();
        request.setRequestId(UUID.randomUUID().toString());
        request.setRequestType(Request.RequestType.SetUserName);
        request.getStringRequestDataBuilder().setValue(username);
        appMessage.setRequest(request);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelJoinRequest(String channel) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = Request.newBuilder();
        request.setRequestId(UUID.randomUUID().toString());
        request.setRequestType(Request.RequestType.ChannelJoin);
        request.getStringRequestDataBuilder().setValue(channel);
        appMessage.setRequest(request);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelJoinNotification(String channel, String userId) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Notification.Builder notification = Notification.newBuilder();
        ChannelJoin.Builder channelJoin = notification.getChannelJoinBuilder();
        channelJoin.setChannel(channel);
        channelJoin.setUserId(userId);
        appMessage.setNotification(notification);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelPartNotification(String channel, String userId) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Notification.Builder notification = Notification.newBuilder();
        ChannelPart.Builder channelPart = notification.getChannelPartBuilder();
        channelPart.setChannel(channel);
        channelPart.setUserId(userId);
        appMessage.setNotification(notification);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelAddedNotification(String channel) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Notification.Builder notification = appMessage.getNotificationBuilder();
        notification.getChannelAddedBuilder().setChannel(channel);
        return appMessage.build();
    }

    public static PortoChatMessage createChannelRemovedNotification(String channel) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Notification.Builder notification = appMessage.getNotificationBuilder();
        notification.getChannelRemovedBuilder().setChannel(channel);
        return appMessage.build();
    }

    public static PortoChatMessage createUserList(List<User> users, String channel) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        UserList.Builder userList = appMessage.getUserListBuilder();
        for (User user : users) {
            userList.addUsers(convertToUserData(user));
        }
        if (channel != null) {
            userList.setChannel(channel);
        }
        return appMessage.build();
    }

    private static UserData convertToUserData(User user) {
        UserData.Builder userData = UserData.newBuilder();
        // protobuf setters throw on null, and name is null until the user registers
        if (user.getId() != null) {
            userData.setId(user.getId());
        }
        if (user.getName() != null) {
            userData.setName(user.getName());
        }
        if (user.getHost() != null) {
            userData.setHost(user.getHost());
        }
        return userData.build();
    }

    public static User convertToUser(UserData userData) {
        User user = new User();
        user.setId(userData.getId());
        user.setName(userData.getName());
        user.setHost(userData.getHost());
        return user;
    }

    public static List<User> getUserList(UserList userList) {
        ArrayList<User> users = new ArrayList<>();
        for (UserData data : userList.getUsersList()) {
            User user = convertToUser(data);
            users.add(user);
        }
        return users;
    }

    public static PortoChatMessage createUserConnectionStatus(User user, boolean connected) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        UserConnectionStatus.Builder status = appMessage.getNotificationBuilder().getUserConnectionStatusBuilder();
        if (user != null) {
            status.setUser(convertToUserData(user));
        }
        status.setConnected(connected);
        return appMessage.build();
    }

    public static PortoChatMessage createPing(long timestamp) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Ping.Builder ping = appMessage.getPingBuilder();
        ping.setTimestamp(timestamp);
        return appMessage.build();
    }

    public static PortoChatMessage createPong(long timestamp) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Pong.Builder pong = appMessage.getPongBuilder();
        pong.setTimestamp(timestamp);
        return appMessage.build();
    }

    /**
     * Create a Chat message
     * @param senderId Id of the sender
     * @param destinationId ID of the destination (user or channel)
     * @param isChannel Set true if destined for a channel
     * @param message Message to send
     * @param action Set true if the message is an action
     * @return PortoChatMessage containing the chat message
     */
    public static PortoChatMessage createChatMessage(String senderId, String destinationId, boolean isChannel, String message, boolean action) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        ChatMessage.Builder chatMessage = appMessage.getChatMessageBuilder();
        if (senderId != null) {
            chatMessage.setSenderId(senderId);
        }
        chatMessage.setDestinationId(destinationId);
        chatMessage.setIsChannel(isChannel);
        chatMessage.setMessage(message);
        chatMessage.setIsAction(action);
        return appMessage.build();
    }

    public static PortoChatMessage createSetPublicKey(byte[] encodedKey) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = appMessage.getRequestBuilder();
        request.setRequestType(Request.RequestType.SetUserPublicKey);
        request.setByteData(ByteString.copyFrom(encodedKey));
        return appMessage.build();
    }

    public static PortoChatMessage createSetServerSharedKey(byte[] encodedKey) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Request.Builder request = appMessage.getRequestBuilder();
        request.setRequestId(UUID.randomUUID().toString());
        request.setRequestType(Request.RequestType.SetServerSharedKey);
        request.setByteData(ByteString.copyFrom(encodedKey));
        return appMessage.build();
    }

    public static PortoChatMessage createServerKeyAccepted(String requestId) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        Response.Builder response = appMessage.getResponseBuilder();
        if (requestId != null && !requestId.isEmpty()) {
            response.setRequestId(requestId);
        }
        response.setResponseType(Response.ResponseType.ServerKeyAccepted);
        return appMessage.build();
    }

    /**
     * Creates a user does not exist message
     * @param user Object representing the destination user of a message that does not exist
     * @return PortoChatMessage with a UserDoesNotExist notification
     */
    public static PortoChatMessage createUserDoesNotExist(User user) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getNotificationBuilder().getUserDoesNotExistBuilder().setUser(convertToUserData(user));
        return appMessage.build();
    }

    /**
     * Create a UserNameSet notification
     * @param name Name that was set
     * @param id Id of the user the name was set for
     * @return PortoChatMessage
     */
    public static PortoChatMessage createUserNameSetNotification(String name, String id) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getNotificationBuilder().getUserNameSetBuilder().setName(name).setId(id);
        return appMessage.build();
    }

    /**
     * Create a UserNameInUse error
     * @param name User name in use
     * @return PortoChatMessage
     */
    public static PortoChatMessage createUserNameInUseError(String name) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getErrorMessageBuilder().setErrorType(ErrorMessage.ErrorType.UserNameInUse).setAdditionalMessage(name);
        return appMessage.build();
    }

    /**
     * Create a ChannelDoesNotExist error message
     * @param channelId Channel ID that message was addressed to
     * @return PortoChatMessage
     */
    public static PortoChatMessage createChannelDoesNotExistError(String channelId) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getErrorMessageBuilder().setErrorType(ErrorMessage.ErrorType.ChannelDoesNotExist).setAdditionalMessage(channelId);
        return appMessage.build();
    }

    /**
     * Create a message with single use key packages for adding this client to groups
     * @param keyPackages Encoded key packages
     * @return PortoChatMessage
     */
    public static PortoChatMessage createKeyPackageUpload(List<ByteString> keyPackages) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getKeyPackageUploadBuilder().addAllKeyPackages(keyPackages);
        return appMessage.build();
    }

    /**
     * Create a request for more key packages
     * @param count How many are needed
     * @return PortoChatMessage
     */
    public static PortoChatMessage createKeyPackageRequest(int count) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getKeyPackageRequestBuilder().setCount(count);
        return appMessage.build();
    }

    /**
     * Create a request to start an encrypted conversation
     * @param userId Id of the other user
     * @return PortoChatMessage
     */
    public static PortoChatMessage createOpenDirectGroup(String userId) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getOpenDirectGroupBuilder().setUserId(userId);
        return appMessage.build();
    }

    /**
     * Create a request to be removed from a group and added again
     * @param groupId Id of the group
     * @return PortoChatMessage
     */
    public static PortoChatMessage createRejoinGroup(ByteString groupId) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getRejoinGroupBuilder().setGroupId(groupId);
        return appMessage.build();
    }

    /**
     * Create an order to start a group
     * @param groupId Id of the group
     * @param target What the group is used for
     * @return PortoChatMessage
     */
    public static PortoChatMessage createCreateGroup(ByteString groupId, GroupTarget target) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getCreateGroupBuilder().setGroupId(groupId).setTarget(target);
        return appMessage.build();
    }

    /**
     * Create a request to add a user to a group
     * @param groupId Id of the group
     * @param requestId Id to repeat in the commit
     * @param userName Name of the user to add
     * @param keyPackage Key package of the user to add
     * @return PortoChatMessage
     */
    public static PortoChatMessage createMemberAddRequest(ByteString groupId, long requestId,
            String userName, ByteString keyPackage) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getMembershipRequestBuilder().setGroupId(groupId).setRequestId(requestId)
                .getAddBuilder().setUserName(userName).setKeyPackage(keyPackage);
        return appMessage.build();
    }

    /**
     * Create a request to remove a user from a group
     * @param groupId Id of the group
     * @param requestId Id to repeat in the commit
     * @param userName Name the user was added with
     * @return PortoChatMessage
     */
    public static PortoChatMessage createMemberRemoveRequest(ByteString groupId, long requestId,
            String userName) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getMembershipRequestBuilder().setGroupId(groupId).setRequestId(requestId)
                .getRemoveBuilder().setUserName(userName);
        return appMessage.build();
    }

    /**
     * Create the answer to a membership request
     * @param groupId Id of the group
     * @param requestId Id of the membership request
     * @param epoch Epoch the commit was made in
     * @param commit The commit
     * @param welcome Welcome for the added user, null if nobody was added
     * @return PortoChatMessage
     */
    public static PortoChatMessage createGroupCommit(ByteString groupId, long requestId, long epoch,
            ByteString commit, ByteString welcome) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        GroupCommit.Builder groupCommit = appMessage.getGroupCommitBuilder();
        groupCommit.setGroupId(groupId).setRequestId(requestId).setEpoch(epoch).setCommit(commit);
        if (welcome != null) {
            groupCommit.setWelcome(welcome);
        }
        return appMessage.build();
    }

    /**
     * Create the message that passes a commit on to the other members
     * @param groupId Id of the group
     * @param epoch Epoch the commit was made in
     * @param commit The commit
     * @return PortoChatMessage
     */
    public static PortoChatMessage createGroupCommitNotification(ByteString groupId, long epoch,
            ByteString commit) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getGroupCommitBuilder().setGroupId(groupId).setEpoch(epoch).setCommit(commit);
        return appMessage.build();
    }

    /**
     * Create the message that tells a client if its commit was accepted
     * @param commit The commit this is about
     * @param accepted True if the commit takes effect
     * @return PortoChatMessage
     */
    public static PortoChatMessage createCommitResult(GroupCommit commit, boolean accepted) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getCommitResultBuilder().setGroupId(commit.getGroupId())
                .setRequestId(commit.getRequestId()).setEpoch(commit.getEpoch())
                .setAccepted(accepted);
        return appMessage.build();
    }

    /**
     * Create the message for a user that was added to a group
     * @param groupId Id of the group
     * @param target What the group is used for
     * @param welcome The welcome made by the member that added the user
     * @return PortoChatMessage
     */
    public static PortoChatMessage createGroupWelcome(ByteString groupId, GroupTarget target,
            ByteString welcome) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getGroupWelcomeBuilder().setGroupId(groupId).setTarget(target).setWelcome(welcome);
        return appMessage.build();
    }

    /**
     * Create an encrypted chat message
     * @param senderId Id of the sender
     * @param destinationId Id of the destination (user or channel)
     * @param isChannel Set true if destined for a channel
     * @param groupId Id of the group the message is encrypted for
     * @param encryptedContent The encrypted ChatContent
     * @return PortoChatMessage
     */
    public static PortoChatMessage createEncryptedChatMessage(String senderId, String destinationId,
            boolean isChannel, ByteString groupId, ByteString encryptedContent) {
        PortoChatMessage.Builder appMessage = PortoChatMessage.newBuilder();
        appMessage.getChatMessageBuilder().setSenderId(senderId).setDestinationId(destinationId)
                .setIsChannel(isChannel).setGroupId(groupId).setEncryptedContent(encryptedContent);
        return appMessage.build();
    }
}
