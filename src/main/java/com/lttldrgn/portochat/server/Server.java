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

import java.io.IOException;
import java.net.Socket;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKey;
import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.Util;
import com.lttldrgn.portochat.common.encryption.EncryptionManager;
import com.lttldrgn.portochat.common.protocol.DefaultData;
import com.lttldrgn.portochat.common.network.event.NetEvent;
import com.lttldrgn.portochat.common.network.event.NetListener;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat;
import com.lttldrgn.portochat.proto.Portochat.ChannelPart;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.Notification;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import com.lttldrgn.portochat.proto.Portochat.Request;
import com.lttldrgn.portochat.proto.Portochat.Response;
import com.lttldrgn.portochat.proto.Portochat.UserConnectionStatus;
import com.lttldrgn.portochat.server.network.ServerConnectionHandler;

/**
 * This class handles the server connection, and populating the user/channel
 * databases with the incoming messages.
 * 
 * @author Mike
 */
public class Server {

    private static final Logger logger = Logger.getLogger(Server.class.getName());
    private final EncryptionManager encryptionManager;
    private final UserDatabase userDatabase;
    private final ChannelDatabase channelDatabase;
    private ServerConnectionHandler connection;
    private final Timer timer;
    private final TimerTask task;
    private final GroupManager groupManager;
    private static final int CLIENT_POLL_INTERVAL_MILLIS = 60000;
    
    /**
     * Public constructor
     */
    public Server() {
        encryptionManager = EncryptionManager.getInstance();
        userDatabase = UserDatabase.getInstance();
        channelDatabase = ChannelDatabase.getInstance();
        timer = new Timer();
        groupManager = new GroupManager(this::sendToUser, this::schedule);
        task = new TimerTask() {
            @Override
            public void run() {
                try {
                    pingAllClients();
                    removeStaleClients(System.currentTimeMillis());
                } catch (Exception e) {
                    // keep the timer alive, but don't hide the failure
                    logger.log(Level.SEVERE, "Error pinging clients", e);
                }
            }
        };
        timer.schedule(task, 5000, CLIENT_POLL_INTERVAL_MILLIS);
    }

    private void sendToUser(User user, PortoChatMessage message) {
        // The socket is null if the user just disconnected
        Socket socket = userDatabase.getSocketForUser(user);
        if (socket != null) {
            connection.writeData(socket, new ProtoMessage(message));
        }
    }

    private void schedule(Runnable action, long delayMillis) {
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    action.run();
                } catch (Exception e) {
                    // keep the timer alive, but don't hide the failure
                    logger.log(Level.SEVERE, "Error running scheduled action", e);
                }
            }
        }, delayMillis);
    }

    /**
     * Binds to a port to listen on
     * 
     * @param port the port number
     * 
     * @return true if successful
     */
    public boolean bind(int port) {

        boolean success;

        try {
            connection = new ServerConnectionHandler("Server");
            success = connection.bind(port);

            if (success) {
                connection.addListener(new ServerHandler());
                logger.log(Level.INFO, "Server bound to port: {0}", port);
            } else {
                logger.log(Level.SEVERE, "Server unable to bind to port: {0}", port);
            }
        } catch (IOException ex) {
            logger.log(Level.SEVERE, "Couldn't listen on port: " + port, ex);
            success = false;
        }

        return success;
    }

    /**
     * Shuts the server down
     */
    public void shutdown() {
        
        ArrayList<Socket> userSocketList =
                (ArrayList<Socket>) userDatabase.getSocketList();
        for (Socket socket : userSocketList) {
            try {
                socket.close();
            } catch (IOException ex) {
                logger.log(Level.SEVERE, null, ex);
            }
        }
        connection.disconnect();
    }

    /**
     * This class handles incoming messages to the server
     */
    private class ServerHandler implements NetListener {

        /**
         * This method handles the incoming events
         */
        @Override
        public void incomingMessage(NetEvent event) {
            Socket socket = (Socket) event.getSource();
            DefaultData defaultData = event.getData();

            User user = userDatabase.getUserOfSocket(socket);

            if (defaultData instanceof ProtoMessage protoMessage) {
                if (!event.isLocal() && !checkVersion(protoMessage, user, socket)) {
                    return;
                }
                handleProtoMessage(protoMessage, user, socket, event.isLocal());
            } else {
                logger.log(Level.WARNING, "Unhandled message: {0}", defaultData);
            }
        }
    }

    /**
     * Makes sure a client's first message is a Hello with our protocol version.
     * Otherwise the client is told and disconnected.
     *
     * @return true if the message should be handled
     */
    private boolean checkVersion(ProtoMessage protoMessage, User user, Socket socket) {
        if (user != null && user.getVersionCheck() == User.VersionCheck.WAITING) {
            // The version is 0 if this isn't a Hello, which means the client
            // is from before there was a version check
            int version = protoMessage.getMessage().getHello().getProtocolVersion();
            if (version == Settings.PROTOCOL_VERSION) {
                user.setVersionCheck(User.VersionCheck.ACCEPTED);
            } else {
                user.setVersionCheck(User.VersionCheck.REJECTED);
                logger.log(Level.WARNING, "Rejecting {0} with protocol version {1}",
                        new Object[]{user, version});
                connection.writeLastData(socket, new ProtoMessage(
                        ProtoUtil.createIncompatibleVersionError(Settings.PROTOCOL_VERSION)));
            }
        }
        return user != null && user.getVersionCheck() == User.VersionCheck.ACCEPTED;
    }

    private void handleProtoMessage(ProtoMessage protoMessage, User user, Socket socket, boolean local) {
        switch (protoMessage.getMessage().getApplicationMessageCase()) {
            case HELLO:
                connection.writeData(socket, new ProtoMessage(
                        ProtoUtil.createHello(Settings.PROTOCOL_VERSION)));
                break;
            case NOTIFICATION:
                Notification notification = protoMessage.getMessage().getNotification();
                if (notification != null) {
                    handleNotification(user, notification, local);
                }
                break;
            case REQUEST:
                Request request = protoMessage.getMessage().getRequest();
                if (request != null) {
                    handleRequest(user, request, socket);
                }
                break;
            case RESPONSE:
                Response response = protoMessage.getMessage().getResponse();
                if (response != null) {
                    handleResponse(response, socket);
                }
                break;
            case PING:
                // Send a pong
                long time = protoMessage.getMessage().getPing().getTimestamp();
                ProtoMessage pongMessage = new ProtoMessage(ProtoUtil.createPong(time));
                connection.writeData(socket, pongMessage);
                break;
            case PONG:
                logger.log(Level.INFO, "Updating {0} last seen", user);
                user.setLastSeen(System.currentTimeMillis());
                break;
            case CHATMESSAGE:
                handleChatMessage(protoMessage.getMessage().getChatMessage(), socket, user);
                break;
            case KEYPACKAGEUPLOAD:
                groupManager.addKeyPackages(user,
                        protoMessage.getMessage().getKeyPackageUpload().getKeyPackagesList());
                break;
            case OPENDIRECTGROUP:
                handleOpenDirectGroup(user, protoMessage.getMessage().getOpenDirectGroup().getUserId(), socket);
                break;
            case GROUPCOMMIT:
                groupManager.handleCommit(user, protoMessage.getMessage().getGroupCommit());
                break;
            case REJOINGROUP:
                groupManager.rejoin(user, protoMessage.getMessage().getRejoinGroup().getGroupId());
                break;
            default:
                logger.log(Level.INFO, "Message type not supported: {0}", protoMessage.getMessage().getApplicationMessageCase());
        }
    }
    private void handleRequest(User user, Request request, Socket socket) {
        switch (request.getRequestType()) {
            case ChannelJoin:
                handleChannelJoinRequest(user, request);
                break;
            case ChannelList:
            {
                PortoChatMessage channelList = ProtoUtil.createChannelList(channelDatabase.getListOfChannels());
                ProtoMessage protoMessage = new ProtoMessage(channelList);
                connection.writeData(socket, protoMessage);
            }
                break;
            case ChannelUserList:
            {
                String channel = request.getStringRequestData().getValue();
                PortoChatMessage channelUserList = ProtoUtil.createUserList(channelDatabase.getUsersInChannel(channel), channel);
                ProtoMessage protoMessage = new ProtoMessage(channelUserList);
                connection.writeData(socket, protoMessage);
            }
                break;
            case SetUserName:
                handleSetUserNameRequest(user, request.getStringRequestData().getValue(), socket);
                break;
            case SetUserPublicKey:
                handleSetUserPublicKey(user, request, socket);
                break;
            case UserList:
            {
                PortoChatMessage userList = ProtoUtil.createUserList(userDatabase.getUserList(), null);
                ProtoMessage protoMessage = new ProtoMessage(userList);
                connection.writeData(socket, protoMessage);
            }
                break;
            default:
                logger.log(Level.INFO, "Unhandled request type: {0}", request.getRequestType());
                break;
        }
    }

    private void handleResponse(Response response, Socket socket) {
        if (response.getResponseType().equals(Response.ResponseType.ServerKeyAccepted)) {
            userDatabase.setSocketIsEncrypted(socket, true);
        }
    }
    private void handleSetUserNameRequest(User user, String newName, Socket socket) {
        // Set user info
        String oldUserName = user.getName();
        boolean rename = (oldUserName != null);
        boolean success;

        if (!rename) {
            // First time setting a name
            success = userDatabase.addUser(newName, socket);
        } else {
            // Rename
            success = userDatabase.renameUser(user, newName);

            // Log
            logger.log(Level.INFO, "Renamed of {0} to {1} was {2}",
                    new Object[]{oldUserName, newName,
                        success ? "successful!" : "unsuccessful!"});
            if (success) {
                groupManager.userRenamed(user);
            }
        }

        if (success) {
            user.setLastSeen(System.currentTimeMillis());
            if (!rename) {
                // Notify other users of connection
                ProtoMessage userConnection = new ProtoMessage(ProtoUtil.createUserConnectionStatus(user, true));

                ArrayList<Socket> userSocketList
                        = (ArrayList<Socket>) userDatabase.getSocketList();
                sendToAllSockets(userSocketList, userConnection);
            }
            ProtoMessage usernameSet = new ProtoMessage(ProtoUtil.createUserNameSetNotification(newName, user.getId()));
            connection.writeData(socket, usernameSet);
        } else {
            ProtoMessage usernameInUse = new ProtoMessage(ProtoUtil.createUserNameInUseError(newName));
            connection.writeData(socket, usernameInUse);
        }
    }

    private void handleSetUserPublicKey(User user, Request request, Socket socket) {

        PublicKey clientPublicKey = encryptionManager.getClientPublicKey(request.getByteData().toByteArray());
        if (clientPublicKey == null) {
            logger.log(Level.WARNING, "Ignoring invalid public key from {0}", user);
            return;
        }
        SecretKey secretKey = encryptionManager.generateServerSecretKey();
        if (logger.isLoggable(Level.FINEST)) {
            logger.log(Level.FINEST, "public: {0}",
                    Util.byteArrayToHexString(clientPublicKey.getEncoded()));
        }

        // Encode the private key using the client's public key
        byte[] encodedEncryptedSecretKey
                = encryptionManager.encryptSecretKeyWithPublicKey(
                        secretKey, clientPublicKey);
        if (encodedEncryptedSecretKey == null) {
            logger.log(Level.WARNING, "Unable to encrypt secret key for {0}", user);
            return;
        }
        user.setSecretKey(secretKey);
        user.setClientPublicKey(clientPublicKey);
        ProtoMessage protoMessage = new ProtoMessage(ProtoUtil.createSetServerSharedKey(encodedEncryptedSecretKey));
        connection.writeData(socket, protoMessage);
    }

    private void sendToChannelUsers(String channel, User filterUser, DefaultData data) {
        // Notify users in channel
        ArrayList<Socket> userSocketList =
                (ArrayList<Socket>) channelDatabase.getSocketsOfUsersInChannel(
                channel,
                filterUser);
        sendToAllSockets(userSocketList, data);
    }

    private void handleChannelJoinRequest(User user, Request request) {
        String channel = request.getStringRequestData().getValue();
        if (channelDatabase.addUserToChannel(channel, user)) {
            // Created channel, notify all users
            notifyChannelStatusChange(channel, true);
        }

        // notify all apps
        Portochat.PortoChatMessage join = ProtoUtil.createChannelJoinNotification(channel, user.getId());
        ProtoMessage protoMessage = new ProtoMessage(join);
        sendToChannelUsers(channel, user, protoMessage);
        groupManager.channelJoined(channel, user);
    }

    private void handleNotification(User user, Notification notification, boolean local) {
        switch (notification.getNotificationDataCase()) {
            case CHANNELPART:
                handleChannelPartNotification(user, notification.getChannelPart());
                break;
            case USERCONNECTIONSTATUS:
                // Only the server's connection handler reports connection
                // status. Clients could otherwise disconnect other users.
                if (local) {
                    handleUserConnectionStatus(notification.getUserConnectionStatus());
                } else {
                    logger.log(Level.WARNING, "Ignoring connection status sent by {0}", user);
                }
                break;
            default:
                logger.log(Level.INFO, "Unsupported notification type: {0}", notification.getNotificationDataCase());
        }
    }

    private void handleChannelPartNotification(User user, ChannelPart channelPart) {
        // The parting user is the one on this connection. The client-supplied
        // userId is ignored so a client can't remove someone else.
        String channel = channelPart.getChannel();
        if (!channelDatabase.isUserInChannel(channel, user)) {
            logger.log(Level.INFO, "{0} tried to leave {1} without being in it",
                    new Object[]{user, channel});
            return;
        }

        if (channelDatabase.removeUserFromChannel(channel, user)) {
            // Channel was removed when user left so notify all users of removal
            notifyChannelStatusChange(channel, false);
        } else {
            // notify users in channel of part event
            Portochat.PortoChatMessage newPart =
                    ProtoUtil.createChannelPartNotification(channel, user.getId());
            ProtoMessage protoMessage = new ProtoMessage(newPart);
            sendToChannelUsers(channel, user, protoMessage);
        }
        groupManager.channelParted(channel, user);
    }

    private void handleUserConnectionStatus(UserConnectionStatus userConnection) {
        User user = ProtoUtil.convertToUser(userConnection.getUser());
        // Should be only getting disconnects here, but check anyway
        if (!userConnection.getConnected()) {
            // Leave channels before removing the user, so channel messages
            // never find a channel member that has no socket
            List<String> removedChannels = channelDatabase.removeUserFromAllChannels(user);
            boolean registered = userDatabase.removeUser(user);
            groupManager.userDisconnected(user);

            // Notify of channels removed because this user was the last one in them
            for (String channel : removedChannels) {
                notifyChannelStatusChange(channel, false);
            }

            if (!registered) {
                // Other clients never knew about this user
                logger.log(Level.INFO, "Unknown user {0}", new Object[]{userConnection.toString()});
                return;
            }
        }

        ProtoMessage connectStatus = new ProtoMessage(ProtoUtil.createUserConnectionStatus(user, false));
        // Send to all other clients
        ArrayList<Socket> userSocketList =
                (ArrayList<Socket>) userDatabase.getSocketList();
        sendToAllSockets(userSocketList, connectStatus);

        // Log the connection
        logger.info(userConnection.toString());
    }

    private void handleChatMessage(ChatMessage chatMessage, Socket socket, User user) {
        if (user.getName() == null) {
            logger.log(Level.WARNING, "Ignoring chat message from unregistered user {0}", user);
            return;
        }

        if (!chatMessage.getGroupId().isEmpty()) {
            handleEncryptedChatMessage(chatMessage, socket, user);
            return;
        }

        // Use the sender from the socket rather than trusting the message.
        ProtoMessage protoMessage = new ProtoMessage(ProtoUtil.createChatMessage(
                user.getId(),
                chatMessage.getDestinationId(),
                chatMessage.getIsChannel(),
                chatMessage.getMessage(),
                chatMessage.getIsAction()));
        if (chatMessage.getIsChannel()) {
            String channel = chatMessage.getDestinationId();
            // Only this user's own thread changes their channel membership,
            // so the channel can't go away after this check
            if (channelDatabase.isUserInChannel(channel, user)) {
                // Send to all other users in channel
                sendToChannelUsers(channel, user, protoMessage);
            } else if (channelDatabase.channelExists(channel)) {
                logger.log(Level.WARNING, "Ignoring message from {0} to {1}, not in channel",
                        new Object[]{user, channel});
            } else {
                ProtoMessage doesNotExist = new ProtoMessage(ProtoUtil.createChannelDoesNotExistError(channel));
                connection.writeData(socket, doesNotExist);
            }
        } else {
            // direct user message
            Socket toUserSocket = userDatabase.getSocketByUserId(chatMessage.getDestinationId());
            if (toUserSocket != null) {
                connection.writeData(toUserSocket, protoMessage);
            } else {
                sendUserDoesNotExist(chatMessage.getDestinationId(), socket);
            }
        }
    }

    private void handleEncryptedChatMessage(ChatMessage chatMessage, Socket socket, User user) {
        if (!groupManager.relayChat(user, chatMessage)) {
            String destination = chatMessage.getDestinationId();
            if (chatMessage.getIsChannel() && !channelDatabase.channelExists(destination)) {
                connection.writeData(socket, new ProtoMessage(
                        ProtoUtil.createChannelDoesNotExistError(destination)));
            } else if (!chatMessage.getIsChannel()
                    && userDatabase.getSocketByUserId(destination) == null) {
                sendUserDoesNotExist(destination, socket);
            } else {
                logger.log(Level.WARNING, "Ignoring message from {0}, not in the encrypted group", user);
            }
        }
    }

    private void handleOpenDirectGroup(User user, String otherId, Socket socket) {
        if (user.getName() == null) {
            logger.log(Level.WARNING, "Ignoring conversation from unregistered user {0}", user);
            return;
        }
        Socket otherSocket = userDatabase.getSocketByUserId(otherId);
        User other = (otherSocket != null ? userDatabase.getUserOfSocket(otherSocket) : null);
        if (other != null) {
            groupManager.openDirectGroup(user, other);
            if (userDatabase.getSocketForUser(other) == null) {
                // Disconnected meanwhile, maybe before the group was there to clean up
                groupManager.userDisconnected(other);
            }
        } else {
            sendUserDoesNotExist(otherId, socket);
        }
    }

    private void sendUserDoesNotExist(String userId, Socket socket) {
        // Only the id is known since the user is no longer in the user database
        User missingUser = new User();
        missingUser.setId(userId);
        connection.writeData(socket, new ProtoMessage(ProtoUtil.createUserDoesNotExist(missingUser)));
    }
    private void sendToAllSockets(List<Socket> userSocketList, DefaultData data) {
        if (userSocketList != null && !userSocketList.isEmpty()) {
            for (Socket userSocket : userSocketList) {
                connection.writeData(userSocket, data);
            }
        }
    }

    /**
     * Notifies of channel status change (creation/deletions)
     * 
     * @param channel
     * @param created true if created, false if deleted
     */
    private void notifyChannelStatusChange(String channel, boolean created) {
        PortoChatMessage message;
        if (created) {
            message = ProtoUtil.createChannelAddedNotification(channel);
        } else {
            message = ProtoUtil.createChannelRemovedNotification(channel);
        }
        ProtoMessage protoMessage = new ProtoMessage(message);
        ArrayList<Socket> userSocketList =
                (ArrayList<Socket>) userDatabase.getSocketList();

        sendToAllSockets(userSocketList, protoMessage);
    }
    
    private void pingAllClients() {
        // send a message to all clients to see if they are alive
        ProtoMessage pingMessage = new ProtoMessage(ProtoUtil.createPing(0));
        ArrayList<Socket> userSocketList =
                (ArrayList<Socket>) userDatabase.getSocketList();

        sendToAllSockets(userSocketList, pingMessage);
    }
    
    /** Clients that miss this many pings in a row are disconnected */
    static final long CLIENT_TIMEOUT_MILLIS = 3L * CLIENT_POLL_INTERVAL_MILLIS;

    /**
     * Closes the sockets of clients that haven't answered a ping within
     * CLIENT_TIMEOUT_MILLIS, including connections that never set a name.
     * Closing the socket makes its incoming thread report the disconnect,
     * so the usual disconnect handling cleans up on that client's own thread.
     *
     * @param now The current time in milliseconds
     */
    void removeStaleClients(long now) {
        for (Socket socket : userDatabase.getSocketList()) {
            User user = userDatabase.getUserOfSocket(socket);
            if (user != null && (now - user.getLastSeen()) > CLIENT_TIMEOUT_MILLIS) {
                logger.log(Level.INFO, "{0} timed out", user);
                try {
                    socket.close();
                } catch (IOException ex) {
                    logger.log(Level.INFO, "Error closing socket of timed out client", ex);
                }
            }
        }
    }
}
