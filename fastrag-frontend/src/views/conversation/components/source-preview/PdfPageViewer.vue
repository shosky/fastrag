<script lang="ts">
export default { name: 'PdfPageViewer' }
</script>

<script setup lang="ts">
// ===========================================================================
// PdfPageViewer —— PDF.js 页级定位薄封装（source-preview 链）
//
// 快照 #7：复用 pdfjs-dist 既有依赖与 AiChunkPdfOverlay 的动态加载模式；
// 仅做页级渲染 + 锚定页滚动定位，不做文本高亮（PDF 文本搜索高亮为升级项）。
//
// 文件源：来源条目不携带文件 URL（消息自带结构零新字段），经既有
// `getFiles(kbId, { fileId })` 列表端点现取 file.url，再以鉴权 fetch 取
// arrayBuffer 交 pdf.js（AiChunkPanel.loadRealFile 同模式）。文件已删/无权限/
// 网络失败经 classify*Error 映射为失败原因上抛，由面板渲染失败卡片。
// ===========================================================================
import { ref, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import * as api from '@/api'
import { classifyAnchorError, type PreviewFailReason } from './helpers'

const props = withDefaults(defineProps<{
  kbId: string
  fileId: string
  /** 初始定位页（锚定 pageNumber，1-based）；null=仅渲染不定位 */
  page?: number | null
}>(), {
  page: null,
})

const emit = defineEmits<{
  (e: 'ready'): void
  (e: 'error', reason: PreviewFailReason): void
}>()

const wrapRef = ref<HTMLDivElement | null>(null)
const renderedPages = ref(0)
const loading = ref(true)

let pdfDoc: any = null
let disposed = false
let rendering = false

/** 鉴权 token（SourcesBlock.loadSourceImage 同源：localStorage ais_token，兼容 JSON 引号包裹） */
function authToken(): string {
  try {
    const raw = localStorage.getItem('ais_token') || ''
    return raw.startsWith('"') ? JSON.parse(raw) : raw
  } catch {
    return ''
  }
}

function scrollToPage(page: number) {
  const root = wrapRef.value
  if (!root) return
  const target = root.querySelector(`.sp-pdf-page-wrap[data-page="${page}"]`)
  target?.scrollIntoView({ block: 'start', behavior: 'auto' })
}

async function loadAndRender() {
  if (rendering || disposed) return
  rendering = true
  loading.value = true
  renderedPages.value = 0
  try {
    // 1) 现取文件直链（消息来源不带 url；零新端点，复用文件列表过滤）
    let fileUrl = ''
    try {
      const res: any = await api.getFiles(props.kbId, { fileId: props.fileId })
      const list: any[] = Array.isArray(res) ? res : res?.list || []
      fileUrl = String(list[0]?.url || '')
    } catch (e) {
      emit('error', classifyAnchorError(e))
      return
    }
    if (!fileUrl) {
      // 文件已删（列表查不到）/ 无直链 → 「文件已删除或分片已失效」合并文案
      emit('error', 'deleted-or-invalid')
      return
    }

    // 2) 鉴权拉取字节（AiChunkPanel.loadRealFile 同模式）
    let ab: ArrayBuffer
    try {
      const token = authToken()
      const resp = await fetch(fileUrl, {
        headers: token ? { Authorization: `Bearer ${token}` } : {},
      })
      if (!resp.ok) {
        emit('error', resp.status === 403 ? 'no-permission' : 'deleted-or-invalid')
        return
      }
      ab = await resp.arrayBuffer()
      if (!ab || ab.byteLength < 10) {
        emit('error', 'deleted-or-invalid')
        return
      }
    } catch {
      emit('error', 'service-unreachable')
      return
    }

    // 3) pdf.js 动态加载渲染（AiChunkPdfOverlay 加载模式平移；无文字层/覆盖层）
    const pdfjs: any = await import('pdfjs-dist')
    const workerSrc = (await import('pdfjs-dist/build/pdf.worker.min.mjs?url')).default
    pdfjs.GlobalWorkerOptions.workerSrc = workerSrc
    pdfDoc = await pdfjs.getDocument({ data: ab }).promise
    if (disposed) return
    const scale = 1.5
    for (let p = 1; p <= pdfDoc.numPages; p++) {
      const page = await pdfDoc.getPage(p)
      const viewport = page.getViewport({ scale })
      const wrapper = document.createElement('div')
      wrapper.className = 'sp-pdf-page-wrap'
      wrapper.setAttribute('data-page', String(p))
      wrapper.style.width = '100%'
      wrapper.style.maxWidth = `${viewport.width}px`
      const canvas = document.createElement('canvas')
      canvas.width = viewport.width
      canvas.height = viewport.height
      canvas.style.width = '100%'
      canvas.style.height = 'auto'
      const ctx = canvas.getContext('2d')
      if (!ctx) throw new Error('canvas context 创建失败')
      await page.render({ canvasContext: ctx, viewport }).promise
      if (disposed) return
      wrapper.appendChild(canvas)
      wrapRef.value?.appendChild(wrapper)
    }
    renderedPages.value = pdfDoc.numPages
    emit('ready')
    // 4) 锚定页定位（pageNumber 可空 → 不定位，仅整册渲染）
    if (typeof props.page === 'number' && props.page >= 1) {
      await nextTick()
      scrollToPage(props.page)
    }
  } catch {
    if (!disposed) emit('error', 'deleted-or-invalid') // 解析失败按内容不可用处理
  } finally {
    rendering = false
    if (!disposed) loading.value = false
  }
}

// 页码变化（切条目/锚定到位）：只滚动不重渲染
watch(
  () => props.page,
  (n) => {
    if (typeof n === 'number' && n >= 1 && renderedPages.value > 0) scrollToPage(n)
  },
)

onMounted(loadAndRender)

onBeforeUnmount(() => {
  disposed = true
  try {
    pdfDoc?.destroy?.()
  } catch {
    /* ignore */
  }
  pdfDoc = null
})
</script>

<template>
  <div class="sp-pdf-viewer">
    <div ref="wrapRef" class="sp-pdf-viewer__pages">
      <!-- 页面 wrapper 由 pdf.js 渲染循环动态追加 -->
    </div>
    <div v-if="loading" class="sp-pdf-viewer__loading">PDF 渲染中…</div>
  </div>
</template>

<style lang="scss" scoped>
$border: #eef0f0;
$bg-page: #f7f8f8;

.sp-pdf-viewer {
  position: relative;
  width: 100%;
  height: 100%;
  min-height: 320px;
  overflow: auto;
  background: $bg-page;
  padding: 12px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.sp-pdf-viewer__pages {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;

  :deep(.sp-pdf-page-wrap) {
    flex-shrink: 0;
    background: #fff;
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.08);
    border-radius: 4px;
    overflow: hidden;

    canvas {
      display: block;
    }
  }
}

.sp-pdf-viewer__loading {
  position: sticky;
  top: 0;
  align-self: center;
  font-size: 13px;
  color: #909399;
  background: rgba(255, 255, 255, 0.92);
  border: 1px solid $border;
  border-radius: 4px;
  padding: 4px 12px;
}
</style>
