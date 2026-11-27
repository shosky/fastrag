// @vitest-environment jsdom
// 组件级测试（source-preview 链 tdd S1 收编项 + S7 双形态与既有行为回归）：
// 预览原文/查看全部事件上抛（双形态同按钮同行为，#3）、旧 420px 抽屉不再出现（#2 结构守护）、
// 既有「全文/原文」行为零漂移（#1 回归）。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'

const pushSpy = vi.fn()
vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushSpy }),
}))

import SourcesBlock from '../../SourcesBlock.vue'
import type { SourceItem } from '@/composables/useConversationStream'
import type { MessageReference } from '@/types/conversation'

const STREAM_SRC: SourceItem = {
  fileName: '报告.docx',
  kbId: 'kb1',
  fileId: 'f1',
  chunkIndex: 0,
  chunkType: 'text',
  score: 0.86,
  content: 'x'.repeat(300),
}
const HISTORY_SRC: MessageReference = {
  kbId: 'kb1',
  fileId: 'f2',
  fileName: '手册.pdf',
  chunkIndex: 2,
  chunkType: 'text',
  score: 0.5,
}

function mountBlock(sources: (SourceItem | MessageReference)[], variant: 'stream' | 'history' = 'stream') {
  return mount(SourcesBlock, {
    props: { sources, variant },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
})

describe('SourcesBlock — S1 旧抽屉收编（结构守护）', () => {
  it('[收编] 任意路径下 DOM 中不存在旧 420px 独立列表抽屉', () => {
    const wrapper = mountBlock([STREAM_SRC, HISTORY_SRC])
    // 展开折叠块 + 打开块尾入口后的形态也不应再有抽屉 DOM
    wrapper.find('.sources-header').trigger('click')
    expect(wrapper.find('.el-drawer').exists()).toBe(false)
    expect(wrapper.find('.drawer-list').exists()).toBe(false)
    expect(wrapper.find('.drawer-item').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('SourcesBlock — 预览入口（快照 #1/#2）', () => {
  it('[入口] 来源行「预览原文」点击时上抛 preview 且携带该来源', async () => {
    const wrapper = mountBlock([STREAM_SRC])
    await wrapper.find('.sources-header').trigger('click') // 行动作在展开区
    await wrapper.find('.source-btn-preview').trigger('click')

    expect(wrapper.emitted('preview')).toHaveLength(1)
    expect((wrapper.emitted('preview')![0] as unknown[])[0]).toStrictEqual(STREAM_SRC)
    wrapper.unmount()
  })

  it('[入口] 块尾「查看全部 N 条来源」上抛 open-all（宿主页开面板列表态）', async () => {
    const wrapper = mountBlock([STREAM_SRC, HISTORY_SRC])
    await wrapper.find('.sources-all-btn').trigger('click')

    expect(wrapper.emitted('open-all')).toHaveLength(1)
    expect(wrapper.text()).toContain('查看全部 2 条来源')
    wrapper.unmount()
  })

  it('[双形态] 历史消息来源行同样出现「预览原文」且行为一致（#3）', async () => {
    const wrapper = mountBlock([HISTORY_SRC], 'history')
    await wrapper.find('.sources-header').trigger('click') // 行动作在展开区
    const btn = wrapper.find('.source-btn-preview')
    expect(btn.exists()).toBe(true)
    await btn.trigger('click')

    expect(wrapper.emitted('preview')![0]).toStrictEqual([HISTORY_SRC])
    wrapper.unmount()
  })
})

describe('SourcesBlock — S7 既有行为回归（#1）', () => {
  it('[回归] 流内「全文」按钮展开/收起行为与改造前一致', async () => {
    const wrapper = mountBlock([STREAM_SRC])
    await wrapper.find('.sources-header').trigger('click')

    const fullBtn = wrapper.findAll('button').find((b) => b.text() === '全文')
    expect(fullBtn).toBeDefined()
    await fullBtn!.trigger('click')
    expect(wrapper.find('.source-content.expanded').exists()).toBe(true)

    const collapseBtn = wrapper.findAll('button').find((b) => b.text() === '收起')
    await collapseBtn!.trigger('click')
    expect(wrapper.find('.source-content.expanded').exists()).toBe(false)
    wrapper.unmount()
  })

  it('[回归] 「原文」按钮路由目标不变：push /knowledge/{kbId}/chunks/{fileId}?chunkId=…', async () => {
    const wrapper = mountBlock([STREAM_SRC])
    await wrapper.find('.sources-header').trigger('click')

    const rawBtn = wrapper.findAll('button').find((b) => b.text() === '原文')
    expect(rawBtn).toBeDefined()
    await rawBtn!.trigger('click')

    expect(pushSpy).toHaveBeenCalledWith({
      path: '/knowledge/kb1/chunks/f1',
      query: { chunkId: 'f1_chunk_0' },
    })
    wrapper.unmount()
  })

  it('[回归] 流内切片图片（imageKeys）经鉴权 fetch 渲染（行为平移不动）', async () => {
    localStorage.setItem('ais_token', JSON.stringify('tok'))
    ;(URL as unknown as { createObjectURL: unknown }).createObjectURL = vi.fn(() => 'blob:mock')
    const fetchMock = vi.fn(async () => ({ ok: true, blob: async () => new Blob(['x']) }))
    vi.stubGlobal('fetch', fetchMock)

    const withImg: SourceItem = { ...STREAM_SRC, imageKeys: ['k1'] }
    const wrapper = mountBlock([withImg])
    await wrapper.find('.sources-header').trigger('click') // 图片网格在展开区
    await flushPromises()

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/kb/kb1/files/f1/images/k1',
      expect.objectContaining({ headers: { Authorization: 'Bearer tok' } }),
    )
    expect(wrapper.findAll('.source-image')).toHaveLength(1)
    vi.unstubAllGlobals()
    wrapper.unmount()
  })

  it('sources 为空时不渲染折叠块', () => {
    const wrapper = mountBlock([])
    expect(wrapper.find('.msg-sources').exists()).toBe(false)
    wrapper.unmount()
  })
})
