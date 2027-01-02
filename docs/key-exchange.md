# Key exchange between two users

This is what happens when Alice sends Bob a first direct message. Each client
first secures its connection to the server. The two clients then form an MLS
group (RFC 9420) with two members. The server orders and relays the messages
for the group, but never has its keys.

```mermaid
sequenceDiagram
    participant A as Alice
    participant S as Server
    participant B as Bob

    Note over A,B: 1. Secure the connection (shown for Alice, Bob's client does the same)
    A->>S: Hello (protocol version)
    A->>S: SetUserPublicKey (RSA public key)
    S->>A: Hello (protocol version)
    Note over S: Generates an AES-256 key<br/>for this connection
    S->>A: SetServerSharedKey (AES key encrypted with Alice's RSA key)
    A->>S: ServerKeyAccepted (last unencrypted message)
    Note over A,S: Connection encrypted with AES-GCM,<br/>which the server can read
    A->>S: SetUserName
    S->>A: UserNameSet

    Note over A,B: 2. Publish key packages
    Note over A: Loads or creates the Ed25519<br/>identity key for the username
    A->>S: KeyPackageUpload (10 single-use packages)
    Note over B: Loads or creates the Ed25519<br/>identity key for the username
    B->>S: KeyPackageUpload (10 single-use packages)
    Note over S: Only has the public keys

    Note over A,B: 3. Build the group
    Note over A: First message to Bob waits<br/>until the group is ready
    A->>S: OpenDirectGroup (Bob's user id)
    S->>A: CreateGroup (random group id)
    Note over A: Creates the group with<br/>only herself in it (epoch 0)
    S->>A: MembershipRequest (add Bob, with one of his key packages)
    Note over A: Checks the package's signature and name,<br/>and Bob's identity key against known keys
    A->>S: GroupCommit (commit, and welcome sealed to Bob's key package)
    Note over S: Checks the request id and epoch,<br/>can't open the welcome
    S->>A: CommitResult (accepted)
    S->>B: GroupWelcome (sealed welcome)
    Note over A: Applies the commit,<br/>has the group key (epoch 1)
    Note over B: Opens the welcome with his private key,<br/>checks the members and Alice's identity key,<br/>has the same group key (epoch 1)

    Note over A,B: 4. Chat
    A->>S: ChatMessage (encrypted for the group)
    S->>B: ChatMessage (same encrypted content)
    Note over B: Decrypts it, and takes the sender<br/>from the signature
```

Later messages in both directions use the same group, without a new exchange.

## When a key has changed

The first identity key seen for a username is trusted and stored. If a client
later sees another key for that name, it refuses the group, blocks the
conversation and drops the waiting messages until the user accepts the new key.

A malicious server could pass on its own key at the first contact. To rule that
out, users should select **Verify Keys...** in a chat and compare the keys by phone
or in person.

## When a client doesn't answer

If Alice doesn't answer the `MembershipRequest` within 5 seconds, the server
gives up on adding Bob, because there is no other member to ask. It tries again
after a minute.
