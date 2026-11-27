import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

// ============================================================
// OO 插件引导竞态守护（S8 前置，诊断 2026-11-20 回归锁）
//
// 病史：编辑器的 init 消息事件可能插在「v1/plugins.js（harness）与 plugin.js」
// 两个 script 标签的解析间隙派发——harness 的 r 监听器先就位，init 分发即调
// a.Asc.plugin.init(info.data)；若 init 定义藏在插件脚本的重试循环里（晚于该
// 事件），框架抛 Uncaught TypeError: a.Asc.plugin.init is not a function。
// 本守护锁定：两个 autostart 插件的 plugin.js 必须在 IIFE 顶部「无条件、同步」
// 补齐 window.Asc(.plugin) 命名空间并定义 init——不允许仅在被守卫的重试循环内定义。
// ============================================================

const pluginRoot = resolve(process.cwd(), 'public/onlyoffice-plugin')

function readPlugin(rel: string): string {
  return readFileSync(resolve(pluginRoot, rel), 'utf-8')
}

describe('OO 插件引导竞态守护（init 同步定义）', () => {
  const plugins = [
    { file: 'preview-highlight/plugin.js', channel: 'fastrag-oo-preview-highlight' },
    { file: 'chunk-boundary-r2/plugin.js', channel: 'fastrag-oo-selection' },
  ]

  for (const { file } of plugins) {
    it(`${file}：IIFE 顶部无条件补齐 Asc 命名空间并同步定义 init`, () => {
      const src = readPlugin(file)
      // 1) IIFE 起点后、首次使用 window.Asc 之前，必须存在无条件命名空间补齐
      const iifeStart = src.indexOf("(function () {")
      const head = src.slice(iifeStart, iifeStart + 1200)
      expect(head, '命名空间补齐必须位于 IIFE 顶部 1200 字符内').toContain('window.Asc = window.Asc || {}')
      expect(head).toContain('window.Asc.plugin = window.Asc.plugin || {}')
      // 2) init 定义必须存在且不被任何 if 守卫包裹（守卫式定义 = 竞态回归）
      const initDefine = 'window.Asc.plugin.init = function'
      expect(src).toContain(initDefine)
      const defineIdx = src.indexOf(initDefine)
      const lineStart = src.lastIndexOf('\n', defineIdx)
      const line = src.slice(lineStart, defineIdx)
      expect(line.trim().startsWith('if'), `init 定义不得被 if 守卫包裹（实际行首：${line.trim().slice(0, 30)}）`).toBe(false)
      // 3) init 定义必须早于任何 setTimeout 重试循环（竞态窗口在重试前）
      const retryIdx = src.indexOf('setTimeout(waitBootstrap')
      if (retryIdx > -1) {
        expect(defineIdx, 'init 定义必须早于重试循环').toBeLessThan(retryIdx)
      }
    })

    it(`${file}：init 定义先于对 Asc.plugin 的其他成员依赖`, () => {
      const src = readPlugin(file)
      const initIdx = src.indexOf('window.Asc.plugin.init = function')
      // GetSelectedText / callCommand 等成员的使用必须晚于 init 定义（该处仅指「定义顺序」，非调用时序）
      const firstUse = src.indexOf('window.Asc.plugin.executeMethod')
      expect(initIdx).toBeGreaterThan(-1)
      if (firstUse > -1) expect(initIdx).toBeLessThan(firstUse)
    })
  }

  it('preview-highlight：回报协议通道名与宿主 OnlyOfficePreviewLite 对偶', () => {
    const src = readPlugin('preview-highlight/plugin.js')
    expect(src).toContain('fastrag-oo-preview-highlight')
    expect(src).toContain('oo-preview-highlight-result')
    // 上行跨源直投：插件帧(:8082)经 window.top.postMessage 直达宿主(:3000)——
    // BroadcastChannel/parent.postMessage 均被跨源隔离收不到（2026-11-24 诊断）
    expect(src).toContain('window.top.postMessage')
    // view 构建定位后路：doc.Search 不可用时经编辑器搜索对话框机制定位 + 页级兜底
    expect(src).toContain('pluginMethod_SearchNext')
    expect(src).toContain('goToPage')
    // ⚠ SearchAndReplace 会改写文档文本，预览（纯只读不变量）严禁出现
    expect(src).not.toContain('SearchAndReplace(')
    const host = readFileSync(
      resolve(process.cwd(), 'src/views/conversation/components/source-preview/OnlyOfficePreviewLite.vue'),
      'utf-8',
    )
    expect(host).toContain('fastrag-oo-preview-highlight')
    // 下行官方路由：宿主只经 api.js 转发（type=onExternalPluginMessage），不再直投编辑器 iframe
    expect(host).toContain('onExternalPluginMessage')
  })
})
