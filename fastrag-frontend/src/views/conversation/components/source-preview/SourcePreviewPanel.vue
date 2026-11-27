<script setup lang="ts">
// ===========================================================================
// SourcePreviewPanel —— 来源预览双栏抽屉容器（source-preview 链，PAGE-301）
//
// 布局（modules/source-preview-frontend.md ## Layout）：el-drawer rtl 双栏——
// 左栏 320px 来源列表（按 fileName 分组 + 得分 + 类型 + 状态标记），右栏按扩展名
// 路由：Office → OnlyOfficePreviewLite（只读 + 插件下行高亮）；pdf → PdfPageViewer
// （pageNumber 页级定位，不做文本高亮）；md/txt → DocumentPreviewPanel chunks 视图；
// 图片分片 → imageKeys 鉴权 blob 网格（SourcesBlock.loadSourceImage 逻辑平移）；
// 其余长尾 → 跳分片页引导卡片。
//
// 状态机（STATE-301~307）：
// - STATE-301 关闭：destroy-on-close 销毁 OO 实例与监听；重开重拉锚定（不缓存）
// - STATE-302 锚定加载：并发上限 4 逐条拉取（worker 池），右栏骨架屏
// - STATE-303 部分缺失：单条失败隔离标「分片已失效」，不传染；点击失效条目直接失败卡片
// - STATE-305 失败卡片：403→无知识库权限（不可自愈）；业务错误→「文件已删除或分片已失效」
//   合并文案；OO config 业务错误→仅预览模式未开启；网络失败→服务不可达；均带跳分片页出口
// - STATE-306 高亮降级链：anchorResult 驱动；全部 missed 且无页码 → 「未能定位参考段落」提示
// - STATE-307 全失效空态：该文件全部条目失效 → 聚合失败卡片
//
// 锚文本优先级（快照 #9）：variant='stream' 且流内快照 content 非空 > 现拉 content
// （防重分片内容漂移错位高亮）。
// ===========================================================================
import { ref, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import * as api from '@/api'
import type { KnowledgeFile } from '@/types/knowledge'
import type { SourceItem } from '@/composables/useConversationStream'
import type { MessageReference } from '@/types/conversation'
import OnlyOfficePreviewLite from './OnlyOfficePreviewLite.vue'
import PdfPageViewer from './PdfPageViewer.vue'
import DocumentPreviewPanel from '@/views/knowledge/detail/components/DocumentPreviewPanel.vue'
import {
  extOf,
  previewRouteOf,
  toSourceAnchor,
  classifyAnchorError,
  failReasonText,
  type SourceRef,
  type SourceAnchor,
  type AnchorState,
  type AnchorHitState,
  type PreviewFailReason,
  type PreviewRoute,
} from './helpers'

const props = withDefaults(defineProps<{
  /** v-model:visible：宿主页受控单例 */
  visible: boolean
  /** 消息自带来源（零新字段） */
  sources: SourceRef[]
  /** 锚文本优先级依据：stream=流内快照 content 优先 */
  variant?: 'stream' | 'history'
  /** 打开时定位的来源行序（来源行「预览原文」入口）；null=列表态 */
  focusIndex?: number | null
}>(), {
  variant: 'stream',
  focusIndex: null,
})

const emit = defineEmits<{
  (e: 'update:visible', visible: boolean): void
  /** 宿主页执行既有 jumpToChunk 路由（TASK-304：跳分片页并带 chunkId 定位） */
  (e: 'jumpToChunks', ref: SourceRef): void
}>()

// ===========================================================================
// 锚定并发上限（契约约束：任一时刻在途 ≤4）
// ===========================================================================
const ANCHOR_CONCURRENCY = 4

// ── 行模型：消息自带数据直映射（零变换）+ 锚定状态 ──
interface SourceRow {
  key: string
  index: number
  src: SourceRef
  kbId: string
  fileId: string
  fileName: string
  chunkIndex: number | null
  chunkType: string
  score: number | undefined
  imageKeys: string[]
  streamContent: string
  anchorState: AnchorState
  anchor: SourceAnchor | null
  failReason: PreviewFailReason | null
}

const rows = ref<SourceRow[]>([])

function buildRows(): SourceRow[] {
  return (props.sources || []).map((src, i) => {
    const kbId = src.kbId || ''
    const fileId = src.fileId || ''
    const chunkIndex = typeof src.chunkIndex === 'number' ? src.chunkIndex : null
    const chunkType = src.chunkType || ''
    // 父分片/无 chunkIndex 直接失效（STATE-303：单分片详情端点无父分片锚定语义）
    const directlyInvalid = !kbId || !fileId || chunkIndex === null || chunkType === 'parent'
    return {
      key: `${fileId}_${chunkIndex ?? 'x'}_${i}`,
      index: i,
      src,
      kbId,
      fileId,
      fileName: src.fileName || '未知文件',
      chunkIndex,
      chunkType,
      score: src.score,
      imageKeys: Array.isArray(src.imageKeys) ? [...src.imageKeys] : [],
      streamContent: (props.variant === 'stream' && 'content' in src && typeof src.content === 'string')
        ? src.content
        : '',
      anchorState: directlyInvalid ? 'invalid' : 'pending',
      anchor: null,
      failReason: directlyInvalid ? 'deleted-or-invalid' : null,
    }
  })
}

function chunkIdOf(row: SourceRow): string {
  return `${row.fileId}_chunk_${row.chunkIndex}`
}

/** 锚文本优先级（快照 #9）：流内快照 content > 现拉 content */
function anchorTextOf(row: SourceRow): string {
  const stream = props.variant === 'stream' ? row.streamContent : ''
  return stream || row.anchor?.content || ''
}

// ── STATE-302/303：锚定拉取聚合（并发 ≤4、逐条失败隔离） ──
let fetchRun = 0

async function fetchAnchors() {
  const run = ++fetchRun
  const targets = rows.value.filter(r => r.anchorState === 'pending')
  let cursor = 0
  const worker = async () => {
    while (cursor < targets.length) {
      if (run !== fetchRun) return // 面板重开：旧轮次作废
      const row = targets[cursor++]
      row.anchorState = 'loading'
      try {
        const dto = await api.getChunk(row.kbId, chunkIdOf(row))
        if (run !== fetchRun) return
        row.anchor = toSourceAnchor(dto)
        row.anchorState = 'ready'
      } catch (e) {
        if (run !== fetchRun) return
        // 逐条失败隔离：标记失效不传染（STATE-303）
        row.anchorState = 'invalid'
        row.failReason = classifyAnchorError(e)
      }
    }
  }
  await Promise.all(Array.from({ length: Math.min(ANCHOR_CONCURRENCY, targets.length) }, worker))
  // 聚合完成兜底：未选条目且全部失效 → 选中首行进 STATE-307 聚合卡片（含权限类单条原因卡片）
  if (run === fetchRun && activeIndex.value === null && rows.value.length > 0 && rows.value.every(r => r.anchorState === 'invalid')) {
    selectRow(rows.value[0].index)
  }
}

const anyAnchorLoading = computed(() => rows.value.some(r => r.anchorState === 'loading' || r.anchorState === 'pending'))

// ── 选中态 ──
const activeIndex = ref<number | null>(null)
const previewError = ref<PreviewFailReason | null>(null)
const anchorStates = ref<Record<number, AnchorHitState>>({})
const previewReady = ref(false)

const activeRow = computed<SourceRow | null>(
  () => rows.value.find(r => r.index === activeIndex.value) || null,
)

// ── 模板便利投影（避免模板内空值链） ──
const activeKbId = computed(() => activeRow.value?.kbId || '')
const activeFileId = computed(() => activeRow.value?.fileId || '')
const activeChunkIndex = computed(() => activeRow.value?.chunkIndex ?? null)
const activeImageKeys = computed<string[]>(() => activeRow.value?.imageKeys || [])
const activeRowKey = computed(() => activeRow.value?.key || '')

function selectRow(index: number) {
  const row = rows.value.find(r => r.index === index)
  if (!row) return
  activeIndex.value = index
  previewError.value = null
  anchorStates.value = {}
  previewReady.value = false
  if (previewRouteOf(extOf(row.fileName), row.imageKeys.length > 0) === 'image') {
    ensureRowImages(row)
  }
}

// ── 分组（保序，SourcesBlock 同逻辑） ──
interface RowGroup { fileName: string; rows: SourceRow[] }

const groupedRows = computed<RowGroup[]>(() => {
  const groups: RowGroup[] = []
  const index = new Map<string, number>()
  for (const row of rows.value) {
    const gi = index.get(row.fileName)
    if (gi === undefined) {
      index.set(row.fileName, groups.length)
      groups.push({ fileName: row.fileName, rows: [row] })
    } else {
      groups[gi].rows.push(row)
    }
  }
  return groups
})

// ── 预览路由（右栏按扩展名分发；STATE-307 聚合失效短路） ──
const route = computed<PreviewRoute | null>(() => {
  const row = activeRow.value
  if (!row || activeFail.value) return null
  return previewRouteOf(extOf(row.fileName), row.imageKeys.length > 0)
})

const ext = computed(() => extOf(activeRow.value?.fileName))

// ── STATE-305：失败卡片 ──
const activeFail = computed<PreviewFailReason | null>(() => {
  const row = activeRow.value
  if (!row) return null
  if (previewError.value) return previewError.value
  if (row.anchorState === 'invalid') return row.failReason || 'deleted-or-invalid'
  return null
})

const activeFileRows = computed<SourceRow[]>(() => {
  const row = activeRow.value
  if (!row) return []
  return rows.value.filter(r => r.fileId === row.fileId)
})

/** STATE-307：该文件全部条目失效（合并文案类）→ 聚合失败卡片；权限类失败保持原因呈现 */
const allFileInvalid = computed(() =>
  activeFileRows.value.length > 0 &&
  activeFileRows.value.every(
    r => r.anchorState === 'invalid' && (r.failReason || 'deleted-or-invalid') === 'deleted-or-invalid',
  ),
)

const failText = computed(() =>
  allFileInvalid.value ? '该文件引用的分片均已失效' : (activeFail.value ? failReasonText(activeFail.value) : ''),
)

// ── Office 路由（OnlyOfficePreviewLite 入参） ──
const fileReadyRows = computed<SourceRow[]>(() => activeFileRows.value.filter(r => r.anchorState === 'ready'))
const fileAnchors = computed<string[]>(() => fileReadyRows.value.map(anchorTextOf))
const officeFocusIndex = computed<number | null>(() => {
  const row = activeRow.value
  if (!row) return null
  const i = fileReadyRows.value.findIndex(r => r.index === row.index)
  return i >= 0 ? i : null
})
// 焦点分片页码（docx 借页/pptx 幻灯片序号富化的产物）：OO view 构建下插件内 doc.Search
// 不可用（社区版已知限制，2026-11-24 诊断实证字面锚也全 miss），高亮降级为 missed 时
// 页级定位是唯一仓内可用的定位手段——经宿主 scrollToPage（OO 文档化 API，view 可用）
const officePage = computed<number | null>(() => activeRow.value?.anchor?.pageNumber ?? null)
const officeFile = computed(() => {
  const row = activeRow.value
  return row ? { id: row.fileId, name: row.fileName } : { id: '', name: '' }
})

// ── PDF 路由（pageNumber 透传，可空常态） ──
const pdfPage = computed<number | null>(() => activeRow.value?.anchor?.pageNumber ?? null)

// ── md/txt 路由：DocumentPreviewPanel chunks 视图（最小 KnowledgeFile 形状） ──
const docFile = computed<KnowledgeFile | null>(() => {
  const row = activeRow.value
  if (!row) return null
  const e = extOf(row.fileName) || 'txt'
  return {
    id: row.fileId,
    name: row.fileName,
    category: 'document',
    extension: `.${e}`,
    size: 0,
    url: '',
    status: 'completed',
    progress: 100,
    createdAt: '',
    updatedAt: '',
  }
})

// ── STATE-306：全部 missed 且无页码 → 「未能定位参考段落」提示（预览本体不崩） ──
const allAnchorsMissed = computed(() => {
  const n = fileAnchors.value.length
  if (!previewReady.value || n === 0) return false
  const states = anchorStates.value
  for (let i = 0; i < n; i++) {
    const s = states[i]
    if (s !== undefined && s !== 'missed') return false
  }
  return Object.keys(states).length >= n && Object.values(states).every(s => s === 'missed')
})

const showMissHint = computed(() =>
  route.value === 'office' && allAnchorsMissed.value && pdfPage.value === null,
)

function onAnchorResult(index: number, state: AnchorHitState) {
  anchorStates.value[index] = state
}

function onPreviewError(reason: PreviewFailReason) {
  previewError.value = reason
}

// ── 跳分片页出口（宿主页执行既有路由） ──
function jumpRow(row: SourceRow | null) {
  if (row) emit('jumpToChunks', row.src)
}
function jumpActive() {
  jumpRow(activeRow.value)
}

// ── 切片图片网格（SourcesBlock.loadSourceImage 逻辑平移：鉴权 fetch → blob URL） ──
const imageUrls = ref<Record<string, string>>({})

async function loadSourceImage(kbId: string, fileId: string, imageKey: string) {
  const cacheKey = `${fileId}_${imageKey}`
  if (imageUrls.value[cacheKey]) return
  try {
    const raw = localStorage.getItem('ais_token') || ''
    const token = raw.startsWith('"') ? JSON.parse(raw) : raw
    const resp = await fetch(`/api/kb/${kbId}/files/${fileId}/images/${imageKey}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    if (resp.ok) {
      const blob = await resp.blob()
      imageUrls.value[cacheKey] = URL.createObjectURL(blob)
    }
  } catch { /* ignore：加载失败留空白格 */ }
}

function ensureRowImages(row: SourceRow) {
  for (const key of row.imageKeys) {
    if (row.kbId && row.fileId) loadSourceImage(row.kbId, row.fileId, key)
  }
}

function imageUrlOf(row: SourceRow, imageKey: string): string {
  return imageUrls.value[`${row.fileId}_${imageKey}`] || ''
}

// ── 响应式三档：>1024 70%；≤1024 92% + 左栏可折叠；≤768 全屏 + 顶部下拉 ──
const viewportW = ref(typeof window !== 'undefined' ? window.innerWidth : 1280)
const isMobile = computed(() => viewportW.value <= 768)
const isTablet = computed(() => viewportW.value > 768 && viewportW.value <= 1024)
const drawerSize = computed(() => (isMobile.value ? '100%' : isTablet.value ? '92%' : '70%'))
const asideCollapsed = ref(false)

function onResize() {
  viewportW.value = window.innerWidth
}

// ── 开合（STATE-301）：打开重建行模型 + 重拉锚定；关闭由 destroy-on-close 销毁子树 ──
watch(
  () => props.visible,
  (v) => {
    if (!v) return
    rows.value = buildRows()
    imageUrls.value = {}
    asideCollapsed.value = false
    activeIndex.value = null
    previewError.value = null
    anchorStates.value = {}
    previewReady.value = false
    // 初始定位：focusIndex 命中 → 该行；全失效 → 首行（STATE-307 聚合卡片）；否则列表态空右栏
    const fi = props.focusIndex
    if (typeof fi === 'number' && rows.value.some(r => r.index === fi)) {
      selectRow(fi)
    } else if (rows.value.length > 0 && rows.value.every(r => r.anchorState === 'invalid')) {
      selectRow(rows.value[0].index)
    }
    fetchAnchors()
  },
  { immediate: true },
)

// 面板已开时「预览原文」再入（focusIndex 变化）→ 切换定位
watch(
  () => props.focusIndex,
  (fi) => {
    if (props.visible && typeof fi === 'number' && rows.value.some(r => r.index === fi)) {
      selectRow(fi)
    }
  },
)

onMounted(() => {
  if (typeof window !== 'undefined') window.addEventListener('resize', onResize)
})

onBeforeUnmount(() => {
  if (typeof window !== 'undefined') window.removeEventListener('resize', onResize)
  fetchRun++ // 作废在途拉取
})
</script>

<template>
  <el-drawer
    :model-value="visible"
    :title="`来源预览（${sources.length}）`"
    direction="rtl"
    :size="drawerSize"
    destroy-on-close
    class="sp-drawer"
    @update:model-value="emit('update:visible', $event)"
  >
    <div class="sp-body" :class="{ 'is-mobile': isMobile }">
      <!-- ≤768：左栏收起为顶部下拉 -->
      <div v-if="isMobile" class="sp-mobile-bar">
        <el-select
          :model-value="activeIndex"
          placeholder="选择来源查看原文预览"
          class="sp-mobile-select"
          @change="(v: any) => selectRow(Number(v))"
        >
          <el-option
            v-for="r in rows"
            :key="r.key"
            :value="r.index"
            :label="`${r.fileName} · 第${(r.chunkIndex ?? 0) + 1}片${r.anchorState === 'invalid' ? '（分片已失效）' : ''}`"
          />
        </el-select>
      </div>

      <!-- 左栏：来源列表（收编旧 420px 抽屉） -->
      <aside v-else class="sp-aside" :class="{ collapsed: isTablet && asideCollapsed }">
        <template v-if="asideCollapsed && isTablet">
          <button class="sp-aside-expand" title="展开来源列表" @click="asideCollapsed = false">»</button>
        </template>
        <template v-else>
          <div v-for="g in groupedRows" :key="g.fileName" class="sp-group">
            <div class="sp-group-name">📄 {{ g.fileName }}（{{ g.rows.length }}）</div>
            <button
              v-for="r in g.rows"
              :key="r.key"
              class="sp-row"
              :class="{ 'is-active': r.index === activeIndex, 'is-invalid': r.anchorState === 'invalid' }"
              :title="r.anchorState === 'invalid' ? '分片已失效，点击查看失败详情' : '预览原文并定位参考段落'"
              @click="selectRow(r.index)"
            >
              <span class="sp-row-line">
                <span class="sp-row-name">{{ r.fileName }}</span>
                <span v-if="r.score !== undefined" class="sp-row-score">{{ Math.round(r.score * 100) }}%</span>
              </span>
              <span class="sp-row-line">
                <span v-if="r.chunkType" class="sp-row-type">{{ r.chunkType }}</span>
                <span v-if="r.anchorState === 'invalid'" class="sp-row-invalid">✘ 分片已失效</span>
                <span v-else-if="r.anchorState === 'loading'" class="sp-row-loading">锚定中…</span>
                <span v-else class="sp-row-preview">预览</span>
              </span>
            </button>
          </div>
          <button
            v-if="isTablet"
            class="sp-aside-collapse"
            title="收起来源列表"
            @click="asideCollapsed = true"
          >
            « 收起列表
          </button>
        </template>
      </aside>

      <!-- 右栏：预览区（骨架 / 空态 / 失败卡片 / 路由） -->
      <section class="sp-main">
        <div v-if="!activeRow" class="sp-empty">
          <el-skeleton v-if="anyAnchorLoading" :rows="6" animated />
          <el-empty v-else description="从左侧选择来源查看原文预览" :image-size="90" />
        </div>

        <template v-else>
          <!-- STATE-306：高亮全 miss 且无页码 → 降级提示（预览本体保留） -->
          <div v-if="showMissHint" class="sp-miss-hint">
            <span>未能定位参考段落</span>
            <button class="sp-btn" title="跳转分片页查看原文" @click="jumpActive">跳转分片页</button>
          </div>

          <!-- STATE-305/307：失败卡片（五因四呈 + 聚合空态） -->
          <div v-if="activeFail" class="sp-fail-card">
            <div class="sp-fail-title">{{ failText }}</div>
            <div v-if="activeFail === 'no-permission'" class="sp-fail-sub">
              权限不足不可自愈，请联系知识库管理者提升角色（至少 viewer）
            </div>
            <div v-else-if="!allFileInvalid" class="sp-fail-sub">可切换其他条目继续预览，或跳转分片页查看原文</div>
            <button class="sp-btn sp-btn-primary" title="跳转知识库分片页" @click="jumpActive">跳转分片页</button>
          </div>

          <!-- Office 六格式 → OO 只读嵌入 + 插件下行高亮 -->
          <div v-else-if="route === 'office'" class="sp-preview-host">
            <OnlyOfficePreviewLite
              :key="`office-${activeFileId}`"
              :kb-id="activeKbId"
              :file="officeFile"
              :anchors="fileAnchors"
              :focus-index="officeFocusIndex"
              :page="officePage"
              @ready="previewReady = true"
              @error="onPreviewError"
              @anchor-result="onAnchorResult"
            />
          </div>

          <!-- PDF → PDF.js 页级定位（pageNumber 透传，不做文本高亮） -->
          <div v-else-if="route === 'pdf'" class="sp-preview-host">
            <PdfPageViewer
              :key="`pdf-${activeFileId}`"
              :kb-id="activeKbId"
              :file-id="activeFileId"
              :page="pdfPage"
              @ready="previewReady = true"
              @error="onPreviewError"
            />
          </div>

          <!-- md/txt → DocumentPreviewPanel chunks 视图定位命中分片 -->
          <div v-else-if="route === 'doc'" class="sp-preview-host sp-doc-host">
            <DocumentPreviewPanel
              :key="`doc-${activeFileId}`"
              :file="docFile"
              :kb-id="activeKbId"
              embedded
              initial-view="chunks"
              :focus-chunk-index="activeChunkIndex"
            />
          </div>

          <!-- 图片分片 → 切片图片网格（鉴权 blob URL） -->
          <div v-else-if="route === 'image'" class="sp-image-grid">
            <el-image
              v-for="(k, ki) in activeImageKeys"
              :key="ki"
              class="sp-image"
              :src="imageUrlOf(activeRow, k)"
              :alt="k"
              :preview-src-list="[imageUrlOf(activeRow, k)]"
              preview-teleported
              fit="cover"
              loading="lazy"
            />
            <div v-if="!activeImageKeys.length" class="sp-empty-note">该分片未携带切片图片</div>
          </div>

          <!-- 长尾格式 → 跳分片页引导卡片（#8 兜底） -->
          <div v-else class="sp-guide-card">
            <div class="sp-guide-title">该格式（{{ ext || '未知' }}）暂不支持面板内预览</div>
            <div class="sp-guide-sub">可跳转知识库分片页查看原文与深度加工入口</div>
            <button class="sp-btn sp-btn-primary" title="跳转知识库分片页" @click="jumpActive">跳转分片页</button>
          </div>
        </template>
      </section>
    </div>
  </el-drawer>
</template>

<style lang="scss" scoped>
$primary: #046a82;
$primary-light: #3996ae;
$text-primary: #151616;
$text-secondary: #4c4d4d;
$text-muted: #979999;
$border: #eef0f0;
$border-light: #f0f2f2;
$bg-card: #ffffff;
$bg-hover: #f5f7f7;

.sp-body {
  display: flex;
  height: 100%;
  gap: 0;
  overflow: hidden;

  &.is-mobile {
    flex-direction: column;
  }
}

// ── 左栏 ──
.sp-aside {
  width: 320px;
  flex-shrink: 0;
  border-right: 1px solid $border;
  padding: 8px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
  transition: width 0.15s ease;

  &.collapsed {
    width: 44px;
    align-items: center;
  }
}
.sp-group {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.sp-group-name {
  font-size: 12px;
  font-weight: 600;
  color: $text-secondary;
  padding: 2px 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.sp-row {
  display: flex;
  flex-direction: column;
  gap: 2px;
  text-align: left;
  background: $bg-card;
  border: 1px solid $border-light;
  border-radius: 6px;
  padding: 6px 8px;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;

  &:hover {
    background: $bg-hover;
    border-color: $primary-light;
  }
  &.is-active {
    border-color: $primary;
    background: rgba(4, 106, 130, 0.06);
  }
  &.is-invalid .sp-row-name {
    color: $text-muted;
  }
}
.sp-row-line {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.sp-row-name {
  font-size: 12px;
  font-weight: 500;
  color: $primary;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: 1;
  min-width: 0;
}
.sp-row-score {
  font-size: 11px;
  color: $text-muted;
  flex-shrink: 0;
}
.sp-row-type {
  font-size: 11px;
  color: $text-muted;
}
.sp-row-invalid {
  font-size: 11px;
  color: #d45a5a;
  flex-shrink: 0;
}
.sp-row-loading {
  font-size: 11px;
  color: $text-muted;
  flex-shrink: 0;
}
.sp-row-preview {
  font-size: 11px;
  color: $primary;
  flex-shrink: 0;
}
.sp-aside-collapse,
.sp-aside-expand {
  margin-top: auto;
  font-size: 12px;
  color: $text-muted;
  background: transparent;
  border: 1px solid $border;
  border-radius: 4px;
  cursor: pointer;
  padding: 2px 6px;
  &:hover { color: $primary; border-color: $primary-light; }
}

// ── ≤768 顶部下拉 ──
.sp-mobile-bar {
  padding: 8px;
  border-bottom: 1px solid $border;
  flex-shrink: 0;
}
.sp-mobile-select {
  width: 100%;
}

// ── 右栏 ──
.sp-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  padding: 12px;
  overflow: auto;
}
.sp-empty {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
}
.sp-empty-note {
  font-size: 12px;
  color: $text-muted;
}
.sp-preview-host {
  flex: 1;
  min-height: 360px;
  display: flex;
}
.sp-doc-host {
  overflow: hidden;
}
.sp-doc-host > * {
  flex: 1;
  min-width: 0;
}

// STATE-306 降级提示条
.sp-miss-hint {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  margin-bottom: 8px;
  font-size: 12px;
  color: $text-secondary;
  background: #fdf6ec;
  border: 1px solid #f3d19e;
  border-radius: 6px;
}

// STATE-305/307 失败卡片
.sp-fail-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border: 1px solid $border;
  border-radius: 8px;
  background: $bg-hover;
  padding: 24px;
  text-align: center;
}
.sp-fail-title {
  font-size: 14px;
  font-weight: 600;
  color: $text-primary;
}
.sp-fail-sub {
  font-size: 12px;
  color: $text-muted;
  max-width: 360px;
}

// 长尾引导卡片
.sp-guide-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border: 1px dashed $border;
  border-radius: 8px;
  padding: 24px;
  text-align: center;
}
.sp-guide-title {
  font-size: 13px;
  color: $text-secondary;
}
.sp-guide-sub {
  font-size: 12px;
  color: $text-muted;
}

.sp-btn {
  font-size: 12px;
  padding: 3px 10px;
  border: 1px solid $border;
  border-radius: 4px;
  background: $bg-card;
  color: $text-secondary;
  cursor: pointer;
  line-height: 1.6;
  transition: all 0.15s ease;
  &:hover { border-color: $primary-light; color: $primary; }
  &.sp-btn-primary {
    background: $primary;
    border-color: $primary;
    color: #fff;
    &:hover { background: $primary-light; color: #fff; }
  }
}

// ── 图片网格 ──
.sp-image-grid {
  flex: 1;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-content: flex-start;
}
.sp-image {
  width: 160px;
  height: 120px;
  border-radius: 6px;
  border: 1px solid $border;
  overflow: hidden;
  cursor: zoom-in;
  transition: transform 0.15s ease;
  &:hover { transform: scale(1.03); }
  :deep(img) { width: 100%; height: 100%; }
}

// 动效可达性：减少动态偏好下降级为静态
@media (prefers-reduced-motion: reduce) {
  .sp-row,
  .sp-image,
  .sp-btn,
  .sp-aside {
    transition: none;
  }
}

// ≤1024：抽屉 92% 由 JS 控制size；左栏折叠窄条
@media (max-width: 1024px) {
  .sp-aside { width: 260px; }
}
@media (max-width: 768px) {
  .sp-main { padding: 8px; }
}
</style>
