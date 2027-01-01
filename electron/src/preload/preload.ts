import { contextBridge, ipcRenderer } from 'electron'
import { IPC_EVENT, IPC_INVOKE, type PortochatApi } from '@shared/ipc-contract'
import type {
  AppConfig,
  ChannelDto,
  ChannelJoinPartEvent,
  ChannelTopicChangedEvent,
  ChatMessageDto,
  ConnectionStatusEvent,
  EncryptionStateEvent,
  ErrorEvent,
  IdentityEvent,
  NameResultEvent,
  SendMessageParams,
  UserConnectionStatusEvent,
  UserDto
} from '@shared/protocolTypes'

// This file must stay a thin pass-through: every call below is either a
// direct ipcRenderer.invoke (request/response) or an ipcRenderer.on
// subscription returning an unsubscribe function. No networking, no crypto,
// no state — all of that lives in the main process.

function subscribe<T>(channel: string, cb: (payload: T) => void): () => void {
  const listener = (_event: Electron.IpcRendererEvent, payload: T): void => cb(payload)
  ipcRenderer.on(channel, listener)
  return () => ipcRenderer.removeListener(channel, listener)
}

/** Electron puts text about IPC in front of errors, which users shouldn't see. */
function rethrowOriginal(err: Error): never {
  throw new Error(err.message.replace(/^Error invoking remote method '[^']*': (Error: )?/, ''))
}

const api: PortochatApi = {
  capabilities: { canHost: true },

  getConfig: () => ipcRenderer.invoke(IPC_INVOKE.getConfig),
  setConfig: (patch: Partial<AppConfig>) => ipcRenderer.invoke(IPC_INVOKE.setConfig, patch),

  hostStart: (port: number, password?: string) =>
    ipcRenderer.invoke(IPC_INVOKE.hostStart, port, password).catch(rethrowOriginal),
  hostStop: () => ipcRenderer.invoke(IPC_INVOKE.hostStop),
  hostSetPassword: (password: string) => ipcRenderer.invoke(IPC_INVOKE.hostSetPassword, password),

  clientConnect: (host: string, port: number, password: string) =>
    ipcRenderer.invoke(IPC_INVOKE.clientConnect, host, port, password).catch(rethrowOriginal),
  clientDisconnect: () => ipcRenderer.invoke(IPC_INVOKE.clientDisconnect),

  sendMessage: (params: SendMessageParams) => ipcRenderer.invoke(IPC_INVOKE.sendMessage, params),
  joinChannel: (name: string) => ipcRenderer.invoke(IPC_INVOKE.joinChannel, name),
  partChannel: (name: string) => ipcRenderer.invoke(IPC_INVOKE.partChannel, name),
  requestChannelList: () => ipcRenderer.invoke(IPC_INVOKE.requestChannelList),
  setNickname: (name: string) => ipcRenderer.invoke(IPC_INVOKE.setNickname, name),
  setChannelTopic: (channel: string, topic: string) =>
    ipcRenderer.invoke(IPC_INVOKE.setChannelTopic, channel, topic),

  getUserKeys: (userName: string) => ipcRenderer.invoke(IPC_INVOKE.getUserKeys, userName),
  acceptUserKey: (userName: string, key: string) =>
    ipcRenderer.invoke(IPC_INVOKE.acceptUserKey, userName, key),

  setUnreadBadge: (count: number) => ipcRenderer.invoke(IPC_INVOKE.setUnreadBadge, count),
  openExternalLink: (url: string) => ipcRenderer.invoke(IPC_INVOKE.openExternalLink, url),

  onConnectionStatus: (cb: (e: ConnectionStatusEvent) => void) =>
    subscribe(IPC_EVENT.connectionStatus, cb),
  onIdentity: (cb: (e: IdentityEvent) => void) => subscribe(IPC_EVENT.identity, cb),
  onChatMessage: (cb: (m: ChatMessageDto) => void) => subscribe(IPC_EVENT.chatMessage, cb),
  onChannelList: (cb: (channels: ChannelDto[]) => void) => subscribe(IPC_EVENT.channelList, cb),
  onChannelAdded: (cb: (c: ChannelDto) => void) => subscribe(IPC_EVENT.channelAdded, cb),
  onChannelRemoved: (cb: (name: string) => void) => subscribe(IPC_EVENT.channelRemoved, cb),
  onChannelJoinPart: (cb: (e: ChannelJoinPartEvent) => void) =>
    subscribe(IPC_EVENT.channelJoinPart, cb),
  onChannelTopicChanged: (cb: (e: ChannelTopicChangedEvent) => void) =>
    subscribe(IPC_EVENT.channelTopicChanged, cb),
  onUserList: (cb: (users: UserDto[], channel?: string) => void) =>
    subscribe<[UserDto[], string | undefined]>(IPC_EVENT.userList, ([users, channel]) =>
      cb(users, channel)
    ),
  onUserConnectionStatus: (cb: (e: UserConnectionStatusEvent) => void) =>
    subscribe(IPC_EVENT.userConnectionStatus, cb),
  onNameResult: (cb: (e: NameResultEvent) => void) => subscribe(IPC_EVENT.nameResult, cb),
  onError: (cb: (e: ErrorEvent) => void) => subscribe(IPC_EVENT.errorGeneric, cb),
  onEncryptionState: (cb: (e: EncryptionStateEvent) => void) =>
    subscribe(IPC_EVENT.encryptionState, cb)
}

contextBridge.exposeInMainWorld('portochat', api)
