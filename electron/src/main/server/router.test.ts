import { beforeEach, describe, expect, it } from 'vitest'
import { portochat } from '@proto/portochat'
import { MAX_CHANNEL_NAME_LENGTH, MAX_NICKNAME_LENGTH, PROTOCOL_VERSION } from '@shared/constants'
import { ChannelRegistry } from './channelRegistry'
import { ChatRouter } from './router'
import { GroupManager } from './groupManager'
import { FakePeer } from './testHelpers'
import { UserRegistry } from './userRegistry'

const RequestType = portochat.Request.RequestType
const ErrorType = portochat.ErrorMessage.ErrorType

function msg(props: portochat.IPortoChatMessage): portochat.PortoChatMessage {
  return new portochat.PortoChatMessage(props)
}

describe('ChatRouter', () => {
  let users: UserRegistry
  let channels: ChannelRegistry
  let router: ChatRouter

  beforeEach(() => {
    users = new UserRegistry()
    channels = new ChannelRegistry()
    router = new ChatRouter(users, channels, new GroupManager(() => {}))
  })

  /** @param extensions 0 for a client of the Java app */
  function connect(extensions = 1) {
    const peer = new FakePeer()
    const user = router.handleConnect(peer, '127.0.0.1')
    router.handleMessage(peer, msg({ hello: { protocolVersion: PROTOCOL_VERSION, extensions } }))
    return { peer, user }
  }

  function request(
    peer: FakePeer,
    requestType: portochat.Request.RequestType,
    value = ''
  ): portochat.IPortoChatMessage | undefined {
    router.handleMessage(peer, msg({ request: { requestType, stringRequestData: { value } } }))
    return peer.last()
  }

  function connectAndName(name: string) {
    const connection = connect()
    request(connection.peer, RequestType.SetUserName, name)
    return connection
  }

  function join(peer: FakePeer, channel: string): void {
    request(peer, RequestType.ChannelJoin, channel)
  }

  describe('protocol version', () => {
    it('answers a Hello with its own version and extensions', () => {
      const { peer } = connect()
      expect(peer.sent).toEqual([{ hello: { protocolVersion: PROTOCOL_VERSION, extensions: 1 } }])
    })

    it('tells a client with another version, or none, and ignores what it sends', () => {
      const first = [
        msg({ hello: { protocolVersion: PROTOCOL_VERSION + 1 } }),
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'x' } } })
      ]
      for (const message of first) {
        const peer = new FakePeer()
        router.handleConnect(peer, '127.0.0.1')
        router.handleMessage(peer, message)
        expect(peer.last()?.errorMessage?.errorType).toBe(ErrorType.IncompatibleVersion)
        expect(peer.closed).toBe(true)

        router.handleMessage(peer, msg({ hello: { protocolVersion: PROTOCOL_VERSION } }))
        request(peer, RequestType.SetUserName, 'x')
        expect(peer.sent).toHaveLength(1)
        expect(users.listNamed()).toHaveLength(0)
      }
    })
  })

  it('offers a connection key, and uses it once the client has accepted it', () => {
    const { peer } = connect()
    router.handleMessage(
      peer,
      msg({ request: { requestType: RequestType.SetUserPublicKey, byteData: Buffer.alloc(4) } })
    )
    expect(peer.offeredKeys).toBe(1)
    expect(peer.encrypted).toBe(false)
    router.handleMessage(
      peer,
      msg({ response: { responseType: portochat.Response.ResponseType.ServerKeyAccepted } })
    )
    expect(peer.encrypted).toBe(true)
  })

  it('ignores everything but requests for logging in without a name, and sends such clients nothing', () => {
    const { peer } = connect()
    const alice = connectAndName('alice')
    join(alice.peer, '#general')
    peer.take()
    request(peer, RequestType.UserList)
    request(peer, RequestType.ChannelList)
    join(peer, '#general')
    router.handleMessage(peer, msg({ openDirectGroup: { userId: alice.user.id } }))
    expect(peer.sent).toEqual([])
    expect(channels.getUsersInChannel('#general')).toEqual([alice.user.id])
  })

  it('enforces the same name limits as the Java app', () => {
    const { peer } = connect()
    for (const name of ['', 'x'.repeat(MAX_NICKNAME_LENGTH + 1)]) {
      expect(request(peer, RequestType.SetUserName, name)?.errorMessage?.errorType).toBe(
        ErrorType.InvalidUserName
      )
    }
    const longest = 'x'.repeat(MAX_NICKNAME_LENGTH)
    expect(request(peer, RequestType.SetUserName, longest)?.notification?.userNameSet?.name).toBe(longest)
    for (const name of ['', '#'.repeat(MAX_CHANNEL_NAME_LENGTH + 1)]) {
      expect(request(peer, RequestType.ChannelJoin, name)?.errorMessage?.errorType).toBe(
        ErrorType.InvalidChannelName
      )
    }
  })

  it('sets a username and broadcasts connection status to existing users', () => {
    const alice = connectAndName('alice')
    const { peer: bobPeer } = connect()

    alice.peer.sent.length = 0
    router.handleMessage(
      bobPeer,
      msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'bob' } } })
    )

    expect(bobPeer.last()?.notification?.userNameSet?.name).toBe('bob')
    const statusMsg = alice.peer.sent.find((m) => m.notification?.userConnectionStatus)
    expect(statusMsg?.notification?.userConnectionStatus?.user?.name).toBe('bob')
    expect(statusMsg?.notification?.userConnectionStatus?.connected).toBe(true)
  })

  it('tells others about a rename as if the user had reconnected, and about its channels again', () => {
    const alice = connectAndName('alice')
    const bob = connectAndName('bob')
    join(alice.peer, '#general')
    join(bob.peer, '#general')
    alice.peer.sent.length = 0

    router.handleMessage(
      bob.peer,
      msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'bobby' } } })
    )

    expect(bob.peer.last()?.notification?.userNameSet?.name).toBe('bobby')
    const statuses = alice.peer.sent.map((m) => m.notification?.userConnectionStatus)
    expect(statuses[0]).toEqual({ user: { id: bob.user.id, name: 'bob' }, connected: false })
    expect(statuses[1]).toEqual({ user: { id: bob.user.id, name: 'bobby' }, connected: true })
    expect(alice.peer.sent[2]?.notification?.channelJoin).toEqual({
      channel: '#general',
      userId: bob.user.id
    })
  })

  it('rejects a duplicate username with UserNameInUse and does not broadcast', () => {
    connectAndName('alice')
    const { peer: bobPeer } = connect()

    router.handleMessage(
      bobPeer,
      msg({
        request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'alice' } }
      })
    )

    expect(bobPeer.last()?.errorMessage?.errorType).toBe(ErrorType.UserNameInUse)
    expect(users.isNameInUse('alice')).toBe(true)
    expect(users.listNamed()).toHaveLength(1)
  })

  it('creates a channel implicitly on first join and broadcasts ChannelAdded to everyone', () => {
    const alice = connectAndName('alice')
    const bob = connectAndName('bob')

    router.handleMessage(
      alice.peer,
      msg({
        request: {
          requestType: RequestType.ChannelJoin,
          stringRequestData: { value: '#general' }
        }
      })
    )

    expect(channels.channelExists('#general')).toBe(true)
    const added = bob.peer.sent.find((m) => m.notification?.channelAdded)
    expect(added?.notification?.channelAdded?.channel).toBe('#general')
    expect(added?.notification?.channelAdded?.creatorId).toBe(alice.user.id)
  })

  it('notifies existing channel members (not the joiner) when a second user joins', () => {
    const alice = connectAndName('alice')
    const bob = connectAndName('bob')
    router.handleMessage(
      alice.peer,
      msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
    )
    alice.peer.sent.length = 0
    bob.peer.sent.length = 0

    router.handleMessage(
      bob.peer,
      msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
    )

    const aliceJoinNotice = alice.peer.sent.find((m) => m.notification?.channelJoin)
    expect(aliceJoinNotice?.notification?.channelJoin?.userId).toBe(bob.user.id)
    expect(bob.peer.sent.find((m) => m.notification?.channelJoin)).toBeUndefined()
  })

  it('tears down a channel and broadcasts ChannelRemoved when the last member parts', () => {
    const alice = connectAndName('alice')
    const bob = connectAndName('bob')
    router.handleMessage(
      alice.peer,
      msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
    )
    bob.peer.sent.length = 0

    router.handleMessage(
      alice.peer,
      msg({ notification: { channelPart: { channel: '#general' } } })
    )

    expect(channels.channelExists('#general')).toBe(false)
    const removed = bob.peer.sent.find((m) => m.notification?.channelRemoved)
    expect(removed?.notification?.channelRemoved?.channel).toBe('#general')
  })

  it('broadcasts ChannelPart (not ChannelRemoved) when other members remain', () => {
    const alice = connectAndName('alice')
    const bob = connectAndName('bob')
    for (const p of [alice.peer, bob.peer]) {
      router.handleMessage(
        p,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )
    }
    bob.peer.sent.length = 0

    router.handleMessage(alice.peer, msg({ notification: { channelPart: { channel: '#general' } } }))

    expect(channels.channelExists('#general')).toBe(true)
    expect(channels.isUserInChannel('#general', alice.user.id)).toBe(false)
    const part = bob.peer.sent.find((m) => m.notification?.channelPart)
    expect(part?.notification?.channelPart?.userId).toBe(alice.user.id)
  })

  it('reports the missing user for a direct message or conversation', () => {
    const alice = connectAndName('alice')
    const attempts = [
      msg({ chatMessage: { destinationId: 'nobody', isChannel: false } }),
      msg({ openDirectGroup: { userId: 'nobody' } })
    ]
    for (const attempt of attempts) {
      alice.peer.take()
      router.handleMessage(alice.peer, attempt)
      expect(alice.peer.sent).toEqual([
        { notification: { userDoesNotExist: { user: { id: 'nobody' } } } }
      ])
    }
  })

  it('reports a channel that does not exist', () => {
    const alice = connectAndName('alice')
    router.handleMessage(alice.peer, msg({ chatMessage: { destinationId: '#nope', isChannel: true } }))
    expect(alice.peer.last()?.errorMessage?.errorType).toBe(ErrorType.ChannelDoesNotExist)
    request(alice.peer, RequestType.ChannelUserList, '#nope')
    expect(alice.peer.last()?.errorMessage?.errorType).toBe(ErrorType.ChannelDoesNotExist)
  })

  it('cleans up channels and broadcasts disconnect status on handleDisconnect', () => {
    const alice = connectAndName('alice')
    const bob = connectAndName('bob')
    router.handleMessage(
      alice.peer,
      msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
    )
    bob.peer.sent.length = 0

    router.handleDisconnect(alice.peer)

    expect(channels.channelExists('#general')).toBe(false)
    const status = bob.peer.sent.find((m) => m.notification?.userConnectionStatus)
    expect(status?.notification?.userConnectionStatus?.connected).toBe(false)
    expect(status?.notification?.userConnectionStatus?.user?.name).toBe('alice')
  })

  describe('join password', () => {
    it('accepts any (or no) password when the server has none set', () => {
      const { peer } = connect()
      router.handleMessage(
        peer,
        msg({ request: { requestType: RequestType.SetJoinPassword, stringRequestData: { value: '' } } })
      )
      expect(peer.last()?.notification?.passwordAccepted).toBeDefined()

      router.handleMessage(
        peer,
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'alice' } } })
      )
      expect(peer.last()?.notification?.userNameSet?.name).toBe('alice')
    })

    it('accepts SetUserName only after a matching SetJoinPassword', () => {
      router.setPassword('hunter2')
      const { peer } = connect()

      router.handleMessage(
        peer,
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'alice' } } })
      )
      expect(peer.last()?.errorMessage?.errorType).toBe(ErrorType.IncorrectPassword)

      router.handleMessage(
        peer,
        msg({
          request: { requestType: RequestType.SetJoinPassword, stringRequestData: { value: 'hunter2' } }
        })
      )
      expect(peer.last()?.notification?.passwordAccepted).toBeDefined()

      router.handleMessage(
        peer,
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'alice' } } })
      )
      expect(peer.last()?.notification?.userNameSet?.name).toBe('alice')
    })

    it('rejects a wrong password and never registers the user', () => {
      router.setPassword('hunter2')
      const { peer } = connect()

      router.handleMessage(
        peer,
        msg({
          request: { requestType: RequestType.SetJoinPassword, stringRequestData: { value: 'wrong' } }
        })
      )
      expect(peer.last()?.errorMessage?.errorType).toBe(ErrorType.IncorrectPassword)

      router.handleMessage(
        peer,
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'alice' } } })
      )
      expect(peer.last()?.errorMessage?.errorType).toBe(ErrorType.IncorrectPassword)
      expect(users.isNameInUse('alice')).toBe(false)
    })

    it('tells a Java client, which cannot send a password, that it is not compatible', () => {
      router.setPassword('hunter2')
      const { peer } = connect(0)
      request(peer, RequestType.SetUserName, 'alice')
      expect(peer.last()?.errorMessage?.errorType).toBe(ErrorType.IncompatibleVersion)
      expect(peer.closed).toBe(true)
    })

    it('a live password change only gates future joins — an already-connected user is not kicked or re-challenged', () => {
      const alice = connectAndName('alice') // joined while there was no password
      router.setPassword('hunter2')

      // alice can keep chatting without ever submitting the new password.
      router.handleMessage(
        alice.peer,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )
      expect(channels.isUserInChannel('#general', alice.user.id)).toBe(true)

      // A new joiner, meanwhile, is gated by it.
      const { peer: bobPeer } = connect()
      router.handleMessage(
        bobPeer,
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'bob' } } })
      )
      expect(bobPeer.last()?.errorMessage?.errorType).toBe(ErrorType.IncorrectPassword)
    })

    it('clearing the password (empty string) removes the gate again', () => {
      router.setPassword('hunter2')
      router.setPassword('')
      const { peer } = connect()

      router.handleMessage(
        peer,
        msg({ request: { requestType: RequestType.SetUserName, stringRequestData: { value: 'alice' } } })
      )
      expect(peer.last()?.notification?.userNameSet?.name).toBe('alice')
    })
  })

  describe('channel topics (creator-only)', () => {
    it('lists channels with their creator and topic', () => {
      const alice = connectAndName('alice')
      join(alice.peer, '#general')
      router.handleMessage(alice.peer, msg({ channelTopic: { channel: '#general', topic: 'hi' } }))
      expect(request(alice.peer, RequestType.ChannelList)?.channelList).toEqual({
        channels: { values: ['#general'] },
        channelMeta: [{ channel: '#general', creatorId: alice.user.id, topic: 'hi' }]
      })
    })

    it('lets the creator set the topic and broadcasts it to everyone', () => {
      const alice = connectAndName('alice')
      const bob = connectAndName('bob')
      router.handleMessage(
        alice.peer,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )
      bob.peer.sent.length = 0

      router.handleMessage(alice.peer, msg({ channelTopic: { channel: '#general', topic: 'chat about stuff' } }))

      expect(channels.get('#general')?.topic).toBe('chat about stuff')
      const received = bob.peer.sent.find((m) => m.channelTopic)
      expect(received?.channelTopic?.topic).toBe('chat about stuff')
    })

    it('rejects a topic change from a non-creator member', () => {
      const alice = connectAndName('alice')
      const bob = connectAndName('bob')
      router.handleMessage(
        alice.peer,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )
      router.handleMessage(
        bob.peer,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )

      router.handleMessage(bob.peer, msg({ channelTopic: { channel: '#general', topic: 'sneaky' } }))

      expect(bob.peer.last()?.errorMessage?.errorType).toBe(ErrorType.NotAuthorized)
      expect(channels.get('#general')?.topic).toBe('')
    })

    it('rejects a topic change for a channel that does not exist', () => {
      const alice = connectAndName('alice')

      router.handleMessage(alice.peer, msg({ channelTopic: { channel: '#nope', topic: 'x' } }))

      expect(alice.peer.last()?.errorMessage?.errorType).toBe(ErrorType.ChannelDoesNotExist)
    })

    it('a fresh creator can set the topic after the channel is torn down and recreated', () => {
      const alice = connectAndName('alice')
      router.handleMessage(
        alice.peer,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )
      router.handleMessage(alice.peer, msg({ notification: { channelPart: { channel: '#general' } } }))
      expect(channels.channelExists('#general')).toBe(false)

      const bob = connectAndName('bob')
      router.handleMessage(
        bob.peer,
        msg({ request: { requestType: RequestType.ChannelJoin, stringRequestData: { value: '#general' } } })
      )

      // alice was the original creator but the channel was torn down; bob
      // (the new creator) should now be the one authorized to set the topic.
      router.handleMessage(alice.peer, msg({ channelTopic: { channel: '#general', topic: 'nope' } }))
      expect(alice.peer.last()?.errorMessage?.errorType).toBe(ErrorType.NotAuthorized)

      router.handleMessage(bob.peer, msg({ channelTopic: { channel: '#general', topic: 'bobs topic' } }))
      expect(channels.get('#general')?.topic).toBe('bobs topic')
    })
  })
})
