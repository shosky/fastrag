<script setup lang="ts">
// ===========================================================================
// OnlyOfficePreviewLite —— OO 只读嵌入 + 插件下行高亮宿主（source-preview 链）
//
// 与 OnlyOfficeViewer 的复用边界（快照 #11）：复用 useOnlyOffice composable，
// 不复用组件——选区捕获桥（chunk-boundary 心跳/选区状态机）零带入；本组件只做
// 「下发/回报/降级决策」，高亮执行在服务端托管的 preview-highlight 插件内部。
//
// 不变量：
// - 强制覆盖 editorConfig.mode='view' + permissions.edit=false（纯只读，快照 #10，
//   编辑者角色打开同样只读）；customization 精简清单平移 OnlyOfficeViewer 现行集
// - 高亮协议（与 public/onlyoffice-plugin/preview-highlight/plugin.js 对偶，2026-11-24 诊断修正）：
//   下行 = 宿主对本 window postMessage {type:'onExternalPluginMessage', data:{type:
//     'oo-preview-highlight', anchors, focusIndex}}——api.js _onMessage 收到后经
//     _sendCommand 打进编辑器帧，编辑器按 guid 路由进插件帧（直投 iframe contentWindow
//     无任何路由，是死路）
//   上行 = 插件 window.top.postMessage 直投宿主 + window message / BroadcastChannel 兜底
//     {type:'oo-preview-highlight-result', index, state}（裸或 onExternalPluginMessageCallback 包裹）
//     + 插件存活 ping（chunk-boundary 心跳同模式）
// - 客户端 autostart：DS autostart 队列 = 客户端在前 + 服务端在后，逐个串行（上一个
//   关闭才轮到下一个）——仅服务端时常驻的 chunk-boundary 挡住 preview-highlight 永不
//   启动；宿主携 autostart=[PH-guid] 使 PH 队首（只读预览不需要选区桥，chunk-boundary
//   让位无碍）。仅传 guid 不带 pluginsData：插件对象仍取服务端完整清单（config.json），
//   不触发客户端清单抢占（OnlyOfficeViewer 注释警告的坑）
// - 降级链兜底（STATE-306）：插件失联（回报超时）→ 逐锚 missed 兜底回报
// - 关闭即销毁：onBeforeUnmount destroyEditor + 移除监听 + 关闭通道（STATE-301）
// ===========================================================================
import { ref, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { useOnlyOfficeEditor } from '@/composables/useOnlyOffice'
import * as api from '@/api'
import { classifyConfigError, type AnchorHitState, type PreviewFailReason } from './helpers'

const props = withDefaults(defineProps<{
  kbId: string
  /** Office 六格式文件（路由层已保证） */
  file: { id: string; name: string }
  /** 该文件全部参考段落锚文本（按来源条目序） */
  anchors: string[]
  /** 点列表条目：定位第 N 个锚；null=仅全部高亮 */
  focusIndex?: number | null
  /** 焦点分片页码（docx 借页/pptx 序号富化）；随下行载荷交插件 goToPage 页级定位——
   *  view 构建下插件内 doc.Search 不可用（社区版限制），锚级 SearchNext/页级跳转是仅存定位手段 */
  page?: number | null
}>(), {
  focusIndex: null,
  page: null,
})

const emit = defineEmits<{
  (e: 'ready'): void
  (e: 'error', reason: PreviewFailReason): void
  (e: 'anchorResult', index: number, state: AnchorHitState): void
}>()

const PLACEHOLDER_ID = 'oo-preview-lite-placeholder'

/** preview-highlight 插件 GUID（与 docker-data/onlyoffice/config/local.json autostart 同源） */
const PREVIEW_HIGHLIGHT_GUID = 'asc.{C7E5A9D1-4B2F-4E38-9A61-0D5C8B7E4F12}'

/** 与插件对偶的回报通道（插件 BroadcastChannel 同名） */
const RESULT_CHANNEL = 'fastrag-oo-preview-highlight'
/** 插件回报兜底超时：超时未收到任何回报 → 逐锚 missed（插件失联/未部署兜底） */
const RESULT_TIMEOUT_MS = 8000

const { init, destroy, isReady, error: ooError } = useOnlyOfficeEditor()

const loading = ref(true)
const progress = ref(0)
const docReady = ref(false)

const statusText = computed(() => {
  if (ooError.value) return `服务不可达：${ooError.value}`
  return loading.value ? `文档加载中… ${progress.value}%` : '就绪'
})

// ── 上行回报簿记：本轮已回报锚序 + 兜底定时器 ──
let reported = new Set<number>()
let awaitingResults = false
let fallbackTimer: ReturnType<typeof setTimeout> | null = null
let bc: BroadcastChannel | null = null
// ── 下行投递簿记（tryDeliver 重试 + ping 驱动补投，见 sendHighlight 注释坑 2） ──
let lastDownlink: { message: { type: string; anchors: string[]; focusIndex: number | null }; delivered: boolean } | null = null
let dlRetries = 0
let dlRetryTimer: ReturnType<typeof setTimeout> | null = null

function normalizeState(state: unknown): AnchorHitState {
  return state === 'highlighted' || state === 'scrolled' ? state : 'missed'
}

function onResultMessage(inner: any) {
  if (!inner || typeof inner !== 'object') return
  if (inner.type === 'oo-preview-highlight-result') {
    const idx = Number(inner.index)
    if (!Number.isFinite(idx)) return
    awaitingResults = false
    reported.add(idx)
    emit('anchorResult', idx, normalizeState(inner.state))
    return
  }
  if (inner.type === 'oo-preview-highlight-ping') {
    lastPingTs = Date.now()
    // ping = 插件帧已挂载且活着：若上一轮载荷因 children=0 落空，立即补投（坑 2 的确定性解）
    tryDeliver()
  }
}

let lastPingTs = 0

function onWindowMessage(e: MessageEvent) {
  try {
    const d: any = e?.data
    // OO api.js 官方包裹形状：{type:'onExternalPluginMessageCallback', data:{...}}
    const inner = d && d.type === 'onExternalPluginMessageCallback' && d.data ? d.data : d
    onResultMessage(inner)
  } catch {
    /* 绝不让回报消息异常打断宿主 */
  }
}

function onChannelMessage(e: MessageEvent) {
  try { onResultMessage((e as MessageEvent).data) } catch { /* ignore */ }
}

function openUplink() {
  try {
    bc = new BroadcastChannel(RESULT_CHANNEL)
    bc.onmessage = onChannelMessage
  } catch {
    bc = null // jsdom/老浏览器无 BroadcastChannel：window message 通道兜底
  }
  window.addEventListener('message', onWindowMessage)
}

function closeUplink() {
  if (bc) {
    try { bc.close() } catch { /* ignore */ }
    bc = null
  }
  window.removeEventListener('message', onWindowMessage)
}

// ── 下发：直投插件帧窗口。DS 8.3.3 实测无宿主→插件路由：api.js 的 onExternalPluginMessage
// 分支经 _sendCommand 打进编辑器帧后无人消费（帧网关注册表 init/openDocument/showMessage…
// 无此命令，sdk 插件管理器亦不转发）。宿主跨源拿不到插件帧的 DOM 引用，但 frames/数字
// 索引/postMessage 是跨源允许面：枚举编辑器 iframe 的直接子帧（即各插件帧）逐一投递，
// 插件按 payload.type 自取（其余帧无此监听，无害）。
// ⚠ 两个时序坑（2026-11-24 真容器实证）：
// 1. 编辑器 iframe 不能从 placeholder 里找：api.js 初始化用 replaceChild 把 placeholder
//    元素整个替换成 iframe（_createEditor），placeholder 在 init 后不复存在——按 src 特征全局查。
// 2. DS 在 onDocumentReady 之后才挂插件帧（autostart 跑在 post-load）：docReady 即发时
//    编辑器帧 children=0，载荷落空且锚定就绪后不再有第二次发送——投递必须「未送达即重试
//    + 收到插件 ping 立即补投」（ping = 插件帧已活着，补投必然可达）。
const DL_RETRY_MS = 1000
const DL_RETRY_MAX = 20

function sendHighlight() {
  if (!docReady.value) return
  const payload = {
    anchors: (props.anchors || []).map(a => String(a ?? '')),
    focusIndex: typeof props.focusIndex === 'number' ? props.focusIndex : null,
    page: typeof props.page === 'number' && props.page > 0 ? props.page : null,
  }
  lastDownlink = {
    message: { type: 'oo-preview-highlight', anchors: payload.anchors, focusIndex: payload.focusIndex, page: payload.page },
    delivered: false,
  }
  dlRetries = 0
  if (dlRetryTimer) clearTimeout(dlRetryTimer)
  tryDeliver()
  // 官方预留路由（api.js onExternalPluginMessage → _sendCommand）双发兜底：若未来 DS
  // 接通该链路，插件的 500ms 去重窗口会合并重复载荷
  try {
    window.postMessage({ type: 'onExternalPluginMessage', data: lastDownlink.message }, '*')
  } catch { /* 下发失败交由兜底定时器走 missed 降级 */ }
  // 本轮簿记复位 + 失联兜底：超时未收到任何回报 → 逐锚 missed
  reported = new Set<number>()
  awaitingResults = (payload.anchors.length || 0) > 0
  if (fallbackTimer) clearTimeout(fallbackTimer)
  if (awaitingResults) {
    fallbackTimer = setTimeout(() => {
      fallbackTimer = null
      if (!awaitingResults || !docReady.value) return
      awaitingResults = false
      payload.anchors.forEach((_, i) => {
        if (!reported.has(i)) emit('anchorResult', i, 'missed')
      })
    }, RESULT_TIMEOUT_MS)
  }
}

/** 把 lastDownlink 投进编辑器子帧；未送达（子帧未挂/投递抛错）则定时重试 */
function tryDeliver() {
  if (!lastDownlink || lastDownlink.delivered || !docReady.value) return
  if (dlRetryTimer) { clearTimeout(dlRetryTimer); dlRetryTimer = null }
  let sent = 0
  try {
    const editorEl = document.querySelector('iframe[src*="/web-apps/"]') as HTMLIFrameElement | null
    const editorWin = editorEl?.contentWindow
    if (editorWin) {
      for (let i = 0; i < editorWin.length; i++) {
        try { editorWin[i]?.postMessage(lastDownlink.message, '*'); sent++ } catch { /* 单帧失败不阻断其余帧 */ }
      }
    }
  } catch { /* 查找失败按未送达重试 */ }
  if (sent > 0) {
    lastDownlink.delivered = true
    return
  }
  if (++dlRetries <= DL_RETRY_MAX) dlRetryTimer = setTimeout(tryDeliver, DL_RETRY_MS)
}

// ── OO 生命周期 ──
async function loadDoc() {
  loading.value = true
  docReady.value = false
  progress.value = 10
  let config: Awaited<ReturnType<typeof api.getOnlyOfficeConfig>>
  try {
    config = await api.getOnlyOfficeConfig(props.kbId, props.file.id)
    progress.value = 40
  } catch (e) {
    loading.value = false
    emit('error', classifyConfigError(e))
    return
  }

  // ★ 强制只读覆盖（快照 #10）：无论后端按角色下发什么，预览一律 view + edit=false
  config.editorConfig = config.editorConfig || ({} as typeof config.editorConfig)
  config.editorConfig.mode = 'view'
  if (config.document) {
    config.document.permissions = { ...(config.document.permissions || {}), edit: false }
  }
  // UI 精简清单：OnlyOfficeViewer.vue 现行覆盖集平移（快照 #11 复用边界）
  config.editorConfig.customization = {
    ...(config.editorConfig.customization || {}),
    autosave: false,
    forcesave: false,
    compactHeader: true,
    compactToolbar: true,
    hideRulers: true,
    hideRightMenu: true,
    goback: false,
    help: false,
    feedback: false,
    about: false,
  }
  // ★ 客户端 autostart：DS 队列=客户端在前+服务端在后、逐个串行——PH guid 队首保证
  // preview-highlight 先于常驻 chunk-boundary 启动（只读预览用不到选区桥，其让位无碍）。
  // 仅传 guid 不带 pluginsData：插件对象仍取服务端完整清单，不触发客户端清单抢占。
  config.editorConfig.plugins = { autostart: [PREVIEW_HIGHLIGHT_GUID] }
  // ★ 生命周期回调必须挂 config 顶层：api.js 仅从顶层 config.events 读取分发——
  // editorConfig.events 下的回调永远不会被调用（曾致遮罩停在「文档加载中 90%」，2026-11-24 诊断）
  config.events = {
    onAppReady: () => {
      progress.value = 70
    },
    onDocumentReady: () => {
      loading.value = false
      docReady.value = true
      emit('ready')
      sendHighlight()
    },
    onError: () => {
      loading.value = false
      emit('error', 'service-unreachable')
    },
  }

  await nextTick()
  await init(PLACEHOLDER_ID, config)
  if (ooError.value || !isReady.value) {
    // api.js 加载失败 / DocsAPI 缺失 / 实例创建失败 → 服务不可达（STATE-305 ②）
    loading.value = false
    emit('error', 'service-unreachable')
    return
  }
  progress.value = 90
}

watch(
  () => props.file?.id,
  async () => {
    if (!props.file?.id || !props.kbId) return
    // 切换文件：先销毁旧实例再重建（STATE-301 不变量，S4 顺序断言）
    destroy()
    await loadDoc()
  },
)

// focusIndex 变化重发（点列表条目定位）；anchors 到位晚于 onDocumentReady 时补发；
// 焦点分片页码变化时重发（载荷带 page → 插件 goToPage 页级定位）
watch(
  () => props.focusIndex,
  () => sendHighlight(),
)
watch(
  () => props.anchors,
  () => sendHighlight(),
)
watch(
  () => props.page,
  () => sendHighlight(),
)

onMounted(async () => {
  openUplink()
  if (props.file?.id && props.kbId) await loadDoc()
})

onBeforeUnmount(() => {
  if (fallbackTimer) clearTimeout(fallbackTimer)
  fallbackTimer = null
  if (dlRetryTimer) clearTimeout(dlRetryTimer)
  dlRetryTimer = null
  lastDownlink = null
  awaitingResults = false
  closeUplink()
  destroy()
})
</script>

<template>
  <div class="oo-preview-lite">
    <div :id="PLACEHOLDER_ID" class="oo-preview-lite__iframe" />
    <div v-if="loading" class="oo-preview-lite__loading">
      <span>{{ statusText }}</span>
    </div>
  </div>
</template>

<style lang="scss" scoped>
$border: #eef0f0;

.oo-preview-lite {
  position: relative;
  width: 100%;
  height: 100%;
  min-height: 320px;
  background: #fff;
  border-radius: 4px;
  overflow: hidden;
}

.oo-preview-lite__iframe {
  width: 100%;
  height: 100%;
}

.oo-preview-lite__loading {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(255, 255, 255, 0.92);
  color: #909399;
  font-size: 13px;
  pointer-events: none;
  border: 1px solid $border;
  border-radius: 4px;
}
</style>
