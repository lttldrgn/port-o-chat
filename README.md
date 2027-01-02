# port-o-chat
Port-o-chat is a small and portable chat client and server for LANs or small internet groups. The client and server will run on any platform that runs Java and requires virtually no setup. The protocol and client/server is inspired and loosely based off of an IRC model.

## Features

* Person to person chat
* Group chat through channels
* Easily run your own local server
* End-to-end encrypted messages, in person to person chat and in channels
* Client/server connection encryption

## Encryption

Messages are encrypted with [MLS](https://www.rfc-editor.org/rfc/rfc9420) (using [Bouncy Castle](https://www.bouncycastle.org/)), so only the members of a conversation can read them. The server can't read messages, but it does see who is connected, who is in which channel, and who sends messages to whom and when.

* The client creates a key for each username and keeps it in the `.port-o-chat` folder in your home directory. The file has no password, and only your account on the computer can read it. Copy the folder if you move to another computer. If the key is lost, others are warned that yours has changed.
* The first key a client sees for a user is trusted. To be sure that nobody is in between, select **Verify Keys...** in a chat and compare the keys with the other person, by phone or in person.
* If someone's key changes, encrypted chat with them is blocked until you accept the new key.
* You can't read messages that were sent before you joined a channel.

These diagrams show how this works: [key exchange between two users](docs/key-exchange.md), and [joining and leaving a channel](docs/channel-membership.md).

This is a hobby project and its encryption has not been reviewed by experts, so don't rely on it for anything important. All clients and the server need to use the same protocol version.

## Why another chat client?

Because we could, and we were bored? It started as an experiment to see if we could write a working chat client over the course of a week at nights after work.
Since then, this project has served as a platform for tinkering with code concepts such as networking, data serialization and encryption.

## Build Requirements
* Required: JDK 21 or higher

## Runtime Requirements
* JRE 21 or higher
