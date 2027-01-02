import { describe, expect, it } from 'vitest'
import type { ChatMessageDto, UserDto } from '@shared/protocolTypes'
import { reducer } from './reducer'
import { conversationKey, initialState, isInfoLine, type AppState } from './types'

function baseState(overrides: Partial<AppState> = {}): AppState {
  return { ...initialState, myUserId: 'me', phase: 'chat', connection: 'connected', ...overrides }
}

function userDto(overrides: Partial<UserDto> = {}): UserDto {
  return { id: 'u1', name: 'mike', ...overrides }
}

function msg(overrides: Partial<ChatMessageDto> = {}): ChatMessageDto {
  return {
    clientMessageId: 'm1',
    senderId: 'other',
    senderName: 'other',
    destinationId: '#general',
    isChannel: true,
    isAction: false,
    message: 'hi',
    timestamp: Date.now(),
    ...overrides
  }
}

describe('unread tracking', () => {
  it('increments unread and sets the divider on the first unread message for a conversation that is not open', () => {
    const state = baseState()
    const next = reducer(state, { type: 'CHAT_MESSAGE', message: msg({ clientMessageId: 'm1' }) })

    const key = conversationKey({ type: 'channel', name: '#general' })
    expect(next.unreadCounts[key]).toBe(1)
    expect(next.firstUnreadMessageId[key]).toBe('m1')
  })

  it('does not move the divider to a later message once one unread message has already set it', () => {
    let state = baseState()
    state = reducer(state, { type: 'CHAT_MESSAGE', message: msg({ clientMessageId: 'm1' }) })
    state = reducer(state, { type: 'CHAT_MESSAGE', message: msg({ clientMessageId: 'm2' }) })

    const key = conversationKey({ type: 'channel', name: '#general' })
    expect(state.unreadCounts[key]).toBe(2)
    expect(state.firstUnreadMessageId[key]).toBe('m1')
  })

  it('does not count a message as unread while its conversation is the focused, active one', () => {
    const state = baseState({
      activeConversation: { type: 'channel', name: '#general' },
      windowFocused: true
    })
    const next = reducer(state, { type: 'CHAT_MESSAGE', message: msg() })

    const key = conversationKey({ type: 'channel', name: '#general' })
    expect(next.unreadCounts[key] ?? 0).toBe(0)
    expect(next.firstUnreadMessageId[key]).toBeUndefined()
  })

  it('does count a message as unread when the conversation is active but the window is unfocused', () => {
    const state = baseState({
      activeConversation: { type: 'channel', name: '#general' },
      windowFocused: false
    })
    const next = reducer(state, { type: 'CHAT_MESSAGE', message: msg() })

    const key = conversationKey({ type: 'channel', name: '#general' })
    expect(next.unreadCounts[key]).toBe(1)
  })

  it('regaining window focus clears unread for the currently active conversation', () => {
    let state = baseState({
      activeConversation: { type: 'channel', name: '#general' },
      windowFocused: false
    })
    state = reducer(state, { type: 'CHAT_MESSAGE', message: msg() })
    const key = conversationKey({ type: 'channel', name: '#general' })
    expect(state.unreadCounts[key]).toBe(1)

    state = reducer(state, { type: 'WINDOW_FOCUS_CHANGED', focused: true })
    expect(state.unreadCounts[key] ?? 0).toBe(0)
  })

  it('opening a conversation clears its unread badge but keeps its divider, and clears the divider of the one left behind', () => {
    let state = baseState()
    state = reducer(state, { type: 'CHAT_MESSAGE', message: msg({ clientMessageId: 'm1' }) })
    const generalKey = conversationKey({ type: 'channel', name: '#general' })
    expect(state.unreadCounts[generalKey]).toBe(1)

    // Open #general: badge clears, divider (from before opening) stays.
    state = reducer(state, { type: 'OPEN_CONVERSATION', ref: { type: 'channel', name: '#general' } })
    expect(state.unreadCounts[generalKey] ?? 0).toBe(0)
    expect(state.firstUnreadMessageId[generalKey]).toBe('m1')

    // Navigate away to a different conversation: #general's divider is dropped.
    state = reducer(state, { type: 'OPEN_CONVERSATION', ref: { type: 'dm', userId: 'other' } })
    expect(state.firstUnreadMessageId[generalKey]).toBeUndefined()
  })
})

describe('reconnect', () => {
  it('remembers connection info so a later unexpected drop can be retried without re-prompting', () => {
    const state = baseState()
    const next = reducer(state, {
      type: 'SET_CONNECTION_INFO',
      host: '192.168.1.5',
      port: 3456,
      password: 'hunter2'
    })
    expect(next.connectionInfo).toEqual({ host: '192.168.1.5', port: 3456, password: 'hunter2' })
  })

  it('tracks reconnect attempts and clears back to idle on success', () => {
    let state = baseState()
    state = reducer(state, { type: 'RECONNECT_STATUS', status: 'reconnecting', attempt: 2 })
    expect(state.reconnectStatus).toBe('reconnecting')
    expect(state.reconnectAttempt).toBe(2)

    state = reducer(state, { type: 'RECONNECT_STATUS', status: 'idle', attempt: 0 })
    expect(state.reconnectStatus).toBe('idle')
    expect(state.reconnectAttempt).toBe(0)
  })

  it('MANUAL_RECONNECT bumps a nonce the store watches to kick off a fresh attempt', () => {
    const state = baseState({ reconnectNonce: 0 })
    const next = reducer(state, { type: 'MANUAL_RECONNECT' })
    expect(next.reconnectNonce).toBe(1)
  })

  it('RESET_SESSION (an intentional disconnect) clears connection info and reconnect state', () => {
    const state = baseState({
      connectionInfo: { host: 'x', port: 1, password: '' },
      reconnectStatus: 'exhausted',
      reconnectAttempt: 5
    })
    const next = reducer(state, { type: 'RESET_SESSION' })
    expect(next.connectionInfo).toBeNull()
    expect(next.reconnectStatus).toBe('idle')
    expect(next.reconnectAttempt).toBe(0)
    expect(next.phase).toBe('launch')
  })

  it('RESET_ROSTER clears stale users/channels from before a reconnect (e.g. a server restart wiping its own registry) without touching message history', () => {
    const state = baseState({
      users: { u1: userDto({ id: 'u1' }) },
      offlineUserIds: { u1: true },
      hiddenUserIds: { u0: true },
      channels: { '#general': { name: '#general', creatorId: 'u1', topic: '' } },
      channelMembers: { '#general': ['u1'] },
      messages: { 'channel:#general': [msg({ senderId: 'u1' })] }
    })
    const next = reducer(state, { type: 'RESET_ROSTER' })
    expect(next.users).toEqual({})
    expect(next.offlineUserIds).toEqual({})
    expect(next.hiddenUserIds).toEqual({})
    expect(next.channels).toEqual({})
    expect(next.channelMembers).toEqual({})
    // Not wiped — only the roster
    expect(next.messages['channel:#general']).toHaveLength(1)
  })
})

describe('user connection status', () => {
  it('tracks a disconnected user as offline without dropping them from the list', () => {
    const state = baseState({ users: { u1: userDto({ id: 'u1' }) } })
    const next = reducer(state, {
      type: 'USER_CONNECTION_STATUS',
      event: { user: userDto({ id: 'u1' }), connected: false }
    })
    expect(next.users['u1']).toBeDefined()
    expect(next.offlineUserIds['u1']).toBe(true)
  })

  it('reconnecting under a new id hides the old entry from the DM list, without deleting it (a conversation with it may still be open)', () => {
    let state = baseState({ users: { u1: userDto({ id: 'u1', name: 'mike' }) } })
    state = reducer(state, {
      type: 'USER_CONNECTION_STATUS',
      event: { user: userDto({ id: 'u1', name: 'mike' }), connected: false }
    })
    expect(state.offlineUserIds['u1']).toBe(true)

    // Server restart: same person reconnects and gets a fresh id.
    const next = reducer(state, {
      type: 'USER_CONNECTION_STATUS',
      event: { user: userDto({ id: 'u2', name: 'mike' }), connected: true }
    })
    // Still resolvable, just no longer offline and now flagged hidden so the DM
    // sidebar (which filters on hiddenUserIds) doesn't show it.
    expect(next.users['u1']).toBeDefined()
    expect(next.offlineUserIds['u1']).toBeUndefined()
    expect(next.hiddenUserIds['u1']).toBe(true)
    expect(next.users['u2']).toBeDefined()
    expect(next.offlineUserIds['u2']).toBeUndefined()
    expect(next.hiddenUserIds['u2']).toBeUndefined()
  })

  it('does not touch a same-named entry that is still online (server already guarantees uniqueness, so this should never happen, but stay conservative)', () => {
    const state = baseState({ users: { u1: userDto({ id: 'u1', name: 'mike' }) } })
    const next = reducer(state, {
      type: 'USER_CONNECTION_STATUS',
      event: { user: userDto({ id: 'u2', name: 'mike' }), connected: true }
    })
    expect(next.users['u1']).toBeDefined()
    expect(next.users['u2']).toBeDefined()
  })
})

describe('leaving a channel', () => {
  it('removes the local user from that channel\'s member cache (the server never echoes our own part back to us)', () => {
    const state = baseState({ channelMembers: { '#general': ['me', 'other'] } })
    const next = reducer(state, { type: 'CLOSE_CONVERSATION', ref: { type: 'channel', name: '#general' } })

    expect(next.channelMembers['#general']).toEqual(['other'])
  })

  it('leaves other channels\' member lists untouched', () => {
    const state = baseState({
      channelMembers: { '#general': ['me', 'other'], '#random': ['me', 'someone-else'] }
    })
    const next = reducer(state, { type: 'CLOSE_CONVERSATION', ref: { type: 'channel', name: '#general' } })

    expect(next.channelMembers['#random']).toEqual(['me', 'someone-else'])
  })
})

describe('encryption state', () => {
  it('replaces all statuses, keyed by conversation, and the users with changed keys', () => {
    let state = baseState({ encryptionStatuses: { 'channel:#old': 'encrypted' } })
    state = reducer(state, {
      type: 'ENCRYPTION_STATE',
      event: {
        statuses: [
          { destinationId: '#general', isChannel: true, status: 'encrypted' },
          { destinationId: 'u1', isChannel: false, status: 'blocked' }
        ],
        usersWithChangedKeys: ['mike']
      }
    })
    expect(state.encryptionStatuses).toEqual({ 'channel:#general': 'encrypted', 'dm:u1': 'blocked' })
    expect(state.usersWithChangedKeys).toEqual(['mike'])
  })
})

describe('nickname result', () => {
  it('shows the given reason, or that the name is taken', () => {
    const taken = reducer(baseState(), { type: 'NAME_RESULT', success: false, name: 'mike' })
    expect(taken.nameError).toBe('"mike" is already taken.')
    const invalid = reducer(baseState(), { type: 'NAME_RESULT', success: false, name: '', error: 'Too long.' })
    expect(invalid.nameError).toBe('Too long.')
  })
})

describe('info lines', () => {
  const key = conversationKey({ type: 'channel', name: '#general' })
  const inChannel = (): AppState =>
    baseState({
      users: { me: userDto({ id: 'me', name: 'me' }), u1: userDto() },
      channelMembers: { '#general': ['me'] },
      openConversations: [{ type: 'channel', name: '#general' }]
    })
  const joinPart = (state: AppState, userId: string, joined: boolean, disconnected = false): AppState =>
    reducer(state, {
      type: 'CHANNEL_JOIN_PART',
      event: { channel: '#general', userId, joined, disconnected },
      timestamp: 1
    })
  const texts = (state: AppState): string[] =>
    (state.messages[key] ?? []).map((line) => (isInfoLine(line) ? line.text : line.message))

  it('shows who joins, leaves and disconnects, without counting it as unread', () => {
    let state = joinPart(inChannel(), 'u1', true)
    state = joinPart(state, 'u1', false)
    state = joinPart(state, 'u1', true)
    state = joinPart(state, 'u1', false, true)
    expect(texts(state)).toEqual([
      'mike has joined the channel',
      'mike has left the channel',
      'mike has joined the channel',
      'mike has disconnected from the server'
    ])
    expect(new Set(state.messages[key]!.map((line) => isInfoLine(line) && line.infoId)).size).toBe(4)
    expect(state.channelMembers['#general']).toEqual(['me'])
    expect(state.unreadCounts).toEqual({})
  })

  it('shows nothing if nothing changed, for ourselves, or for a channel that is not open', () => {
    expect(texts(joinPart(inChannel(), 'u1', false))).toEqual([])
    expect(texts(joinPart({ ...inChannel(), channelMembers: {} }, 'me', true))).toEqual([])
    expect(texts(joinPart({ ...inChannel(), openConversations: [] }, 'u1', true))).toEqual([])
  })

  it('can be added to any conversation', () => {
    const state = reducer(baseState(), { type: 'INFO_LINE', key, text: 'Unknown command: /x', timestamp: 1 })
    expect(texts(state)).toEqual(['Unknown command: /x'])
  })
})
