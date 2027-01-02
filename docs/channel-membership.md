# Joining and leaving an encrypted channel

Every channel is an MLS group. The server decides who should be in it, but only
a member can change it, so the server asks one member at a time to do so. It
picks the member that has been in the group the longest. Every change starts a
new epoch, which has new keys.

[Key exchange between two users](key-exchange.md) shows how clients connect and
upload the key packages that are used here.

## Joining

Alice and Bob are in the channel, and Alice has been there longest. Carol joins.

```mermaid
sequenceDiagram
    participant A as Alice
    participant B as Bob
    participant C as Carol
    participant S as Server

    Note over A,B: In the group, epoch n
    C->>S: ChannelJoin request
    S->>A: ChannelJoin notification
    S->>B: ChannelJoin notification
    S->>A: MembershipRequest (add Carol, with one of her key packages)
    Note over A: Checks the key package<br/>and Carol's identity key
    A->>S: GroupCommit (commit, and welcome sealed to Carol)
    Note over S: Checks the request id and epoch
    S->>A: CommitResult (accepted)
    S->>B: GroupCommit (commit only)
    S->>C: GroupWelcome (sealed welcome)
    Note over A: Applies her commit
    Note over B: Checks Carol's identity key,<br/>applies the commit
    Note over C: Opens the welcome, checks the<br/>identity keys of all members
    Note over A,C: All three are in epoch n+1
```

Carol can't read messages from before epoch n+1. Messages she writes before the
welcome arrives wait on her client.

The first user in a channel gets a `CreateGroup` instead, and starts the group
alone.

## Leaving

Alice leaves. Bob is now the longest member, so he is asked to remove her.

```mermaid
sequenceDiagram
    participant A as Alice
    participant B as Bob
    participant C as Carol
    participant S as Server

    Note over A,C: In the group, epoch n+1
    Note over A: Forgets the group
    A->>S: ChannelPart notification
    S->>B: ChannelPart notification
    S->>C: ChannelPart notification
    Note over S: Stops relaying the channel to Alice
    S->>B: MembershipRequest (remove Alice)
    B->>S: GroupCommit (commit, no welcome)
    Note over S: Checks the request id and epoch
    S->>B: CommitResult (accepted)
    S->>C: GroupCommit
    Note over B: Applies his commit
    Note over C: Applies the commit
    Note over B,C: In epoch n+2, with keys<br/>Alice doesn't have
```

Until the commit is applied, the others still send with keys Alice had. In that
short time only the server keeps the messages from her. After it, she couldn't
read them even if she received them.

A lost connection is handled the same way, except that the others are sent a
`UserConnectionStatus` notification instead of `ChannelPart`. When the last user
leaves, the server drops the group.

## When something goes wrong

- **The member that was asked doesn't answer:** after 5 seconds the server asks
  the next longest member. A member also doesn't answer if it doesn't trust the
  new user's key.
- **Nobody adds the new user:** the server tries again after a minute, or sooner
  if the group changes or the user uploads new key packages.
- **Nobody removes the user that left:** the server starts a new group without
  that user, and the others are added to it one at a time.
- **A member can't apply a commit:** it leaves the group and sends `RejoinGroup`,
  and the server has it removed and added again. If the reason is a changed key,
  the channel is blocked on that client until its user accepts the key.
