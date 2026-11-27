// @vitest-environment jsdom
// 组件级测试（source-preview 链 tdd S1 单例合取 + S7 双形态接线）：
// ConversationChat 面板打开链路——角标/「查看全部」open-sources 载荷（列表态）与
// 来源行 preview-source 载荷（行定位态），流内/历史双形态 variant 判定。
// MessageBubble 以事件桩替换（被测面只有 ConversationChat 的载荷组装）。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'

vi.mock('../../MessageBubble.vue', () => ({
  default: {
    name: 'MessageBubbleStub',
    props: { message: { type: Object, required: true } },
    emits: ['delete', 'feedback', 'edit', 'open-sources', 'preview', 'widget-action'],
    template: `<div class="bubble-stub">
      <button class="emit-open" @click="$emit('open-sources')">open-sources</button>
      <button class="emit-preview" @click="emitPreview">preview</button>
    </div>`,
    methods: {
      emitPreview(this: { message: { sources?: unknown[]; references?: unknown[] }; $emit: (e: string, p?: unknown) => void }) {
        const m = this.message
        const list = m.sources?.length ? m.sources : m.references || []
        this.$emit('preview', list[1] ?? list[0])
      },
    },
  },
}))

import ConversationChat from '../../ConversationChat.vue'
import type { ConversationChatMessage } from '@/types/conversation'

function msg(over: Partial<ConversationChatMessage>): ConversationChatMessage {
  return { role: 'assistant', content: '回答正文', ...over } as ConversationChatMessage
}

const SRC_A = [
  { fileName: 'A.docx', kbId: 'kb1', fileId: 'f1', chunkIndex: 0 },
  { fileName: 'A.docx', kbId: 'kb1', fileId: 'f1', chunkIndex: 1 },
]
const SRC_B = [{ fileName: 'B.pdf', kbId: 'kb2', fileId: 'f2', chunkIndex: 0 }]

function mountChat(messages: ConversationChatMessage[]) {
  return mount(ConversationChat, {
    props: { messages, isStreaming: false },
    attachTo: document.body,
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
})

describe('ConversationChat — 来源预览面板载荷（页面级单例受控链路）', () => {
  it('[单例] 激活消息 A 的角标点击时 open-sources 携带 A 的来源列表态载荷', async () => {
    const wrapper = mountChat([msg({ sources: SRC_A }), msg({ sources: SRC_B })])
    await flushPromises()

    const bubbles = wrapper.findAll('.bubble-stub')
    await bubbles[0]!.find('.emit-open').trigger('click')

    const evt = wrapper.emitted('open-sources')!
    expect(evt).toHaveLength(1)
    const payload = evt[0]![0] as Record<string, unknown>
    expect(payload.sources).toStrictEqual(SRC_A)
    expect(payload.variant).toBe('stream')
    expect(payload.focusIndex).toBeNull() // 角标 = 列表态
    wrapper.unmount()
  })

  it('[定位] 消息 A 来源行「预览原文」时 preview-source 携带行序 focusIndex（TASK-303）', async () => {
    const wrapper = mountChat([msg({ sources: SRC_A }), msg({ sources: SRC_B })])
    await flushPromises()

    const bubbles = wrapper.findAll('.bubble-stub')
    await bubbles[0]!.find('.emit-preview').trigger('click')

    const evt = wrapper.emitted('preview-source')!
    const payload = evt[0]![0] as Record<string, unknown>
    expect(payload.sources).toStrictEqual(SRC_A)
    expect(payload.variant).toBe('stream')
    expect(payload.focusIndex).toBe(1) // list[1]（第二条来源行定位）
    wrapper.unmount()
  })

  it('[双形态] 历史消息（references）行预览时 variant=history（#3 同能力）', async () => {
    const wrapper = mountChat([
      msg({
        references: [
          { kbId: 'kb1', fileId: 'h1', fileName: '历史.docx', chunkIndex: 3 },
          { kbId: 'kb1', fileId: 'h1', fileName: '历史.docx', chunkIndex: 4 },
        ],
      }),
    ])
    await flushPromises()

    await wrapper.find('.emit-preview').trigger('click')
    const payload = wrapper.emitted('preview-source')![0]![0] as Record<string, unknown>
    expect(payload.variant).toBe('history')
    expect(payload.focusIndex).toBe(1)
    wrapper.unmount()
  })
})
