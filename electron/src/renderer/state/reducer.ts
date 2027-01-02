import type {
  ChannelDto,
  ChannelJoinPartEvent,
  ChatMessageDto,
  ConnectionStatusEvent,
  EncryptionStateEvent,
  UserConnectionStatusEvent,
  UserDto
} from '@shared/protocolTypes'
import {
  type AppState,
  type ChatLine,
  type ConversationRef,
  type Phase,
  type ReconnectStatus,
  conversationKey,
  conversationRefForMessage,
  initialState,
  isBeingActivelyViewed
} from './types'

export type Action =
  | { type: 'SET_PHASE'; phase: Phase }
  | { type: 'CONNECTION_STATUS'; event: ConnectionStatusEvent }
  | { type: 'SET_IDENTITY'; userId: string; nickname: string }
  | { type: 'HOST_INFO'; port: number; lanAddresses: string[] }
  | { type: 'USER_LIST'; users: UserDto[]; channel?: string }
  | { type: 'USER_CONNECTION_STATUS'; event: UserConnectionStatusEvent }
  | { type: 'CHANNEL_LIST'; channels: ChannelDto[] }
  | { type: 'CHANNEL_ADDED'; channel: ChannelDto }
  | { type: 'CHANNEL_REMOVED'; name: string }
  | { type: 'CHANNEL_JOIN_PART'; event: ChannelJoinPartEvent; timestamp: number }
  | { type: 'CHANNEL_TOPIC_CHANGED'; channel: string; topic: string }
  | { type: 'CHAT_MESSAGE'; message: ChatMessageDto }
  | { type: 'INFO_LINE'; key: string; text: string; timestamp: number }
  | { type: 'CLEAR_MESSAGES'; key: string }
  | { type: 'OPEN_CONVERSATION'; ref: ConversationRef }
  | { type: 'CLOSE_CONVERSATION'; ref: ConversationRef }
  | { type: 'DESELECT_CONVERSATION' }
  | { type: 'NAME_RESULT'; success: boolean; name: string; error?: string }
  | { type: 'SET_CONNECTION_INFO'; host: string; port: number; password: string }
  | { type: 'RECONNECT_STATUS'; status: ReconnectStatus; attempt: number }
  | { type: 'MANUAL_RECONNECT' }
  | { type: 'RESET_ROSTER' }
  | { type: 'GENERAL_ERROR'; message: string }
  | { type: 'CLEAR_GENERAL_ERROR' }
  | { type: 'ENCRYPTION_STATE'; event: EncryptionStateEvent }
  | { type: 'WINDOW_FOCUS_CHANGED'; focused: boolean }
  | { type: 'RESET_SESSION' }

function upsertOpenConversation(list: ConversationRef[], ref: ConversationRef): ConversationRef[] {
  const key = conversationKey(ref)
  if (list.some((c) => conversationKey(c) === key)) return list
  return [...list, ref]
}

function omitKey<T>(record: Record<string, T>, key: string): Record<string, T> {
  if (!(key in record)) return record
  const next = { ...record }
  delete next[key]
  return next
}

/** Adds a line that isn't a message. It doesn't count as unread. */
function addInfoLine(
  messages: AppState['messages'],
  key: string,
  text: string,
  timestamp: number
): AppState['messages'] {
  const lines: ChatLine[] = messages[key] ?? []
  // Lines are only ever removed all at once, so the position is unique
  return { ...messages, [key]: [...lines, { infoId: `info-${lines.length}`, text, timestamp }] }
}

function describeJoinPart(event: ChannelJoinPartEvent, name: string): string {
  let text = `${name} has left the channel`
  if (event.joined) text = `${name} has joined the channel`
  else if (event.disconnected) text = `${name} has disconnected from the server`
  return text
}

export function reducer(state: AppState, action: Action): AppState {
  switch (action.type) {
    case 'SET_PHASE':
      return { ...state, phase: action.phase }

    case 'CONNECTION_STATUS':
      // Deliberately does NOT transition to 'chat' here: a TCP connect
      // succeeding only means the socket is up, not that our nickname was
      // accepted. Advancing on that alone would drop a UserNameInUse
      // rejection into a black hole once the chat UI is already showing.
      // The 'chat' phase transition instead happens on NAME_RESULT success.
      return { ...state, connection: action.event.state, connectionError: action.event.error }

    case 'SET_IDENTITY':
      return { ...state, myUserId: action.userId, myNickname: action.nickname }

    case 'HOST_INFO':
      return { ...state, hostInfo: { port: action.port, lanAddresses: action.lanAddresses } }

    case 'USER_LIST': {
      const users = { ...state.users }
      for (const u of action.users) users[u.id] = u
      if (action.channel) {
        return {
          ...state,
          users,
          channelMembers: { ...state.channelMembers, [action.channel]: action.users.map((u) => u.id) }
        }
      }
      return { ...state, users }
    }

    case 'USER_CONNECTION_STATUS': {
      const incoming = action.event.user
      const users = { ...state.users }
      const offlineUserIds = { ...state.offlineUserIds }
      const hiddenUserIds = { ...state.hiddenUserIds }

      // User ids are per-connection, not per-person — reconnecting (e.g.
      // the server restarting) gets a brand-new id. The server only ever
      // lets one currently-connected user hold a given name at a time, so
      // if someone's coming online under a name we already have a
      // *different*, offline id for, that offline entry is a stale ghost
      // of this same person's previous connection — hide it from the DM
      // list instead of showing both an online and a "(disconnected)"
      // row for one person. Not deleted from `users`, since a direct
      // conversation with the old id may still be open.
      if (action.event.connected) {
        for (const [id, u] of Object.entries(users)) {
          if (id !== incoming.id && u.name === incoming.name && offlineUserIds[id]) {
            delete offlineUserIds[id]
            hiddenUserIds[id] = true
          }
        }
      }

      users[incoming.id] = incoming
      if (action.event.connected) delete offlineUserIds[incoming.id]
      else offlineUserIds[incoming.id] = true

      return { ...state, users, offlineUserIds, hiddenUserIds }
    }

    case 'CHANNEL_LIST': {
      const channels: AppState['channels'] = {}
      for (const c of action.channels) channels[c.name] = c
      return { ...state, channels }
    }

    case 'CHANNEL_ADDED':
      return { ...state, channels: { ...state.channels, [action.channel.name]: action.channel } }

    case 'CHANNEL_TOPIC_CHANGED': {
      const existing = state.channels[action.channel]
      if (!existing) return state
      return {
        ...state,
        channels: { ...state.channels, [action.channel]: { ...existing, topic: action.topic } }
      }
    }

    case 'CHANNEL_REMOVED': {
      const channels = { ...state.channels }
      delete channels[action.name]
      const channelMembers = { ...state.channelMembers }
      delete channelMembers[action.name]
      const openConversations = state.openConversations.filter(
        (c) => !(c.type === 'channel' && c.name === action.name)
      )
      const key = conversationKey({ type: 'channel', name: action.name })
      return {
        ...state,
        channels,
        channelMembers,
        openConversations,
        unreadCounts: omitKey(state.unreadCounts, key),
        firstUnreadMessageId: omitKey(state.firstUnreadMessageId, key)
      }
    }

    case 'CHANNEL_JOIN_PART': {
      const { channel, userId, joined } = action.event
      const current = state.channelMembers[channel] ?? []
      const changed = current.includes(userId) !== joined
      let members = current
      if (changed) members = joined ? [...current, userId] : current.filter((id) => id !== userId)

      const key = conversationKey({ type: 'channel', name: channel })
      const isOpen = state.openConversations.some((c) => conversationKey(c) === key)
      const name = state.users[userId]?.name
      // Only some servers tell us about ourselves, so never show that
      const showLine = changed && isOpen && !!name && userId !== state.myUserId
      return {
        ...state,
        channelMembers: { ...state.channelMembers, [channel]: members },
        messages: showLine
          ? addInfoLine(state.messages, key, describeJoinPart(action.event, name), action.timestamp)
          : state.messages
      }
    }

    case 'CHAT_MESSAGE': {
      const ref = conversationRefForMessage(action.message, state.myUserId)
      const key = conversationKey(ref)
      const existing = state.messages[key] ?? []
      const nextState: AppState = {
        ...state,
        messages: { ...state.messages, [key]: [...existing, action.message] },
        openConversations: upsertOpenConversation(state.openConversations, ref)
      }

      if (isBeingActivelyViewed(state, key)) return nextState

      const previousUnread = state.unreadCounts[key] ?? 0
      return {
        ...nextState,
        unreadCounts: { ...state.unreadCounts, [key]: previousUnread + 1 },
        firstUnreadMessageId:
          previousUnread === 0
            ? { ...state.firstUnreadMessageId, [key]: action.message.clientMessageId }
            : state.firstUnreadMessageId
      }
    }

    case 'INFO_LINE':
      return {
        ...state,
        messages: addInfoLine(state.messages, action.key, action.text, action.timestamp)
      }

    case 'CLEAR_MESSAGES':
      return { ...state, messages: { ...state.messages, [action.key]: [] } }

    case 'OPEN_CONVERSATION': {
      const newKey = conversationKey(action.ref)
      const previousKey = state.activeConversation ? conversationKey(state.activeConversation) : null
      return {
        ...state,
        openConversations: upsertOpenConversation(state.openConversations, action.ref),
        activeConversation: action.ref,
        // Reading it now — clear its unread badge immediately.
        unreadCounts: omitKey(state.unreadCounts, newKey),
        // Drop the divider from whatever we just navigated away from, so a
        // later re-visit with no new activity doesn't show a stale one; the
        // divider for the conversation we're entering (if any) stays put.
        firstUnreadMessageId:
          previousKey && previousKey !== newKey
            ? omitKey(state.firstUnreadMessageId, previousKey)
            : state.firstUnreadMessageId
      }
    }

    case 'CLOSE_CONVERSATION': {
      const key = conversationKey(action.ref)
      const openConversations = state.openConversations.filter((c) => conversationKey(c) !== key)
      const wasActive = state.activeConversation && conversationKey(state.activeConversation) === key
      // The server never echoes a ChannelPart back to the user who sent it
      // (same as the original Java server) — without this, our own
      // membership cache for this channel would keep listing ourselves as
      // a member after leaving, since nothing else ever corrects it.
      const channelMembers =
        action.ref.type === 'channel' && state.myUserId
          ? {
              ...state.channelMembers,
              [action.ref.name]: (state.channelMembers[action.ref.name] ?? []).filter(
                (id) => id !== state.myUserId
              )
            }
          : state.channelMembers
      return {
        ...state,
        openConversations,
        activeConversation: wasActive ? (openConversations[0] ?? null) : state.activeConversation,
        channelMembers,
        unreadCounts: omitKey(state.unreadCounts, key),
        firstUnreadMessageId: omitKey(state.firstUnreadMessageId, key)
      }
    }

    case 'DESELECT_CONVERSATION':
      // Mobile's "back to the list" — unlike CLOSE_CONVERSATION this
      // doesn't leave the channel or drop it from openConversations, it
      // just stops treating it as actively viewed (so new messages count
      // as unread again, same as backgrounding the window).
      return { ...state, activeConversation: null }

    case 'NAME_RESULT':
      return {
        ...state,
        myNickname: action.success ? action.name : state.myNickname,
        nameError: action.success ? null : (action.error ?? `"${action.name}" is already taken.`),
        phase: action.success ? 'chat' : state.phase
      }

    case 'SET_CONNECTION_INFO':
      return {
        ...state,
        connectionInfo: { host: action.host, port: action.port, password: action.password }
      }

    case 'RECONNECT_STATUS':
      return { ...state, reconnectStatus: action.status, reconnectAttempt: action.attempt }

    case 'MANUAL_RECONNECT':
      return { ...state, reconnectNonce: state.reconnectNonce + 1 }

    case 'RESET_ROSTER':
      // A full server restart wipes its whole user registry at once, with
      // no per-user disconnect broadcast for anyone (there's nobody left
      // server-side to send one) — without this, reconnecting would leave
      // every previously-known user's stale entry sitting around forever
      // looking online, alongside whatever fresh (different-id) entries
      // show up for the same people next: exactly the duplicate-user
      // report this fixes. Old messages keep their sender's name, which is
      // part of each message. Channels themselves are equally
      // invalidated (a restarted server's channel registry is just as
      // gone as its user one) — the reconnect loop follows this up with a
      // fresh channel-list request and rejoin pass regardless.
      return {
        ...state,
        users: {},
        offlineUserIds: {},
        hiddenUserIds: {},
        channels: {},
        channelMembers: {}
      }

    case 'GENERAL_ERROR':
      return { ...state, generalError: action.message }

    case 'CLEAR_GENERAL_ERROR':
      return { ...state, generalError: null }

    case 'ENCRYPTION_STATE': {
      const encryptionStatuses: AppState['encryptionStatuses'] = {}
      for (const { destinationId, isChannel, status } of action.event.statuses) {
        const ref: ConversationRef = isChannel
          ? { type: 'channel', name: destinationId }
          : { type: 'dm', userId: destinationId }
        encryptionStatuses[conversationKey(ref)] = status
      }
      return {
        ...state,
        encryptionStatuses,
        usersWithChangedKeys: action.event.usersWithChangedKeys
      }
    }

    case 'WINDOW_FOCUS_CHANGED': {
      if (!action.focused || !state.activeConversation) {
        return { ...state, windowFocused: action.focused }
      }
      // Regaining focus while a conversation is already open counts as
      // resuming reading it — clear its badge (the divider, if any, stays
      // until they navigate away, same as any other read-while-viewing).
      const key = conversationKey(state.activeConversation)
      return { ...state, windowFocused: true, unreadCounts: omitKey(state.unreadCounts, key) }
    }

    case 'RESET_SESSION':
      return { ...initialState, phase: 'launch' }

    default:
      return state
  }
}
