# CLAUDE.md

This file gives Claude Code guidance for working in this repository.

## What this project is

Port-o-chat is a small, portable chat client and server for LANs or small internet groups, loosely modeled on IRC. It supports person-to-person chat, group chat in channels, a server you can run yourself, and end-to-end encrypted messages (the server only relays them). It is a hobby project, used to try out networking, data serialization and encryption ideas. Licensed under GPL.

## Tech stack

- Java 21 (`options.release` in `build.gradle`), Gradle wrapper, `application` plugin
- Swing GUI for the client and the optional server GUI
- Google Protocol Buffers 4.x (`com.google.protobuf` Gradle plugin downloads `protoc`) for the wire format. Keep `protobuf-java` and `protoc` in `build.gradle` on the same version, because generated code needs a matching runtime.
- `java.util.logging`, configured by `src/logging.properties`
- Bouncy Castle MLS (`bcmls-jdk18on`) for end-to-end encryption
- `protobuf-java` and Bouncy Castle are the only runtime dependencies. Keep it that way unless there's a good reason.

## Build and run

```sh
./gradlew build          # compiles and regenerates the protobuf Java sources
./gradlew run            # runs the client (ClientLauncher)
./gradlew runServer      # runs the headless server (ServerLauncher), default port 3456
./gradlew debug          # client with JDWP enabled
./gradlew debugServer    # server with JDWP enabled
./gradlew installDist    # installs jars, client/server start scripts and logging.properties to build/install/port-o-chat
```

On Windows, use `gradlew.bat`. `installDist` generates the start scripts `bin/port-o-chat` (client) and `bin/port-o-chat-server`, each with a `.bat` version, which use the installed `logging.properties`. `ServerLauncher` takes an optional port as its first argument, and the start scripts pass their arguments through (for example `port-o-chat-server 4000`).

CI (`.github/workflows/build.yml`) runs `./gradlew build` on JDK 21 for pushes to `master` and for pull requests.

`./gradlew test` (also run by `build`) runs `src/test/java/com/lttldrgn/portochat/server/ServerIntegrationTest.java`. It starts a real `Server` on a free port and drives it with minimal socket clients. `server/network/ServerConnectionHandlerTest.java` covers the connection handler's threading and shutdown. In `ServerIntegrationTest`, to wait for the server without sleeping, use `TestClient.sync()`, which sends a request and waits for its reply. The server handles each client's messages in order, so once the reply arrives, everything that client sent before it has been processed. The server is shared by all tests, so give each test its own user and channel names with `uniqueName`. Its clients use stand-ins for the MLS data.

`client/mls/EncryptedChatTest` runs real MLS clients against the server's `GroupManager` without sockets, including random activity. `ServerConnectionTest` runs real clients against a real server; each needs its own class loader, because `ServerDataStorage` is a singleton. Give `ServerConnection` a temporary directory in tests, so they never touch the keys in `~/.port-o-chat`.

## Architecture

Packages live under `src/main/java/com/lttldrgn/portochat/`:

- **`client`**: the Swing client.
  - `ClientLauncher` is the entry point. It sets up the UI on the EDT.
  - `Client` is the main window. From its menu it can also start a server inside the client process (`ServerLauncherGUI`).
  - `ChatPane`/`StatusPane` show the tabbed conversations and `ButtonTabComponent` draws the closable tabs.
  - `ServerConnection` holds the client's connection to the server. `ServerConnectionProvider` gives access to it, and `ServerDataListener`/`UserEventListener` deliver server events to the UI.
  - `ServerDataStorage` caches users and channels on the client. `ClientSettings` and `ThemeManager` hold preferences, and `util/VersionChecker` checks for updates.
  - `EncryptionKeysDialog` shows keys for comparison and accepts changed ones.
  - Text and names from other users must never be treated as HTML. Use `GuiUtil.escapeHtml` for text that goes into the chat view, and `GuiUtil.disableHtml` or `plainTitle` for Swing components that show names.
- **`client.mls`**: end-to-end encryption, see below.
- **`server`**: `Server` accepts connections and routes messages. `UserDatabase` and `ChannelDatabase` keep connected users and channels in memory. `GroupManager` decides who should be in which encrypted group. `network/ServerConnectionHandler` is the server-side socket handler, which accepts clients on a platform thread (`AcceptThread`). Use `ServerLauncher` (CLI) or `ServerLauncherGUI` to start a server.
- **`common`**: code shared by client and server.
  - `network/ConnectionHandler` does socket I/O. Each connection is read by an `IncomingTask` on its own virtual thread, and one `OutgoingThread` (a platform thread) per `ConnectionHandler` does all the writes, so on the server every client shares it. `cleanup()` stops every `IncomingTask` by closing its socket. Each frame is an unsigned-short length prefix followed by the payload.
  - `network/handler/ChatHandler` decrypts incoming data (when it's encrypted), parses it and passes it to `NetListener`s as `NetEvent`s.
  - `protocol/ProtocolHandler`, `ProtoMessage` and `ProtoUtil` wrap the generated protobuf classes.
  - `encryption/EncryptionManager` is a singleton. Clients send an RSA public key, and the server uses it (RSA-OAEP with SHA-256) to hand over a shared 256-bit AES key (AES/GCM/NoPadding). This only protects the connection, not the messages from the server. Once the keys are exchanged, `ChatHandler` ignores unencrypted messages. Changing any of these breaks compatibility between client and server versions.
  - Also here: `Settings` (contains `DEFAULT_SERVER_PORT = 3456`), `User`, `Util` and `VersionInfo`.

### End-to-end encryption

Every channel and every direct conversation is an MLS group (RFC 9420). The server orders the changes to groups, but isn't trusted with their content.

- `EncryptedChat` is the client's side of the protocol for one connection: it answers the server's requests, queues messages until a group is ready, and encrypts and decrypts. It is synchronized; don't call listeners while holding its lock.
- `MlsManager` wraps Bouncy Castle. It logs errors and returns `null` or `false` rather than throwing. If encrypting fails, the message must not be sent. Bouncy Castle's cipher suites are static and not thread safe, so `MlsManager` holds a process-wide lock while using them.
- `IdentityStore` keeps this user's key for each username, and `KnownKeys` the first key seen for every other user of a server. Each login has its own known keys file, so accepting a changed key only affects that login. Both use `ClientSettings.DIRECTORY` (`~/.port-o-chat`). A changed key is rejected until the user accepts it.
- On the server, `GroupManager` picks one member at a time to make a change (`MembershipRequest` -> `GroupCommit` -> `CommitResult`), passes the commit to the other members and sends a `GroupWelcome` to a new one. If a member doesn't answer in time, it asks the next.
- Group state is only kept in memory. A client that can't follow a group sends `RejoinGroup`.
- The sender of a message is taken from its signature, never from `senderId`.

### Protocol

`src/main/proto/portochat.proto` (Java package `com.lttldrgn.portochat.proto`) defines the protocol. Every message is a `PortoChatMessage` envelope with an `originatorId` and a `oneof` of `ChannelList`, `ChatMessage`, `ErrorMessage`, `Notification`, `Ping`/`Pong`, `Request`, `Response`, `UserList`, `Hello` and the messages for managing encrypted groups. The first message in each direction is a `Hello` with `Settings.PROTOCOL_VERSION`; increase that version for incompatible changes. Requests have an enum `RequestType` and are matched to responses by `requestId`. If you change the proto, rebuild so the Java classes are regenerated, then update the code that builds or parses the messages that changed.

## Conventions

- Run Swing UI work on the EDT (`SwingUtilities.invokeLater`).
- UI strings are localized in `src/main/resources/portochat/resource/`. English is the default bundle, `MessagesBundle.properties`; translations are in `MessagesBundle_<locale>.properties` (fr, ja, db). Add new strings to all four. `MessagesBundle_en.properties` is intentionally empty: it keeps English locales from falling back to the system language, so don't delete it or add strings to it.
- Source files start with the GPL license header. Keep it in new files.
- The default run target comes from `ext.mainClassName` in `build.gradle`.
