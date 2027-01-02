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

import com.lttldrgn.portochat.client.mls.EncryptedChat;
import com.lttldrgn.portochat.client.mls.EncryptedChat.ReceivedMessage;
import com.lttldrgn.portochat.client.mls.EncryptedChat.UserKey;
import com.lttldrgn.portochat.client.mls.IdentityStore;
import com.lttldrgn.portochat.client.mls.KnownKeys;
import com.lttldrgn.portochat.client.mls.MlsIdentity;
import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.encryption.EncryptionManager;
import com.lttldrgn.portochat.common.network.ConnectionHandler;
import com.lttldrgn.portochat.common.network.event.NetEvent;
import com.lttldrgn.portochat.common.network.event.NetListener;
import com.lttldrgn.portochat.common.protocol.DefaultData;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat;
import com.lttldrgn.portochat.proto.Portochat.ChannelJoin;
import com.lttldrgn.portochat.proto.Portochat.ChannelList;
import com.lttldrgn.portochat.proto.Portochat.ChannelPart;
import com.lttldrgn.portochat.proto.Portochat.ChatMessage;
import com.lttldrgn.portochat.proto.Portochat.ErrorMessage;
import com.lttldrgn.portochat.proto.Portochat.Notification;
import com.lttldrgn.portochat.proto.Portochat.Request;
import com.lttldrgn.portochat.proto.Portochat.StringList;
import com.lttldrgn.portochat.proto.Portochat.UserList;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKey;

/**
 * Handles all the client interaction with the server
 *
 */
public class ServerConnection {
    private static final Logger logger = 
            Logger.getLogger(ServerConnection.class.getName());
    private final CopyOnWriteArrayList<ServerDataListener> listeners = 
            new CopyOnWriteArrayList<>();
    private ConnectionHandler socket = null;
    private ClientHandler clientHandler = null;
    private String username = null;
    private String userId = null;
    private EncryptionManager encryptionManager = null;

    private final Path settingsDirectory;
    private String serverName = null;
    // null until the server has accepted the user name
    private volatile EncryptedChat encryptedChat = null;

    /**
     * Creates a connection that keeps the encryption keys in the default directory
     */
    public ServerConnection() {
        this(ClientSettings.DIRECTORY);
    }

    /**
     * Creates a connection that is not connected yet
     *
     * @param settingsDirectory Where to keep the encryption keys
     */
    public ServerConnection(Path settingsDirectory) {
        this.settingsDirectory = settingsDirectory;
        encryptionManager = EncryptionManager.getInstance();
    }

    /**
     * Connects to a server and starts the key exchange. The user is logged in with
     * the name from setUsername once that is done.
     *
     * @param serverAddress Host name or address of the server
     * @param port The port of the server
     *
     * @return true if the connection was made
     *
     * @throws IOException If the connection can't be made
     */
    public boolean connectToServer(String serverAddress, int port)
            throws IOException {
        boolean successful;
        encryptedChat = null;
        serverName = serverAddress.toLowerCase(Locale.ROOT) + ":" + port;
        socket = new ConnectionHandler("Client");
        successful = socket.connect(serverAddress, port);

        if (successful) {
            clientHandler = new ClientHandler();
            socket.addListener(clientHandler);
            socket.writeData(new ProtoMessage(ProtoUtil.createHello(Settings.PROTOCOL_VERSION)));
            sendUserPublicKey();
        }
        return successful;
    }

    /**
     * Closes the connection and forgets the encrypted conversations
     */
    public void disconnect() {
        encryptedChat = null;
        socket.disconnect();
        socket.removeListener(clientHandler);
        socket = null;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    /**
     * Send the user public key to the server
     */
    public void sendUserPublicKey() {
        byte encodedKey[] = encryptionManager.getClientEncodedPublicKey();
        if (encodedKey != null) {
            ProtoMessage protoMessage = new ProtoMessage(ProtoUtil.createSetPublicKey(encodedKey));
            socket.writeData(protoMessage);
        }

    }

    public void sendUsername(String newUsername) {
        Portochat.PortoChatMessage request = ProtoUtil.createSetUserNameRequest(newUsername);
        ProtoMessage message = new ProtoMessage(request);
        socket.writeData(message);
    }

    public void sendPing() {
        ProtoMessage pingMessage = new ProtoMessage(ProtoUtil.createPing(System.currentTimeMillis()));
        socket.writeData(pingMessage);
    }

    /**
     * Encrypts a message and sends it to the defined recipient
     *
     * @param recipientId Person or channel the message is being sent to
     * @param isChannel Parameter should be true if the recipient is a channel
     * @param action True if this is an action message
     * @param message Message being sent
     *
     * @return false if the message can't be sent
     */
    public boolean sendMessage(String recipientId, boolean isChannel, boolean action, String message) {
        EncryptedChat chat = encryptedChat;
        boolean sent = false;
        if (!isChannel && recipientId.equals(userId)) {
            // Messages to oneself don't need the server
            User self = ServerDataStorage.getInstance().getUserById(userId);
            if (self != null) {
                listeners.forEach((listener) -> listener.receiveChatMessage(self, action, message, null));
                sent = true;
            }
        } else if (chat != null) {
            sent = chat.send(recipientId, isChannel, action, message);
        }
        return sent;
    }

    /**
     * Gets how well a conversation is protected at the moment
     *
     * @param recipientId Name of the channel or id of the user
     * @param isChannel True if the recipient is a channel
     *
     * @return The status, BLOCKED if encryption isn't available
     */
    public EncryptedChat.Status getEncryptionStatus(String recipientId, boolean isChannel) {
        EncryptedChat chat = encryptedChat;
        return (chat != null ? chat.getStatus(recipientId, isChannel) : EncryptedChat.Status.BLOCKED);
    }

    /**
     * Gets the keys of users, so they can be compared with what those users see
     *
     * @param usernames The names of the users
     *
     * @return What is known about the keys of the users (empty if encryption isn't
     *         available)
     */
    public List<UserKey> getKeys(Collection<String> usernames) {
        EncryptedChat chat = encryptedChat;
        return (chat != null ? chat.getKeys(usernames) : List.of());
    }

    /**
     * Trusts another key for a user than before
     *
     * @param username Name of the user
     * @param key The new key in hex
     *
     * @return false if the key can't be stored
     */
    public boolean acceptKey(String username, String key) {
        EncryptedChat chat = encryptedChat;
        boolean accepted = chat != null && chat.acceptKey(username, key);
        if (accepted) {
            listeners.forEach(ServerDataListener::encryptionStatusChanged);
        }
        return accepted;
    }

    public void sendUserListRequest() {
        Portochat.PortoChatMessage message = ProtoUtil.createUserListRequest();
        ProtoMessage protoMessage = new ProtoMessage(message);
        socket.writeData(protoMessage);
    }

    /**
     * Joins a channel and its encrypted group
     *
     * @param channel Name of the channel
     */
    public void joinChannel(String channel) {
        EncryptedChat chat = encryptedChat;
        if (chat != null) {
            chat.channelJoined(channel);
        }
        Portochat.PortoChatMessage request = ProtoUtil.createChannelJoinRequest(channel);
        ProtoMessage protoMessage = new ProtoMessage(request);
        socket.writeData(protoMessage);
    }

    /**
     * Leaves a channel and forgets its encrypted group
     *
     * @param channel Name of the channel
     */
    public void partChannel(String channel) {
        EncryptedChat chat = encryptedChat;
        if (chat != null) {
            chat.channelParted(channel);
        }
        // id is unknown until the server confirms the user name; the server
        // uses the connection's user either way
        String senderId = (userId != null ? userId : "");
        Portochat.PortoChatMessage notification = ProtoUtil.createChannelPartNotification(channel, senderId);
        ProtoMessage protoMessage = new ProtoMessage(notification);
        socket.writeData(protoMessage);
    }

    public void requestListOfChannels() {
        Portochat.PortoChatMessage message = ProtoUtil.createChannelListRequest();
        ProtoMessage protoMessage = new ProtoMessage(message);
        socket.writeData(protoMessage);
    }

    public void requestUsersInChannel(String channel) {
        Portochat.PortoChatMessage message = ProtoUtil.createChannelUserListRequest(channel);
        ProtoMessage protoMessage = new ProtoMessage(message);
        socket.writeData(protoMessage);
    }

    public void addDataListener(ServerDataListener listener) {
        listeners.add(listener);
    }

    public void removeDataListener(ServerDataListener listener) {
        listeners.remove(listener);
    }

    /**
     * Handles the messages from the server
     */
    private class ClientHandler implements NetListener {
        private final ResourceBundle messages = ResourceBundle.getBundle(
                "portochat/resource/MessagesBundle", java.util.Locale.getDefault());
        private boolean versionAccepted = false;

        @Override
        public void incomingMessage(NetEvent event) {
            DefaultData defaultData = event.getData();
            if (logger.isLoggable(Level.FINE)) {
                logger.fine(defaultData.toString());
            }

            if (defaultData instanceof ProtoMessage) {
                ProtoMessage protoMessage = (ProtoMessage) defaultData;
                switch (protoMessage.getMessage().getApplicationMessageCase()) {
                    case CHANNELLIST:
                        handleChannelList(protoMessage.getMessage().getChannelList());
                        break;
                    case CHATMESSAGE:
                        handleChatMessage(protoMessage.getMessage().getChatMessage());
                        break;
                    case ERRORMESSAGE:
                        handleErrorMessage(protoMessage.getMessage().getErrorMessage());
                        break;
                    case HELLO:
                        versionAccepted = (protoMessage.getMessage().getHello()
                                .getProtocolVersion() == Settings.PROTOCOL_VERSION);
                        if (!versionAccepted) {
                            fireIncompatibleServer();
                        }
                        break;
                    case NOTIFICATION:
                        handleNotification(protoMessage.getMessage().getNotification());
                        break;
                    case REQUEST:
                        handleRequest(protoMessage.getMessage().getRequest());
                        break;
                    case USERLIST:
                        UserList userList = protoMessage.getMessage().getUserList();
                        List<User> users = ProtoUtil.getUserList(userList);
                        String channel = userList.getChannel();
                        if (channel == null || channel.isEmpty()) {
                            ServerDataStorage.getInstance().addUsers(users);
                        }
                        for (ServerDataListener listener : listeners) {
                            listener.userListReceived(users, channel);
                        }
                        break;
                    case PING:
                        // Send a pong
                        long time = protoMessage.getMessage().getPing().getTimestamp();
                        ProtoMessage pongMessage = new ProtoMessage(ProtoUtil.createPong(time));
                        socket.writeData(pongMessage);
                        break;
                    case KEYPACKAGEREQUEST:
                    case CREATEGROUP:
                    case GROUPWELCOME:
                    case MEMBERSHIPREQUEST:
                    case COMMITRESULT:
                    case GROUPCOMMIT:
                        EncryptedChat chat = encryptedChat;
                        if (chat != null) {
                            chat.handle(protoMessage.getMessage());
                            listeners.forEach(ServerDataListener::encryptionStatusChanged);
                        }
                        break;
                    case PONG:
                        long pingTime = protoMessage.getMessage().getPong().getTimestamp();
                        logger.log(Level.INFO, "{0}{1}{2}", new Object[]{messages.getString("ServerConnection.msg.ServerLag"), System.currentTimeMillis() - pingTime, messages.getString("ServerConnection.msg.Ms")});
                        break;
                }
            } else {
                logger.log(Level.WARNING, "{0}{1}", new Object[]{messages.getString("ServerConnection.msg.UnknownMessage"), defaultData});
            }
        }

        private void handleChannelList(ChannelList channelList) {
            // Received a channel list
            StringList stringList = channelList.getChannels();
            List<String> channels = stringList.getValuesList();
            for (ServerDataListener listener : listeners) {
                listener.channelListReceived(channels);
            }
        }

        private void handleChatMessage(ChatMessage message) {
            EncryptedChat chat = encryptedChat;
            ReceivedMessage received = (chat != null ? chat.receive(message) : null);
            if (received != null) {
                // The name comes from the signature. The sender id in the
                // message is only what the server says.
                User known = ServerDataStorage.getInstance().getUserByName(received.sender());
                User sender = (known != null ? known : new User());
                sender.setName(received.sender());
                for (ServerDataListener listener : listeners) {
                    listener.receiveChatMessage(sender,
                            received.isAction(), received.text(), received.channel());
                }
            }
        }

        private void handleErrorMessage(ErrorMessage errorMessage) {
            switch (errorMessage.getErrorType()) {
                case ChannelDoesNotExist:
                    for (ServerDataListener listener : listeners) {
                        listener.channelDoesNotExist(errorMessage.getAdditionalMessage());
                    }
                    break;
                case IncompatibleVersion:
                    fireIncompatibleServer();
                    break;
                case InvalidUserName:
                    listeners.forEach(ServerDataListener::userNameInvalid);
                    break;
                case InvalidChannelName:
                    logger.log(Level.WARNING, "The server rejected the name of a channel");
                    break;
                case UserNameInUse:
                    for (ServerDataListener listener : listeners) {
                        listener.handleServerConnection(errorMessage.getAdditionalMessage(), false);
                    }
                    break;
            }
        }

        private void handleNotification(Notification notification) {
            switch (notification.getNotificationDataCase()) {
                case CHANNELJOIN:
                    ChannelJoin join = notification.getChannelJoin();
                    handleChannelJoinPart(join.getUserId(), join.getChannel(), true);
                    break;
                case CHANNELPART:
                    ChannelPart part = notification.getChannelPart();
                    handleChannelJoinPart(part.getUserId(), part.getChannel(), false);
                    break;
                case CHANNELADDED:
                    String channelAdded = notification.getChannelAdded().getChannel();
                    listeners.forEach((listener) -> listener.channelStatusReceived(channelAdded, true));
                    break;
                case CHANNELREMOVED:
                    String channelRemoved = notification.getChannelRemoved().getChannel();
                    listeners.forEach((listener) -> listener.channelStatusReceived(channelRemoved, false));
                    break;
                case USERCONNECTIONSTATUS:
                    if (!notification.getUserConnectionStatus().hasUser()) {
                        // ConnectionHandler sends a status without a user when
                        // the connection to the server closes
                        listeners.forEach((listener) -> listener.serverConnectionLost(ServerConnection.this));
                        break;
                    }
                    User user = ProtoUtil.convertToUser(notification.getUserConnectionStatus().getUser());
                    boolean connected = notification.getUserConnectionStatus().getConnected();
                    if (connected) {
                        ServerDataStorage.getInstance().addUser(user);
                    } else {
                        ServerDataStorage.getInstance().removeUser(user.getId());
                        forgetUser(user.getId());
                    }
                    break;
                case USERDOESNOTEXIST:
                    User nonExistent = ProtoUtil.convertToUser(notification.getUserDoesNotExist().getUser());
                    forgetUser(nonExistent.getId());
                    String missingName = nonExistent.getName();
                    if (missingName.isEmpty()) {
                        // server only knows the id, so look up the name locally
                        User known = ServerDataStorage.getInstance().getUserById(nonExistent.getId());
                        missingName = (known != null ? known.getName() : nonExistent.getId());
                    }
                    for (ServerDataListener listener : listeners) {
                        listener.userDoesNotExist(missingName);
                    }
                    break;
                case USERNAMESET:
                    userId = notification.getUserNameSet().getId();
                    // Has to be there before the listeners join channels
                    EncryptedChat chat = createEncryptedChat(notification.getUserNameSet().getName());
                    encryptedChat = chat;
                    for (ServerDataListener listener : listeners) {
                        listener.handleServerConnection(notification.getUserNameSet().getName(), true);
                    }
                    if (chat != null) {
                        chat.start();
                    } else {
                        listeners.forEach(ServerDataListener::encryptionUnavailable);
                    }
                    break;
            }
        }

        /**
         * Ends the direct conversation with a user that is gone
         *
         * @param id Id of the user
         */
        private void forgetUser(String id) {
            EncryptedChat chat = encryptedChat;
            if (chat != null) {
                chat.userGone(id);
                listeners.forEach(ServerDataListener::encryptionStatusChanged);
            }
        }

        /**
         * Prepares encrypted chat for a user that just logged in
         *
         * @param name The name the server accepted
         *
         * @return The encrypted chat (null if the user's identity or known keys can't be loaded)
         */
        private EncryptedChat createEncryptedChat(String name) {
            EncryptedChat chat = null;
            IdentityStore store = new IdentityStore(settingsDirectory);
            MlsIdentity identity = store.loadOrCreate(name);
            KnownKeys knownKeys = store.getKnownKeys(name, serverName);
            if (identity != null && knownKeys != null) {
                chat = new EncryptedChat(identity, knownKeys,
                        this::findUsername,
                        (message) -> {
                            ConnectionHandler current = socket;
                            if (current != null) {
                                current.writeData(new ProtoMessage(message));
                            }
                        },
                        (untrusted) -> listeners.forEach(
                                (listener) -> listener.userNotTrusted(untrusted)));
            }
            return chat;
        }

        /**
         * Finds the name of a connected user
         *
         * @param id Id of the user
         *
         * @return The name (null if there is no such user)
         */
        private String findUsername(String id) {
            User user = ServerDataStorage.getInstance().getUserById(id);
            return (user != null ? user.getName() : null);
        }

        private void fireIncompatibleServer() {
            logger.log(Level.WARNING, "The server uses another protocol version");
            listeners.forEach((listener) -> listener.incompatibleServer(ServerConnection.this));
        }

        private void handleChannelJoinPart(String userId, String channel, boolean joined) {
            for (ServerDataListener listener : listeners) {
                listener.receiveChannelJoinPart(userId, channel, joined);
            }
        }

        private void handleRequest(Request request) {
            switch (request.getRequestType()) {
                case SetServerSharedKey:
                    if (versionAccepted) {
                        setServerSecretKey(request);
                    } else {
                        // A server from before there was a version check
                        fireIncompatibleServer();
                    }
                    break;
            }
        }

        private void setServerSecretKey(Request request) {
            SecretKey serverSecretKey = encryptionManager.decodeSecretKeyWithPrivateKey(
                    request.getByteData().toByteArray());
            // The reason is already logged if there is no key
            if (serverSecretKey != null) {
                socket.setServerSecretKey(serverSecretKey);
                ProtoMessage protoMessage = new ProtoMessage(ProtoUtil.createServerKeyAccepted(request.getRequestId()));
                protoMessage.setCanBeEncrypted(false);
                socket.writeData(protoMessage);
                sendUsername(ServerConnection.this.username);
            }
        }
    }
}
