// OO 插件 SDK unload 注册守护（诊断 2026-11-24 回归锁）：
// vendored 的 v1/plugins.js（ONLYOFFICE 插件 SDK）不得再注册 unload 处理器。
//
// 病史：SDK 加载时无条件执行 window.onunload = function(){ 移除本帧 message 监听 }。
// Chrome 155+ / Edge 155+ 起 unload 默认禁用（Permissions Policy 默认允许面收窄），
// Blink 拒绝注册并上报：
//   plugins.js:40 [Violation] Permissions policy violation: unload is not allowed in this document.
// 该处理器唯一的职责是帧卸载时移除本帧自己的 message 监听——监听本就随文档销毁，
// 「注册被拒」与「处理器不存在」等价，故修复 = 移除注册（与 Chrome 155+ 现状逐位一致）。
//
// 守护方式：把真实 SDK 源码放进模拟「unload 被策略禁用」的窗口里执行——unload 监听
// 注册一律拒绝并记账（对齐 Blink EventTarget::addEventListener 的策略判断），断言
// 零注册，且 SDK 的 message 监听与插件 API 面原样就位。
// 真 Chrome 的策略执行不进单测：scripts/oo-unload-policy-probe.mjs
// （--enable-features DeprecateUnload）为浏览器级反馈回路。
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const pluginRoot = resolve(process.cwd(), 'public/onlyoffice-plugin')
// docker-compose 实际挂载为 autostart 的两个插件（chunk-boundary 旧副本未挂载，不在此列）
const livePlugins = ['preview-highlight', 'chunk-boundary-r2']

type Listener = (...args: unknown[]) => unknown

// SDK 加载期触碰的窗口面：b.location.search / b.parent.postMessage / 事件注册 / b.Asc
interface PolicyWindow {
  location: { search: string }
  parent: { postMessage: () => void }
  Asc: Record<string, any>
  addEventListener: (type: string, listener: Listener | null) => void
  removeEventListener: (type: string, listener: Listener | null) => void
  onunload: null | (() => void)
}

/** 新建「unload 被策略禁用」的窗口模型：窗口 + 违规记账 + 各事件类型的在册监听 */
function createUnloadDisabledWindow() {
  const violations: string[] = []
  const listeners = new Map<string, Set<Listener>>()
  const registered = (type: string) => {
    let set = listeners.get(type)
    if (!set) listeners.set(type, (set = new Set()))
    return set
  }
  const win: PolicyWindow = {
    location: { search: '' },
    parent: { postMessage: () => {} },
    Asc: {},
    addEventListener: (type, listener) => {
      if (type === 'unload') {
        violations.push('addEventListener("unload")') // Blink：策略禁用 → 拒绝注册并上报
        return
      }
      if (listener) registered(type).add(listener)
    },
    removeEventListener: (type, listener) => {
      if (listener) registered(type).delete(listener)
    },
    onunload: null,
  }
  Object.defineProperty(win, 'onunload', {
    configurable: true,
    get: () => null, // Blink：监听器根本没挂上，读回为 null
    set: () => {
      violations.push('window.onunload = fn')
    },
  })
  return { win, violations, listeners }
}

function readSdk(plugin: string): string {
  return readFileSync(resolve(pluginRoot, plugin, 'v1/plugins.js'), 'utf-8')
}

describe.each(livePlugins)('OO 插件 SDK unload 注册守护：%s/v1/plugins.js', (plugin) => {
  it('在 unload 被策略禁用的窗口中加载：零 unload 注册', () => {
    const { win, violations } = createUnloadDisabledWindow()
    new Function('window', readSdk(plugin))(win)
    expect(violations).toEqual([])
  })

  it('message 监听与插件 API 面原样就位（移除卸载处理器未伤及 SDK）', () => {
    const { win, listeners } = createUnloadDisabledWindow()
    new Function('window', readSdk(plugin))(win)
    expect(listeners.get('message')?.size).toBe(1)
    const pluginApi = win.Asc.plugin
    for (const member of ['attachEvent', 'detachEvent', 'onEvent', 'attachEditorEvent', 'detachEditorEvent']) {
      expect(typeof pluginApi[member], member).toBe('function')
    }
  })
})

it('守护自检：窗口模型对两种 unload 注册形态必记账（保证上面两条能因正确原因变红）', () => {
  const { win, violations } = createUnloadDisabledWindow()
  new Function('window', 'window.onunload = function () {}; window.addEventListener("unload", function () {})')(win)
  expect(violations).toEqual(['window.onunload = fn', 'addEventListener("unload")'])
  expect(win.onunload).toBe(null)
})
