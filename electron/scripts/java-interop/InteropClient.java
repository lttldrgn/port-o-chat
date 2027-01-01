import com.lttldrgn.portochat.client.ServerConnection;
import com.lttldrgn.portochat.client.ServerDataListener;
import com.lttldrgn.portochat.client.ServerDataStorage;
import com.lttldrgn.portochat.client.mls.EncryptedChat.UserKey;
import com.lttldrgn.portochat.common.User;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/**
 * The Java app's client without its user interface. Takes tab-separated
 * commands from stdin, and prints what happens as tab-separated events.
 *
 * Arguments: port, user name, directory for the keys
 */
public class InteropClient implements ServerDataListener {
    private static final PrintStream OUT = new PrintStream(System.out, true, StandardCharsets.UTF_8);

    private final ServerConnection connection;

    private InteropClient(ServerConnection connection) {
        this.connection = connection;
    }

    private static synchronized void print(String... parts) {
        OUT.println(String.join("\t", parts));
    }

    public static void main(String[] args) throws Exception {
        ServerConnection connection = new ServerConnection(Path.of(args[2]));
        connection.addDataListener(new InteropClient(connection));
        connection.setUsername(args[1]);
        connection.connectToServer("127.0.0.1", Integer.parseInt(args[0]));

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            run(connection, line.split("\t", -1));
        }
        System.exit(0);
    }

    private static void run(ServerConnection connection, String[] command) {
        switch (command[0]) {
            case "join" -> connection.joinChannel(command[1]);
            case "part" -> connection.partChannel(command[1]);
            case "rename" -> connection.sendUsername(command[1]);
            case "say" -> {
                boolean isChannel = command[1].startsWith("#");
                User user = ServerDataStorage.getInstance().getUserByName(command[1]);
                String recipient = isChannel ? command[1] : (user != null ? user.getId() : "");
                boolean sent = connection.sendMessage(recipient, isChannel,
                        Boolean.parseBoolean(command[3]), command[2]);
                print("sent", command[1], String.valueOf(sent));
            }
            case "status" -> {
                boolean isChannel = command[1].startsWith("#");
                User user = ServerDataStorage.getInstance().getUserByName(command[1]);
                String recipient = isChannel ? command[1] : (user != null ? user.getId() : "");
                print("status", command[1],
                        connection.getEncryptionStatus(recipient, isChannel).toString());
            }
            case "keys" -> {
                for (UserKey key : connection.getKeys(List.of(command[1]))) {
                    print("keys", key.username(), String.valueOf(key.knownKey()),
                            String.valueOf(key.changedKey()));
                }
            }
            case "accept" -> print("accepted",
                    String.valueOf(connection.acceptKey(command[1], command[2])));
            default -> throw new IllegalArgumentException(command[0]);
        }
    }

    @Override
    public void userListReceived(List<User> users, String channel) {
        print("users", channel == null ? "" : channel,
                String.join(",", users.stream().map(User::getName).sorted().toList()));
    }

    @Override
    public void receiveChatMessage(User fromUser, boolean action, String message, String channel) {
        print("message", channel == null ? "" : channel, fromUser.getName(), String.valueOf(action), message);
    }

    @Override
    public void channelListReceived(List<String> channels) {
        print("channels", String.join(",", channels));
    }

    @Override
    public void receiveChannelJoinPart(String userId, String channel, boolean join) {
        print(join ? "joined" : "parted", channel);
    }

    @Override
    public void channelStatusReceived(String channel, boolean created) {
        print(created ? "channel-added" : "channel-removed", channel);
    }

    @Override
    public void handleServerConnection(String username, boolean success) {
        print(success ? "named" : "name-in-use", username);
        if (success) {
            connection.sendUserListRequest();
            connection.requestListOfChannels();
        }
    }

    @Override
    public void userNameInvalid() {
        print("name-invalid");
    }

    @Override
    public void userDoesNotExist(String username) {
        print("no-such-user", username);
    }

    @Override
    public void channelDoesNotExist(String channel) {
        print("no-such-channel", channel);
    }

    @Override
    public void userNotTrusted(String username) {
        print("not-trusted", username);
    }

    @Override
    public void encryptionStatusChanged() {
    }

    @Override
    public void encryptionUnavailable() {
        print("encryption-unavailable");
    }

    @Override
    public void incompatibleServer(ServerConnection connection) {
        print("incompatible");
    }

    @Override
    public void serverConnectionLost(ServerConnection connection) {
        print("connection-lost");
    }
}
