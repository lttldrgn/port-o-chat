import { join } from 'node:path'
import { app, BrowserWindow, ipcMain, nativeImage, shell } from 'electron'
import { IPC_INVOKE, IPC_EVENT } from '@shared/ipc-contract'
import type {
  AppConfig,
  ConnectResult,
  HostStartResult,
  SendMessageParams,
  UserKeysDto
} from '@shared/protocolTypes'
import { ChatController } from '@core/chatController'
import { FileKeyStorage } from '../config/keyStorage'
import { loadConfig, saveConfigPatch } from '../config/settings'
import { HostServer } from '../net/hostServer'
import { getLanIPv4Addresses } from '../net/lanAddresses'
import { TcpClient } from '../net/tcpClient'
import { solidCircleDot } from '../util/badgeIcon'

// out/main/index.js (this bundled file) sits alongside out/web/ once
// `npm run build:web` has run — see out/preload, out/renderer for the same
// sibling-directory pattern used elsewhere in this file's neighbors.
const WEB_ROOT = join(__dirname, '../web')

/**
 * Thin Electron-specific adapter: the BrowserWindow/IPC bridge, the
 * host-mode server, and OS integration (taskbar badge, external link
 * opening). All chat and encryption policy lives in ChatController
 * (src/core), shared with the browser build — this class just wires it to
 * IPC instead of an in-page event bus. It always connects over TCP, which
 * works for servers of this app and of the Java app.
 */
export class SessionController {
  private window: BrowserWindow | null = null
  private hostServer: HostServer | null = null
  private overlayIconCache = new Map<number, Electron.NativeImage>()

  private readonly chat = new ChatController({
    // The folder of the Java app, so that a user has the same key in both
    keyStorage: new FileKeyStorage(join(app.getPath('home'), '.port-o-chat')),
    createTransport: () => new TcpClient(),
    emit: (channel, payload) => this.send(channel, payload)
  })

  attachWindow(win: BrowserWindow): void {
    this.window = win
  }

  shutdown(): void {
    this.chat.disconnect()
    this.hostServer?.close()
  }

  private send<T>(channel: string, payload: T): void {
    if (!this.window || this.window.isDestroyed()) return
    this.window.webContents.send(channel, payload)
  }

  // ---- config -------------------------------------------------------------

  getConfig(): AppConfig {
    return loadConfig()
  }

  setConfig(patch: Partial<AppConfig>): void {
    saveConfigPatch(patch)
  }

  // ---- host -----------------------------------------------------------------

  async hostStart(port: number, password?: string): Promise<HostStartResult> {
    if (this.hostServer) {
      throw new Error('A server is already running in this app instance')
    }
    const server = new HostServer({ webRoot: WEB_ROOT, password })
    const { port: boundPort } = await server.listen(port)
    this.hostServer = server
    return { port: boundPort, lanAddresses: getLanIPv4Addresses() }
  }

  hostStop(): void {
    this.hostServer?.close()
    this.hostServer = null
  }

  hostSetPassword(password: string): void {
    this.hostServer?.core.setPassword(password || null)
  }

  // ---- client ---------------------------------------------------------------

  async clientConnect(host: string, port: number, password: string): Promise<ConnectResult> {
    return this.chat.connect(host, port, password)
  }

  clientDisconnect(): void {
    this.chat.disconnect()
    this.hostServer?.close()
    this.hostServer = null
  }

  async sendMessage(params: SendMessageParams): Promise<void> {
    await this.chat.sendMessage(params)
  }

  joinChannel(name: string): void {
    this.chat.joinChannel(name)
  }

  partChannel(name: string): void {
    this.chat.partChannel(name)
  }

  requestChannelList(): void {
    this.chat.requestChannelList()
  }

  setNickname(name: string): void {
    this.chat.setNickname(name)
  }

  setChannelTopic(channel: string, topic: string): void {
    this.chat.setChannelTopic(channel, topic)
  }

  getUserKeys(userName: string): UserKeysDto {
    return this.chat.getUserKeys(userName)
  }

  acceptUserKey(userName: string, key: string): Promise<boolean> {
    return this.chat.acceptUserKey(userName, key)
  }

  // ---- window/OS integration ------------------------------------------------

  openExternalLink(url: string): void {
    // The renderer has already shown its own "open this link?" confirmation
    // before ever calling this — this is just the mechanism, not the
    // decision. Still validated here regardless, since this is the one
    // deliberate escape hatch in an otherwise fully locked-down renderer
    // (see main/index.ts's setWindowOpenHandler/will-navigate): only
    // http(s), never file:/javascript:/anything else a malicious peer
    // could try to smuggle into a message as a "link."
    if (!/^https?:\/\//i.test(url)) return
    void shell.openExternal(url)
  }

  setUnreadBadge(count: number): void {
    // macOS dock / some Linux DEs: a real numeric badge.
    app.setBadgeCount(count)

    // Windows has no equivalent OS-level API — draw a small taskbar overlay
    // dot instead (not the exact count; just "you have something unread").
    if (process.platform === 'win32' && this.window && !this.window.isDestroyed()) {
      if (count > 0) {
        let icon = this.overlayIconCache.get(1)
        if (!icon) {
          icon = nativeImage.createFromBuffer(solidCircleDot(16, 218, 55, 60))
          this.overlayIconCache.set(1, icon)
        }
        this.window.setOverlayIcon(icon, `${count} unread`)
      } else {
        this.window.setOverlayIcon(null, '')
      }
    }
  }
}

export function registerIpcHandlers(controller: SessionController): void {
  ipcMain.handle(IPC_INVOKE.getConfig, () => controller.getConfig())
  ipcMain.handle(IPC_INVOKE.setConfig, (_e, patch: AppConfig) => controller.setConfig(patch))

  ipcMain.handle(IPC_INVOKE.hostStart, (_e, port: number, password?: string) =>
    controller.hostStart(port, password)
  )
  ipcMain.handle(IPC_INVOKE.hostStop, () => controller.hostStop())
  ipcMain.handle(IPC_INVOKE.hostSetPassword, (_e, password: string) =>
    controller.hostSetPassword(password)
  )

  ipcMain.handle(IPC_INVOKE.clientConnect, (_e, host: string, port: number, password: string) =>
    controller.clientConnect(host, port, password)
  )
  ipcMain.handle(IPC_INVOKE.clientDisconnect, () => controller.clientDisconnect())

  ipcMain.handle(IPC_INVOKE.sendMessage, (_e, params: SendMessageParams) =>
    controller.sendMessage(params)
  )
  ipcMain.handle(IPC_INVOKE.joinChannel, (_e, name: string) => controller.joinChannel(name))
  ipcMain.handle(IPC_INVOKE.partChannel, (_e, name: string) => controller.partChannel(name))
  ipcMain.handle(IPC_INVOKE.requestChannelList, () => controller.requestChannelList())
  ipcMain.handle(IPC_INVOKE.setNickname, (_e, name: string) => controller.setNickname(name))
  ipcMain.handle(IPC_INVOKE.setChannelTopic, (_e, channel: string, topic: string) =>
    controller.setChannelTopic(channel, topic)
  )

  ipcMain.handle(IPC_INVOKE.getUserKeys, (_e, userName: string) => controller.getUserKeys(userName))
  ipcMain.handle(IPC_INVOKE.acceptUserKey, (_e, userName: string, key: string) =>
    controller.acceptUserKey(userName, key)
  )

  ipcMain.handle(IPC_INVOKE.setUnreadBadge, (_e, count: number) => controller.setUnreadBadge(count))
  ipcMain.handle(IPC_INVOKE.openExternalLink, (_e, url: string) => controller.openExternalLink(url))
}
