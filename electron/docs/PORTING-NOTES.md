# Porting notes

What mapped cleanly from the Java app, what changed, and what was
deliberately dropped.

## Protocol version 2

This app first had its own optional end-to-end encryption, while the Java app
got MLS and a new protocol version on `master`. They could no longer talk to
each other. This app now implements the Java app's protocol instead:

- `groupManager.ts`, `encryptedChat.ts`, `mlsManager.ts` and `identity.ts`
  are ports of the Java classes. Bouncy Castle's MLS was replaced by `ts-mls`.
  Its functions are asynchronous, so `EncryptedChat` has a queue where the
  Java version has a lock.
- The desktop client uses raw TCP again, now with the Java app's connection
  encryption, so it can join Java servers. The browser build uses WebSocket
  and can only join servers of this app.
- Everything is encrypted. The checkbox for channels is gone.
- Keys are now stored between launches, in the Java app's files. See
  [CRYPTO.md](CRYPTO.md).
- New user and channel names can only have the characters that the Java app's
  input fields allow. Servers and clients still accept any name from others.
- Channel topics and join passwords stayed, as extensions. See
  [PROTOCOL.md](PROTOCOL.md).

To fix a bug in one of the ported classes, look at both apps.

Known differences when a Java server is used: it doesn't tell others about a
new name. They can read the user in channels, but a direct conversation only
works again after reconnecting. Servers of this app don't have that problem.

## What mapped cleanly

- **Wire framing and protobuf schema.** The `.proto` file was directly
  reusable; the outer length-prefix + legacy `DefaultData`/`ProtoMessage`
  header framing is fully reproduced byte-for-byte in
  [`core/framing.ts`](../src/core/framing.ts) /
  [`core/codec.ts`](../src/core/codec.ts). This is the reason the new
  app can talk to an unmodified Java client or server at all — and, later,
  the reason the same framing carries over WebSocket unchanged too (see
  "WebSocket transport and the browser client" below).
- **Server state model.** In-memory-only user/channel registries, implicit
  channel creation on first join, teardown on last member leaving, exact-
  string username uniqueness — all carried over as-is
  ([`server/userRegistry.ts`](../src/main/server/userRegistry.ts),
  [`server/channelRegistry.ts`](../src/main/server/channelRegistry.ts)).
- **Message routing logic.** [`server/router.ts`](../src/main/server/router.ts)
  is a direct port of `Server.java`'s dispatch switch, including the
  ping/pong keepalive cadence (60s interval, 5s initial delay, 3-minute
  timeout) and the general shape of channel join/part/list handling.
- **Client-side flow.** [`core/session.ts`](../src/core/session.ts)
  mirrors `ServerConnection.java`: connect, announce identity, set username,
  and the request/notification vocabulary for channels and chat.
- **The `/me` and `/clear` local client commands** carried over into the
  composer (`renderer/components/Composer.tsx`) — `/me` still maps to
  `ChatMessage.isAction`, `/clear` is still purely local (clears the
  conversation's message list, sends nothing to the server).
- **Default port (3456)** kept identical to the Java app's
  `Settings.DEFAULT_SERVER_PORT`, so joining an existing Java server needs
  no port guessing.

## What changed

- **Language/runtime/architecture.** Java/Swing → TypeScript/Electron,
  single process split into main (all networking + crypto, via raw `net`
  sockets) and renderer (React UI only, via a typed `contextBridge` — see
  `shared/ipc-contract.ts`). Host mode runs the server in the main process
  and connects to it as an ordinary loopback client through the exact same
  `TcpClient`/`ChatSession` code path used for JOIN mode — there's no
  separate in-memory shortcut for local traffic anywhere in this codebase.
- **Concurrency model.** Java's per-connection `IncomingThread`/
  `OutgoingThread` pair and `ConcurrentHashMap`-based registries became
  plain `Map`s driven by Node's single-threaded event loop — no locking
  needed, since there's no actual concurrent mutation to guard against.
- **Bugs of the Java app at the time of the port**, which weren't copied:
  timed-out clients were never disconnected, a `SetUserPublicKey` was also
  answered with a user list, and `UserDoesNotExist` named the sender.
- **Membership checks.** The sender of a message is filled in by the server,
  and messages to a channel are refused from users that aren't in it.
- **UI.** Swing's multi-window/tabbed-pane layout became a single-window
  Discord-like three-pane layout (channels+DMs / messages / members), dark
  theme, React + CSS Modules. Feature-equivalent for channels, DMs, and
  join/part/list, but the visual design and window management model are
  entirely new rather than ported.
- **Channel topics — a genuinely new feature, not a port of anything.** The
  Java app has no concept of a channel topic/description at all. Added on
  request: set only by a channel's creator (an id captured at creation and
  otherwise unused anywhere else in this app — the Java version has no
  concept of channel ownership either), shown as a subtitle under the
  channel name in the sidebar (Discord-style) and as a pinned bar at the
  top of the message pane (IRC-style). See `ChannelTopic` in PROTOCOL.md.
- **Unread tracking and message-list polish — new, UI-only, no
  wire-protocol changes involved.** The Java client had one crude piece of
  this (`NotificationTimerListener`: flashed the taskbar and changed the
  window title when unfocused, using `toFront()` to force focus on Windows
  — arguably bad UX by modern standards). This app deliberately does
  **not** replace that with popup/toast OS notifications or a taskbar
  flash — an early version did both, but per explicit feedback only a
  passive OS taskbar/dock **unread count badge** was wanted, nothing that
  interrupts (`app.setBadgeCount` on macOS/Linux; since Windows has no
  equivalent count-badge API, a hand-drawn small overlay dot via a
  from-scratch PNG encoder rather than pulling in an image library for one
  dot — see `src/main/util/badgeIcon.ts`). Also new, and not present in the
  Java client at all: consecutive same-sender messages now visually group
  (Discord-style, hover to see the timestamp of a grouped message), each
  user gets a deterministic avatar color instead of one flat accent color
  for everyone, and the composer is a real multi-line `<textarea>`
  (Shift+Enter for a newline) — the original single-line `<input>`
  literally could not hold a newline at all. (A first pass at the
  multi-line composer only fixed *entering* a newline; the message list's
  CSS still collapsed it back onto one line on display, since HTML's
  default `white-space: normal` treats a literal `\n` as just another
  collapsible space — fixed with `white-space: pre-wrap`.)
- **Clickable links — restored, not new, with an explicit confirmation
  step.** The Java client auto-linked `http(s)://`/`www.` text
  (`ChatPane.convertLinks`) and opened them immediately on click; this
  port's MessageList originally just rendered plain text (a real
  regression from the original), then a first fix auto-opened links
  immediately like Java did. Per explicit feedback, clicking a link now
  shows an in-app confirmation naming the exact URL before anything opens
  (`ConfirmDialog`, reusing the same component the disconnect confirmation
  uses) — since a link's *display* text and its real `href` target are
  never guaranteed to match for text a peer sent. Only on confirmation does
  the renderer call `openExternalLink` (`shell.openExternal`, http(s) only)
  over IPC. `main/index.ts`'s existing `will-navigate` handler remains in
  place as a defense-in-depth fallback for any other stray navigation, but
  is no longer the primary path for message links specifically.
## WebSocket transport and the browser client

Added after the initial port, as a separate follow-on piece of work: a
WebSocket listener alongside the original raw-TCP one, and a real
browser-based client that reuses the entire existing React UI unmodified.
See [PROTOCOL.md](PROTOCOL.md)'s Transport section for the wire-level
details and [CRYPTO.md](CRYPTO.md) for the browser's E2E crypto.

- **`src/core/` extraction.** The protocol/session logic and the encryption
  were pulled out of the Electron-specific `SessionController`
  into an isomorphic layer with no `node:*`/DOM imports —
  [`core/chatController.ts`](../src/core/chatController.ts),
  [`core/session.ts`](../src/core/session.ts) and
  [`core/mls/`](../src/core/mls/) — so the exact same logic runs in both the
  Electron main process and the browser build, rather than existing as two
  copies that could silently drift apart.
- **One port, demuxed.** Rather than a second port for HTTP/WebSocket,
  `HostServer` decides per-connection from the first byte whether it's
  raw TCP, a page load, or a WS upgrade — see PROTOCOL.md. A TCP peer and
  a WS peer land in the same `ChatCore` (registries + router), proven with
  real mixed-transport tests, not just asserted.
- **A browser tab can never host** — categorically impossible, not a
  missing feature, since a web page can never bind a listening socket for
  others to connect to. `PortochatApi` gained a `capabilities: { canHost }`
  field so the Launch screen simply doesn't offer Host in a browser,
  rather than letting someone pick it and then explaining why it failed.
- **The browser build has the same encryption**, with `@noble/*` instead of
  the browser's `crypto.subtle`. That requires a secure page, and this app
  is served from plain `http://<lan-ip>`.

## What was deliberately dropped or scoped out

- **Message history / replay on join.** Matches the original (the Java app
  never had this either) and is an explicit non-goal per the project scope.
- **Accounts, registration, kick/ban/ops, typing indicators, file transfer,
  NAT traversal.** All
  explicit non-goals; none of these existed in the Java app either except
  where noted.
- **The Java client's version-check-against-a-remote-server feature**
  (`VersionChecker`) was dropped — out of scope for a chat feature, and
  would have been an unexplained outbound network call beyond the
  LAN-first, no-telemetry spirit of this port.
## Potential future work (not started)

Ideas raised during this port that are explicitly **not implemented** —
listed here so the reasoning doesn't get lost, not because any of this is
planned or in progress. (A browser-based client was raised here too,
originally — it's since been built; see "WebSocket transport and the
browser client" above.)

- **Cross-server joining from the browser build.** The WS Origin check
  (see PROTOCOL.md/CRYPTO.md's hardening notes) only allows a browser tab
  to connect back to the exact server that served its page — typing a
  *different* host:port into the Join screen from a browser tab is
  rejected. Supporting that would need a deliberately looser (and
  correspondingly more carefully considered) Origin policy.
- **TLS / `wss://`.** The browser build's traffic is only protected where the
  end-to-end encryption covers it. See CRYPTO.md. A reverse proxy can add it.

## Java interop tests

`npm run test:java-interop -- <lib folder>` runs the Java app's real client
and server classes against this app, in both directions. See the top of
[`scripts/java-interop/run.ts`](../scripts/java-interop/run.ts) for how to
get the Java app's jar files. Run it after changing anything in the protocol,
`src/core` or `src/main/server`. It doesn't cover the Java app's windows.
