// @vitest-environment jsdom
// 组件级测试（source-preview 链 tdd S1/S2/S3/S6 面板面）：
// 面板骨架与定位（S1）、锚定拉取聚合（S2：并发≤4/逐条失败隔离/快照优先级）、
// 预览路由（S3：Office/PDF/md/图片/长尾）、失败卡片矩阵（S6：403/合并文案/503/
// 不可达/恢复/聚合空态）、STATE-306 高亮 miss 提示条。
//
// mock 边界：api（getChunk/getFiles）；子路由组件（OO Lite/PdfPageViewer/
// DocumentPreviewPanel）以 prop 捕获 stub——被测面只有面板容器的状态机与路由分发。
// 转换器/失败映射/路由分发已在 helpers.test 直测（真实现）。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'

vi.mock('@/api', () => ({
  getChunk: vi.fn(),
  getFiles: vi.fn(),
}))

import SourcePreviewPanel from '../SourcePreviewPanel.vue'
import { getChunk } from '@/api'
import type { SourceRef } from '../helpers'

// api.getChunk 运行时经响应拦截器解包 ApiResponse（返回 ChunkDto），
// 类型面仍是 axios 包装——测试桩按运行时形状构造并显式对齐签名
function chunkDto(content: string, pageNumber: number | null = null, title: string | null = null) {
  return { content, pageNumber, title } as unknown as Awaited<ReturnType<typeof getChunk>>
}

// ── 路由子组件 stub（prop 捕获 → DOM data 属性断言）──
const OnlyOfficeLiteStub = {
  name: 'OnlyOfficePreviewLiteStub',
  props: {
    kbId: { type: String, default: '' },
    file: { type: Object, default: null },
    anchors: { type: Array, default: () => [] },
    focusIndex: { type: Number, default: null },
    page: { type: Number, default: null },
  },
  emits: ['ready', 'error', 'anchor-result'],
  template: `<div class="oo-lite-stub"
    :data-kb="kbId"
    :data-file="file && file.id"
    :data-anchors="JSON.stringify(anchors)"
    :data-focus="String(focusIndex)"
    :data-page="String(page)" />`,
}
const PdfStub = {
  name: 'PdfPageViewerStub',
  props: {
    kbId: { type: String, default: '' },
    fileId: { type: String, default: '' },
    page: { type: Number, default: null },
  },
  emits: ['ready', 'error'],
  template: '<div class="pdf-stub" :data-file="fileId" :data-page="String(page)" />',
}
const DocStub = {
  name: 'DocumentPreviewPanelStub',
  props: {
    file: { type: Object, default: null },
    kbId: { type: String, default: '' },
    initialView: { type: String, default: '' },
    focusChunkIndex: { type: Number, default: null },
    embedded: { type: Boolean, default: false },
  },
  template: `<div class="doc-stub" :data-kb="kbId" :data-view="initialView" :data-focus="String(focusChunkIndex)" :data-embedded="String(embedded)" />`,
}

const STUBS = {
  OnlyOfficePreviewLite: OnlyOfficeLiteStub,
  PdfPageViewer: PdfStub,
  DocumentPreviewPanel: DocStub,
}

// ── 来源数据构造（kbId/fileId 必备；fileId 默认同文件便于聚合场景）──
let seq = 0
function src(over: Record<string, unknown> = {}): SourceRef {
  seq += 1
  return {
    kbId: 'kb1',
    fileId: 'f1',
    fileName: '报告.docx',
    chunkIndex: seq - 1,
    chunkType: 'text',
    score: 0.8,
    ...over,
  } as SourceRef
}

function mountPanel(sources: SourceRef[], extraProps: Record<string, unknown> = {}) {
  return mount(SourcePreviewPanel, {
    props: { visible: false, sources, variant: 'stream', ...extraProps },
    global: { plugins: [ElementPlus], stubs: STUBS },
    attachTo: document.body,
  })
}

async function open(wrapper: VueWrapper, extraProps: Record<string, unknown> = {}) {
  await wrapper.setProps({ visible: true, ...extraProps })
  await flushPromises()
}

function rows(wrapper: VueWrapper) {
  return wrapper.findAll('.sp-row')
}

function failCard(wrapper: VueWrapper) {
  return wrapper.find('.sp-fail-card')
}

beforeEach(() => {
  vi.clearAllMocks()
  seq = 0
  document.body.innerHTML = ''
  vi.mocked(getChunk).mockResolvedValue(chunkDto('现拉锚文本'))
})

describe('SourcePreviewPanel — S1 面板骨架与旧抽屉收编', () => {
  it('[入口] focusIndex 打开时面板可见且定位该来源行（来源行「预览原文」入口语义）', async () => {
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 }), src({ chunkIndex: 2 })])
    await open(wrapper, { focusIndex: 1 })

    const active = wrapper.find('.sp-row.is-active')
    expect(active.exists()).toBe(true)
    expect(rows(wrapper)).toHaveLength(3)
    // 面板内容已渲染（el-drawer 开态挂载内容，STATE-301 关闭即销毁子树）
    expect(wrapper.find('.sp-body').exists()).toBe(true)
    wrapper.unmount()
  })

  it('[入口] 「查看全部」语义（无 focusIndex）打开列表态：左栏 3 条、右栏空态', async () => {
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 }), src({ chunkIndex: 2 })])
    await open(wrapper)

    expect(rows(wrapper)).toHaveLength(3)
    expect(wrapper.find('.sp-empty').exists()).toBe(true)
    expect(wrapper.find('.oo-lite-stub').exists()).toBe(false)
    wrapper.unmount()
  })

  it('[关闭] 抽屉关闭 → update:visible(false) 上抛（STATE-301；关闭钮/Esc/遮罩同链路）', async () => {
    const wrapper = mountPanel([src()])
    await open(wrapper)

    // EP 抽屉的关闭钮/Esc/遮罩统一走 handleClose → 离场过渡结束后回抛 update:modelValue；
    // jsdom 无真实 CSS 过渡，afterLeave 永不触发——此处取面板自身的转发契约直测
    //（生产链路：三者任一关闭 → el-drawer update:modelValue → 本转发器）。
    const drawer = wrapper.findComponent({ name: 'ElDrawer' })
    expect(drawer.exists()).toBe(true)
    drawer.vm.$emit('update:modelValue', false)
    await flushPromises()

    expect(wrapper.emitted('update:visible')).toEqual([[false]])
    wrapper.unmount()
  })

  it('[切换] 点另一条目时右栏切换且 focusIndex=该条锚序（TASK-303）', async () => {
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 })])
    await open(wrapper, { focusIndex: 0 })

    expect(wrapper.find('.oo-lite-stub').attributes('data-file')).toBe('f1')
    expect(wrapper.find('.oo-lite-stub').attributes('data-focus')).toBe('0')

    const items = rows(wrapper)
    await items[1].trigger('click')
    await flushPromises()

    expect(wrapper.find('.oo-lite-stub').attributes('data-focus')).toBe('1')
    wrapper.unmount()
  })
})

describe('SourcePreviewPanel — S2 锚定拉取聚合（STATE-302/303）', () => {
  it('[并发] 5 条来源时任一时刻在途请求 ≤4（worker 池）', async () => {
    let inFlight = 0
    let maxInFlight = 0
    vi.mocked(getChunk).mockImplementation((async () => {
      inFlight += 1
      maxInFlight = Math.max(maxInFlight, inFlight)
      await Promise.resolve()
      inFlight -= 1
      return chunkDto('c')
    }) as unknown as typeof getChunk)
    const sources = [0, 1, 2, 3, 4].map((i) => src({ fileId: `f${i}`, chunkIndex: 0 }))
    const wrapper = mountPanel(sources)
    await open(wrapper)

    expect(vi.mocked(getChunk)).toHaveBeenCalledTimes(5)
    expect(maxInFlight).toBeLessThanOrEqual(4)
    expect(maxInFlight).toBe(4) // 5 条 4 池：必然有 4 并发的瞬间
    expect(wrapper.find('.sp-row-loading').exists()).toBe(false)
    wrapper.unmount()
  })

  it('[隔离] 单条 500 时其余照常 + 该条失效标记（STATE-303 不传染）', async () => {
    vi.mocked(getChunk).mockImplementation((async (_kbId: string, chunkId: string) => {
      if (chunkId === 'f1_chunk_1') throw new Error('服务异常')
      return chunkDto('c')
    }) as unknown as typeof getChunk)
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 }), src({ chunkIndex: 2 })])
    await open(wrapper)

    expect(wrapper.findAll('.sp-row-invalid')).toHaveLength(1)
    expect(wrapper.findAll('.sp-row')).toHaveLength(3)

    // 点失效条目 → 失败卡片（合并文案）
    await wrapper.find('.sp-row-invalid').trigger('click')
    await flushPromises()
    const card = failCard(wrapper)
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('文件已删除或分片已失效')
    expect(card.text()).toContain('跳转分片页')
    // 预览本体未崩：其余条目仍可切换（下个用例覆盖恢复）
    wrapper.unmount()
  })

  it('[快照] variant=stream 且流内 content 非空时锚文本取快照（#9 优先级）', async () => {
    const s = src({ content: '流内快照锚文本' })
    const wrapper = mountPanel([s])
    await open(wrapper, { focusIndex: 0 })

    const stub = wrapper.find('.oo-lite-stub')
    expect(stub.exists()).toBe(true)
    expect(JSON.parse(stub.attributes('data-anchors') || '[]')).toEqual(['流内快照锚文本'])
    wrapper.unmount()
  })

  it('[优先级] 历史无快照（variant=history）时回退现拉 content', async () => {
    const wrapper = mountPanel([src()], { variant: 'history' })
    await open(wrapper, { focusIndex: 0 })

    expect(JSON.parse(wrapper.find('.oo-lite-stub').attributes('data-anchors') || '[]')).toEqual([
      '现拉锚文本',
    ])
    wrapper.unmount()
  })

  it('[容忍] pageNumber 缺省时不报错，PDF 路由 page=null 常态（API-018 可空语义）', async () => {
    const wrapper = mountPanel([src({ fileName: '手册.pdf' })])
    await open(wrapper, { focusIndex: 0 })

    expect(wrapper.find('.pdf-stub').attributes('data-page')).toBe('null')
    wrapper.unmount()
  })
})

describe('SourcePreviewPanel — S3 预览路由（快照 #7/#8）', () => {
  it('[路由] docx → OnlyOfficePreviewLite 且 kbId/file/anchors 传对', async () => {
    const wrapper = mountPanel([src({ fileName: '报告.docx', chunkIndex: 0 }), src({ fileName: '报告.docx', chunkIndex: 1 })])
    await open(wrapper, { focusIndex: 0 })

    const stub = wrapper.find('.oo-lite-stub')
    expect(stub.exists()).toBe(true)
    expect(stub.attributes('data-kb')).toBe('kb1')
    expect(stub.attributes('data-file')).toBe('f1')
    expect(JSON.parse(stub.attributes('data-anchors') || '[]')).toHaveLength(2)
    wrapper.unmount()
  })

  it('[路由] docx 焦点分片页码透传 Lite（页级定位；view 构建下唯一可用定位）', async () => {
    vi.mocked(getChunk).mockResolvedValue(chunkDto('c', 4, 't'))
    const wrapper = mountPanel([src({ fileName: '报告.docx', chunkIndex: 0 })])
    await open(wrapper, { focusIndex: 0 })

    const stub = wrapper.find('.oo-lite-stub')
    expect(stub.attributes('data-page')).toBe('4')
    wrapper.unmount()
  })

  it('[路由] pdf → PdfPageViewer 并透传锚定页码（pageNumber=5）', async () => {
    vi.mocked(getChunk).mockResolvedValue(chunkDto('c', 5, 't'))
    const wrapper = mountPanel([src({ fileName: '手册.pdf' })])
    await open(wrapper, { focusIndex: 0 })

    const stub = wrapper.find('.pdf-stub')
    expect(stub.exists()).toBe(true)
    expect(stub.attributes('data-file')).toBe('f1')
    expect(stub.attributes('data-page')).toBe('5')
    wrapper.unmount()
  })

  it('[路由] md → DocumentPreviewPanel chunks 视图定位命中分片（#8）', async () => {
    const wrapper = mountPanel([src({ fileName: '笔记.md', chunkIndex: 3 })])
    await open(wrapper, { focusIndex: 0 })

    const stub = wrapper.find('.doc-stub')
    expect(stub.exists()).toBe(true)
    expect(stub.attributes('data-view')).toBe('chunks')
    expect(stub.attributes('data-focus')).toBe('3')
    expect(stub.attributes('data-embedded')).toBe('true')
    wrapper.unmount()
  })

  it('[路由] 图片分片（imageKeys）→ 切片图片网格（鉴权 URL 逻辑触发）', async () => {
    localStorage.setItem('ais_token', JSON.stringify('tok'))
    const createObjectURL = vi.fn(() => 'blob:mock')
    ;(URL as unknown as { createObjectURL: unknown }).createObjectURL = createObjectURL
    const fetchMock = vi.fn(async () => ({ ok: true, blob: async () => new Blob(['x']) }))
    vi.stubGlobal('fetch', fetchMock)

    const wrapper = mountPanel([src({ fileName: '扫描件.png', chunkIndex: 0, imageKeys: ['img_a', 'img_b'] })])
    await open(wrapper, { focusIndex: 0 })

    expect(wrapper.findAll('.sp-image')).toHaveLength(2)
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/kb/kb1/files/f1/images/img_a',
      expect.objectContaining({ headers: { Authorization: 'Bearer tok' } }),
    )
    vi.unstubAllGlobals()
    wrapper.unmount()
  })

  it('[路由] 长尾（csv）→ 跳分片页引导卡片，按钮上抛 jumpToChunks（#8 兜底）', async () => {
    const s = src({ fileName: '数据.csv', chunkIndex: 2 })
    const wrapper = mountPanel([s])
    await open(wrapper, { focusIndex: 0 })

    const guide = wrapper.find('.sp-guide-card')
    expect(guide.exists()).toBe(true)
    expect(guide.text()).toContain('csv')
    await guide.find('button').trigger('click')

    expect(wrapper.emitted('jumpToChunks')).toHaveLength(1)
    // 行模型为深层响应代理：上抛载荷与源对象内容一致（identity 经 reactive 解引用）
    expect((wrapper.emitted('jumpToChunks')![0] as unknown[])[0]).toStrictEqual(s)
    wrapper.unmount()
  })
})

describe('SourcePreviewPanel — S6 失败卡片矩阵（STATE-305/307）', () => {
  it('[映射] 锚定 403 → 「无知识库权限」+ 联系管理者不可自愈提示 + 跳分片页出口', async () => {
    vi.mocked(getChunk).mockRejectedValue(Object.assign(new Error('无权限'), { response: { status: 403 } }))
    const s = src()
    const wrapper = mountPanel([s])
    await open(wrapper)

    // 唯一条目失效：打开即选中首行（右栏直接失败卡片）
    const card = failCard(wrapper)
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('无知识库权限')
    expect(card.text()).toContain('联系知识库管理者')
    await card.find('button').trigger('click')
    expect(wrapper.emitted('jumpToChunks')).toHaveLength(1)
    wrapper.unmount()
  })

  it('[映射] OO error(preview-disabled) → 「仅预览模式未开启」失败卡片', async () => {
    const wrapper = mountPanel([src()])
    await open(wrapper, { focusIndex: 0 })

    wrapper.findComponent(OnlyOfficeLiteStub).vm.$emit('error', 'preview-disabled')
    await flushPromises()

    const card = failCard(wrapper)
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('仅预览模式未开启')
    wrapper.unmount()
  })

  it('[映射] OO error(service-unreachable)（api.js 加载失败）→ 「服务不可达」', async () => {
    const wrapper = mountPanel([src()])
    await open(wrapper, { focusIndex: 0 })

    wrapper.findComponent(OnlyOfficeLiteStub).vm.$emit('error', 'service-unreachable')
    await flushPromises()

    expect(failCard(wrapper).text()).toContain('服务不可达')
    wrapper.unmount()
  })

  it('[恢复] 失败后点其他条目面板恢复可用（失败不传染，STATE-305）', async () => {
    const wrapper = mountPanel([
      src({ fileName: '报告.docx', fileId: 'f1', chunkIndex: 0 }),
      src({ fileName: '手册.pdf', fileId: 'f2', chunkIndex: 0 }),
    ])
    await open(wrapper, { focusIndex: 0 })

    wrapper.findComponent(OnlyOfficeLiteStub).vm.$emit('error', 'preview-disabled')
    await flushPromises()
    expect(failCard(wrapper).exists()).toBe(true)

    await rows(wrapper)[1].trigger('click')
    await flushPromises()

    expect(failCard(wrapper).exists()).toBe(false)
    expect(wrapper.find('.pdf-stub').exists()).toBe(true)
    wrapper.unmount()
  })

  it('[聚合] 该文件全部条目失效 → STATE-307 聚合卡片「该文件引用的分片均已失效」', async () => {
    vi.mocked(getChunk).mockRejectedValue(new Error('服务异常'))
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 }), src({ chunkIndex: 2 })])
    await open(wrapper)

    const card = failCard(wrapper)
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('该文件引用的分片均已失效')
    wrapper.unmount()
  })
})

describe('SourcePreviewPanel — STATE-306 高亮降级链提示', () => {
  function emitResults(wrapper: VueWrapper, n: number) {
    const stub = wrapper.findComponent(OnlyOfficeLiteStub)
    stub.vm.$emit('ready')
    for (let i = 0; i < n; i++) stub.vm.$emit('anchor-result', i, 'missed')
  }

  it('[降级] 全部 missed 且无页码 → 「未能定位参考段落」提示 + 跳分片页引导', async () => {
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 })])
    await open(wrapper, { focusIndex: 0 })

    emitResults(wrapper, 2)
    await flushPromises()

    const hint = wrapper.find('.sp-miss-hint')
    expect(hint.exists()).toBe(true)
    expect(hint.text()).toContain('未能定位参考段落')
    await hint.find('button').trigger('click')
    expect(wrapper.emitted('jumpToChunks')).toHaveLength(1)
    // 预览本体保留（不崩）
    expect(wrapper.find('.oo-lite-stub').exists()).toBe(true)
    wrapper.unmount()
  })

  it('[降级] 存在页码时不提示（页级定位语义）', async () => {
    vi.mocked(getChunk).mockResolvedValue(chunkDto('c', 3))
    const wrapper = mountPanel([src()])
    await open(wrapper, { focusIndex: 0 })

    emitResults(wrapper, 1)
    await flushPromises()

    expect(wrapper.find('.sp-miss-hint').exists()).toBe(false)
    wrapper.unmount()
  })

  it('[降级] 部分命中（着色/滚动成功）时不提示（逐级回报驱动）', async () => {
    const wrapper = mountPanel([src(), src({ chunkIndex: 1 })])
    await open(wrapper, { focusIndex: 0 })

    const stub = wrapper.findComponent(OnlyOfficeLiteStub)
    stub.vm.$emit('ready')
    stub.vm.$emit('anchor-result', 0, 'highlighted')
    stub.vm.$emit('anchor-result', 1, 'scrolled')
    await flushPromises()

    expect(wrapper.find('.sp-miss-hint').exists()).toBe(false)
    wrapper.unmount()
  })
})
