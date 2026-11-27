// @vitest-environment jsdom
// 组件级测试（source-preview 链 tdd S4/S5/S6-OO 面）：
// OO 只读强制覆盖（快照 #10）、文件切换 destroy→create 顺序（STATE-301）、
// ── 下行 postMessage 直投插件帧 + onExternalPluginMessage 双通道（2026-11-24 诊断）、
// 事件顶层接线（api.js 仅从 config.events 分发）、客户端 autostart 契约、
// 上行回报 anchorResult（S5 回报）、插件失联兜底逐锚 missed（STATE-306）、失败原因映射（S6）。
//
// mock 边界（只落在真缝）：api.getOnlyOfficeConfig、useOnlyOffice composable
//（OO 生命周期时序可复现）、window.postMessage / window message。
// Document Server 真容器与 preview-highlight 插件真执行不进单测（归 S8 HITL +
// scripts/oo-unload-policy-probe.mjs 浏览器级回路）。
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'

// ── useOnlyOffice composable mock：捕获 config、复现 create/destroy 顺序与加载失败 ──
const oo = {
  capturedConfigs: [] as any[],
  order: [] as string[],
  failMode: '' as '' | 'api-load' | 'create-fail',
  isReady: { value: false },
  error: { value: null as string | null },
  scrollToPage: vi.fn(),
}

vi.mock('@/composables/useOnlyOffice', () => ({
  useOnlyOfficeEditor: () => ({
    instance: { value: null },
    isReady: oo.isReady,
    error: oo.error,
    init: async (_placeholderId: string, config: any) => {
      oo.capturedConfigs.push(config)
      if (oo.failMode === 'api-load' || oo.failMode === 'create-fail') {
        oo.isReady.value = false
        oo.error.value = 'Failed to load OnlyOffice api.js'
        return
      }
      oo.order.push('create')
      oo.isReady.value = true
      oo.error.value = null
      config.events?.onAppReady?.()
    },
    destroy: () => {
      oo.order.push('destroy')
    },
    scrollToPage: oo.scrollToPage,
    setVisibleArea: vi.fn(),
    getSelectedText: vi.fn(async () => ''),
    highlightText: vi.fn(),
  }),
}))

vi.mock('@/api', () => ({
  getOnlyOfficeConfig: vi.fn(),
}))

import OnlyOfficePreviewLite from '../OnlyOfficePreviewLite.vue'
import { getOnlyOfficeConfig } from '@/api'
import type { OnlyOfficeConfig } from '@/types/onlyoffice'

function baseConfig(): OnlyOfficeConfig {
  return {
    document: {
      fileType: 'docx',
      key: 'k1',
      title: '报告.docx',
      url: 'http://raw',
      permissions: { edit: true, download: true, print: true, copy: true },
    },
    editorConfig: {
      callbackUrl: 'http://cb',
      mode: 'edit',
      user: { id: 'u1', name: 'editor' },
      customization: {},
    },
    documentType: 'word',
    token: 't',
  }
}

const PROPS = {
  kbId: 'kb1',
  file: { id: 'f1', name: '报告.docx' },
  anchors: ['锚一', '锚二', '锚三'],
}

function mountLite(extra: Record<string, unknown> = {}) {
  return mount(OnlyOfficePreviewLite, {
    props: { ...PROPS, ...extra },
    attachTo: document.body,
  })
}

function fireDocumentReady() {
  const cfg = oo.capturedConfigs[oo.capturedConfigs.length - 1]
  cfg?.events?.onDocumentReady?.()
}

/** 捕获组件对本 window 的 postMessage 下发（api.js 路由契约：宿主自投 onExternalPluginMessage） */
function spyWindowPostMessage() {
  return vi.spyOn(window, 'postMessage')
}

/** 按真实 DOM 形态注入编辑器 iframe（DocsAPI replaceChild 后不在 placeholder 内），children 为其子帧 contentWindow */
function installEditorFrame(children: { postMessage: ReturnType<typeof vi.fn> }[]) {
  const editor = document.createElement('iframe')
  editor.setAttribute('src', 'http://localhost:8082/8.3.3-x/web-apps/apps/documenteditor/main/index.html')
  Object.defineProperty(editor, 'contentWindow', {
    value: { postMessage: vi.fn(), length: children.length, ...Object.fromEntries(children.map((c, i) => [i, { postMessage: c.postMessage }] )) },
    configurable: true,
  })
  document.body.appendChild(editor)
  return editor
}

function drainMicrotasks() {
  return Promise.resolve().then(() => Promise.resolve()).then(() => Promise.resolve())
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  oo.capturedConfigs = []
  oo.order = []
  oo.failMode = ''
  oo.isReady.value = false
  oo.error.value = null
  vi.mocked(getOnlyOfficeConfig).mockResolvedValue(baseConfig())
})

afterEach(() => {
  document.body.innerHTML = ''
})

describe('OnlyOfficePreviewLite — S4 OO 只读覆盖（快照 #10/#11）', () => {
  it('[只读] 编辑者角色 config（mode=edit/edit=true）时 view + permissions.edit=false 强制覆盖', async () => {
    const wrapper = mountLite()
    await flushPromises()

    expect(vi.mocked(getOnlyOfficeConfig)).toHaveBeenCalledWith('kb1', 'f1')
    const cfg = oo.capturedConfigs[0]
    expect(cfg.editorConfig.mode).toBe('view')
    expect(cfg.document.permissions.edit).toBe(false)
    // 其余 permissions 字段保留（只强制 edit 一项）
    expect(cfg.document.permissions.download).toBe(true)
    wrapper.unmount()
  })

  it('[精简] customization 既有清单平移（OnlyOfficeViewer 现行覆盖集）', async () => {
    const wrapper = mountLite()
    await flushPromises()

    const cust = oo.capturedConfigs[0].editorConfig.customization
    expect(cust.autosave).toBe(false)
    expect(cust.forcesave).toBe(false)
    expect(cust.compactHeader).toBe(true)
    expect(cust.compactToolbar).toBe(true)
    expect(cust.hideRulers).toBe(true)
    expect(cust.hideRightMenu).toBe(true)
    expect(cust.goback).toBe(false)
    expect(cust.help).toBe(false)
    expect(cust.feedback).toBe(false)
    expect(cust.about).toBe(false)
    wrapper.unmount()
  })

  it('[实例] 文件切换时先 destroyEditor 旧实例再 new DocEditor（无并存，STATE-301）', async () => {
    const wrapper = mountLite()
    await flushPromises()
    expect(oo.order).toEqual(['create'])

    await wrapper.setProps({ file: { id: 'f2', name: '手册.docx' } })
    await flushPromises()

    expect(oo.order).toEqual(['create', 'destroy', 'create'])
    expect(vi.mocked(getOnlyOfficeConfig)).toHaveBeenLastCalledWith('kb1', 'f2')
    wrapper.unmount()
  })
})

describe('OnlyOfficePreviewLite — S5 高亮通道与降级链', () => {
  it('[事件] 生命周期事件挂在 config 顶层（api.js 仅从顶层 events 分发，editorConfig.events 无效）', async () => {
    const wrapper = mountLite()
    await flushPromises()

    const cfg = oo.capturedConfigs[0]
    expect(typeof cfg.events?.onAppReady).toBe('function')
    expect(typeof cfg.events?.onDocumentReady).toBe('function')
    expect(typeof cfg.events?.onError).toBe('function')
    // editorConfig.events 是死接线（api.js 从不读取），不得再出现
    expect(cfg.editorConfig.events).toBeUndefined()
    wrapper.unmount()
  })

  it('[插件] editorConfig.plugins.autostart 携带 preview-highlight GUID（客户端 autostart 先于服务端队列）', async () => {
    const wrapper = mountLite()
    await flushPromises()

    expect(oo.capturedConfigs[0].editorConfig.plugins).toEqual({
      autostart: ['asc.{C7E5A9D1-4B2F-4E38-9A61-0D5C8B7E4F12}'],
    })
    wrapper.unmount()
  })

  it('[下发] onDocumentReady 时直投编辑器子帧（插件帧）+ onExternalPluginMessage 双通道', async () => {
    const wrapper = mountLite()
    await flushPromises()
    const childPost = vi.fn()
    installEditorFrame([{ postMessage: childPost }, { postMessage: childPost }])

    const pm = spyWindowPostMessage()
    fireDocumentReady()
    await drainMicrotasks()
    const pluginMsgs = childPost.mock.calls.map((c: any[]) => c[0])
    const selfMsgs = pm.mock.calls.map((c: any[]) => c[0]).filter((m: any) => m && m.type === 'onExternalPluginMessage')
    pm.mockRestore()

    expect(wrapper.emitted('ready')).toHaveLength(1)
    // 每个插件子帧各收到一条 oo-preview-highlight 载荷
    expect(pluginMsgs.length).toBe(2)
    for (const m of pluginMsgs) {
      expect(m).toMatchObject({ type: 'oo-preview-highlight', anchors: ['锚一', '锚二', '锚三'], focusIndex: null })
    }
    // 官方预留路由双发兜底仍在
    expect(selfMsgs).toHaveLength(1)
    expect(selfMsgs[0].data).toMatchObject({ type: 'oo-preview-highlight', anchors: ['锚一', '锚二', '锚三'] })
    wrapper.unmount()
  })

  it('[聚焦] focusIndex 变化时重发下发（点列表条目定位，TASK-303/#6）', async () => {
    const wrapper = mountLite()
    await flushPromises()
    const childPost = vi.fn()
    installEditorFrame([{ postMessage: childPost }])
    fireDocumentReady()
    await drainMicrotasks()
    childPost.mockClear()

    await wrapper.setProps({ focusIndex: 1 })
    await drainMicrotasks()

    const resent = childPost.mock.calls.map((c: any[]) => c[0])
    expect(resent.some((m: any) => m.type === 'oo-preview-highlight' && m.focusIndex === 1)).toBe(true)
    wrapper.unmount()
  })

  it('[时序] 编辑器子帧晚于 docReady 挂载：投递重试直到插件帧出现（DS 在 onDocumentReady 后才挂插件帧）', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout'] })
    try {
      const wrapper = mountLite()
      await drainMicrotasks()
      await drainMicrotasks()
      const childPost = vi.fn()
      installEditorFrame([]) // length=0：插件帧尚未挂载（DS post-load 时序）
      fireDocumentReady()
      await drainMicrotasks()
      // 首轮投递落空，不误报已送达
      expect(childPost).not.toHaveBeenCalled()

      // 插件帧挂载完成（编辑器帧出现子帧）
      const editor = document.querySelector('iframe[src*="/web-apps/"]')!
      Object.defineProperty(editor, 'contentWindow', {
        value: { postMessage: vi.fn(), length: 1, 0: { postMessage: childPost } },
        configurable: true,
      })
      vi.advanceTimersByTime(1000)
      await drainMicrotasks()

      expect(childPost).toHaveBeenCalledTimes(1)
      expect(childPost.mock.calls[0][0]).toMatchObject({ type: 'oo-preview-highlight', anchors: ['锚一', '锚二', '锚三'] })
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })

  it('[页定位] page 随下行载荷下发（插件经 goToPage 页级定位；scrollToPage 在 api.js 不存在，不得调用）', async () => {
    const wrapper = mountLite({ ...PROPS, page: 3 })
    await flushPromises()
    const childPost = vi.fn()
    installEditorFrame([{ postMessage: childPost }])
    fireDocumentReady()
    await drainMicrotasks()

    // 页码作为载荷字段交插件（插件内 SearchNext 全 miss 时 goToPage 兜底）
    const sent = childPost.mock.calls.map((c: any[]) => c[0])
    expect(sent.length).toBeGreaterThan(0)
    expect(sent[0]).toMatchObject({ type: 'oo-preview-highlight', anchors: ['锚一', '锚二', '锚三'], page: 3 })
    // scrollToPage 在 DocsAPI 上不存在（api.js 无此方法），不得出现在调用面
    expect(oo.scrollToPage).not.toHaveBeenCalled()

    // page 变化 → 重发（插件载荷去重键含 page）
    childPost.mockClear()
    await wrapper.setProps({ page: 5 })
    await drainMicrotasks()
    const resent = childPost.mock.calls.map((c: any[]) => c[0])
    expect(resent.some((m: any) => m.type === 'oo-preview-highlight' && m.page === 5)).toBe(true)
    wrapper.unmount()
  })

  it('[回报] 插件逐锚三种结果（裸/包裹形状）时 anchorResult 逐条上抛（STATE-306）', async () => {
    const wrapper = mountLite()
    await flushPromises()
    fireDocumentReady()

    window.postMessage({ type: 'oo-preview-highlight-result', index: 0, state: 'highlighted' }, '*')
    window.postMessage(
      { type: 'onExternalPluginMessageCallback', data: { type: 'oo-preview-highlight-result', index: 1, state: 'scrolled' } },
      '*',
    )
    window.postMessage({ type: 'oo-preview-highlight-result', index: 2, state: 'bogus' }, '*')
    await new Promise((r) => setTimeout(r, 10))

    const results = wrapper.emitted('anchorResult') || []
    expect(results).toHaveLength(3)
    expect(results[0]).toEqual([0, 'highlighted'])
    expect(results[1]).toEqual([1, 'scrolled'])
    expect(results[2]).toEqual([2, 'missed']) // 非法状态归一 missed
    wrapper.unmount()
  })

  it('[降级] 插件失联（超时无回报）时逐锚 missed 兜底回报，预览本体不崩（STATE-306/S8 兜底）', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout'] })
    try {
      const wrapper = mountLite()
      // 微任务链不被 fake timers 接管：onMounted loadDoc → config → init 全部微任务可达
      await drainMicrotasks()
      await drainMicrotasks()
      fireDocumentReady()
      await drainMicrotasks()
      expect(wrapper.emitted('anchorResult')).toBeUndefined()

      vi.advanceTimersByTime(8000)
      await drainMicrotasks()

      const results = wrapper.emitted('anchorResult') || []
      expect(results).toHaveLength(3)
      expect(results.every((r) => r[1] === 'missed')).toBe(true)
      expect(wrapper.emitted('error')).toBeUndefined() // 失联≠预览失败
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })
})

describe('OnlyOfficePreviewLite — S6 失败原因映射（OO 面）', () => {
  it('[映射] config 业务错误（503 未启用）→ error(preview-disabled) 仅预览模式未开启', async () => {
    vi.mocked(getOnlyOfficeConfig).mockRejectedValue(new Error('OnlyOffice 未启用（onlyoffice.enabled=false）'))
    const wrapper = mountLite()
    await flushPromises()

    expect(wrapper.emitted('error')![0]).toEqual(['preview-disabled'])
    expect(oo.order).toEqual([]) // 未创建实例
    wrapper.unmount()
  })

  it('[映射] config HTTP 403 → error(no-permission)', async () => {
    vi.mocked(getOnlyOfficeConfig).mockRejectedValue(Object.assign(new Error('无权限'), { response: { status: 403 } }))
    const wrapper = mountLite()
    await flushPromises()

    expect(wrapper.emitted('error')![0]).toEqual(['no-permission'])
    wrapper.unmount()
  })

  it('[映射] config 网络失败 → error(service-unreachable)', async () => {
    vi.mocked(getOnlyOfficeConfig).mockRejectedValue(Object.assign(new Error('Network Error'), { isAxiosError: true }))
    const wrapper = mountLite()
    await flushPromises()

    expect(wrapper.emitted('error')![0]).toEqual(['service-unreachable'])
    wrapper.unmount()
  })

  it('[映射] api.js 加载失败（DocsAPI load reject）→ error(service-unreachable)', async () => {
    oo.failMode = 'api-load'
    const wrapper = mountLite()
    await flushPromises()

    expect(wrapper.emitted('error')![0]).toEqual(['service-unreachable'])
    wrapper.unmount()
  })
})
