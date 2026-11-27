// ===========================================================================
// 来源预览域共享类型与纯函数（source-preview 链）
//
// - SourceRef / SourceAnchor / PreviewFailReason / AnchorHitState：契约类型
//   （对偶 modules/source-preview-frontend.md ## Contract）
// - toSourceAnchor：ChunkDto → SourceAnchor 三元组内联转换（API-018 v1.3.0；
//   pageNumber 可空是常态语义——docx 转换借页失败留空，ADR-0013）
// - 失败原因映射（STATE-305 四类呈现，禁 mock 直测）：
//   HTTP 403 → 无知识库权限；HTTP 200 + 业务错误 → 「文件已删除或分片已失效」
//   合并文案（API-018 现状不可区分）；网络失败 → 服务不可达；
//   OO config 业务错误 → 仅预览模式未开启（OnlyOfficeController 503）
// - previewRouteOf：按扩展名分发（快照 #7/#8）：Office 六格式 → OO Lite；
//   pdf → PDF.js 页级定位；md/txt → chunks 视图；图片分片 → 网格；其余长尾 → 跳分片页
//
// axios 语义锚点（utils/request.ts 响应拦截器）：业务错误（HTTP 200 + 非 200 code）
// reject 纯 Error（无 response）；HTTP 层错误（含 403）reject 原 axios error
//（有 response.status）；网络失败为无 response 的 axios error（isAxiosError）。
// ===========================================================================
import type { SourceItem } from '@/composables/useConversationStream'
import type { MessageReference } from '@/types/conversation'

/** 消息自带来源（流内 SourceItem / 历史 MessageReference 双形态） */
export type SourceRef = SourceItem | MessageReference

/** 单条参考段落锚（API-018 ChunkDto 投影；pageNumber 可空为硬语义） */
export interface SourceAnchor {
  content: string
  pageNumber: number | null
  title: string | null
}

/**
 * 预览失败原因（STATE-305 五因四呈——④文件已删除与⑤分片已失效现状合并）。
 * no-permission       → 「无知识库权限」（不可自愈，提示联系知识库管理者）
 * deleted-or-invalid  → 「文件已删除或分片已失效」（合并文案）
 * preview-disabled    → 「仅预览模式未开启」
 * service-unreachable → 「服务不可达」（网络失败 / api.js 加载失败）
 */
export type PreviewFailReason =
  | 'no-permission'
  | 'deleted-or-invalid'
  | 'preview-disabled'
  | 'service-unreachable'

/** 高亮逐锚回报状态（STATE-306 降级链可观测结果） */
export type AnchorHitState = 'highlighted' | 'scrolled' | 'missed'

/** 行内锚定状态：pending=未发起（含直接失效）/ loading / ready / invalid（STATE-302/303） */
export type AnchorState = 'pending' | 'loading' | 'ready' | 'invalid'

/** 预览路由分发结果（快照 #7/#8） */
export type PreviewRoute = 'office' | 'pdf' | 'doc' | 'image' | 'guide'

/** Office 六格式（OO 预览覆盖面） */
export const OFFICE_EXTENSIONS = ['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx'] as const

/** 文件名 → 小写扩展名（无扩展名返回空串） */
export function extOf(fileName: string | undefined): string {
  if (!fileName) return ''
  const dot = fileName.lastIndexOf('.')
  if (dot < 0 || dot === fileName.length - 1) return ''
  return fileName.slice(dot + 1).toLowerCase()
}

/**
 * 预览路由分发（纯函数，禁 mock 直测）。
 * 图片分片以 imageKeys 判定（消息自带字段，优先于扩展名——image 分片宿主文件可为任意格式）。
 */
export function previewRouteOf(ext: string, hasImageKeys: boolean): PreviewRoute {
  if (hasImageKeys) return 'image'
  if ((OFFICE_EXTENSIONS as readonly string[]).includes(ext)) return 'office'
  if (ext === 'pdf') return 'pdf'
  if (ext === 'md' || ext === 'txt' || ext === 'markdown') return 'doc'
  return 'guide'
}

/**
 * ChunkDto → SourceAnchor 三元组（API-018 v1.3.0）。
 * pageNumber/title 缺省（undefined/null/非数字）一律归一为 null——可空是常态语义。
 */
export function toSourceAnchor(dto: unknown): SourceAnchor {
  const d = (dto || {}) as Record<string, unknown>
  const pageNumber =
    typeof d.pageNumber === 'number' && Number.isFinite(d.pageNumber) ? d.pageNumber : null
  const title = typeof d.title === 'string' && d.title ? d.title : null
  return { content: typeof d.content === 'string' ? d.content : '', pageNumber, title }
}

/** 错误对象宽松形状（axios error / 纯 Error 双形态） */
interface ErrLike {
  isAxiosError?: boolean
  response?: { status?: number }
  message?: string
}

/** 是否「网络层失败」：axios error 且无响应（含超时/断网/DNS） */
function isNetworkError(err: unknown): boolean {
  const e = err as ErrLike | null
  return !!e && typeof e === 'object' && e.isAxiosError === true && !e.response
}

/** 是否 HTTP 403（无知识库权限——API-018 Errors 语义） */
function isHttp403(err: unknown): boolean {
  const e = err as ErrLike | null
  return !!e && typeof e === 'object' && e.response?.status === 403
}

/**
 * 锚定查询失败原因映射（STATE-305/303）：
 * HTTP 403 → no-permission；网络失败 → service-unreachable；
 * 业务错误（HTTP 200 + 非 200 code，reject 纯 Error）→ deleted-or-invalid
 *（现状 500 通用文案不可区分「文件已删除」与「分片已失效」，合并呈现）。
 */
export function classifyAnchorError(err: unknown): PreviewFailReason {
  if (isHttp403(err)) return 'no-permission'
  if (isNetworkError(err)) return 'service-unreachable'
  return 'deleted-or-invalid'
}

/**
 * OO config 拉取失败原因映射：
 * HTTP 403 → no-permission；网络失败 → service-unreachable；
 * 业务错误 → preview-disabled（OnlyOfficeController：未启用返回 503 业务码）。
 */
export function classifyConfigError(err: unknown): PreviewFailReason {
  if (isHttp403(err)) return 'no-permission'
  if (isNetworkError(err)) return 'service-unreachable'
  return 'preview-disabled'
}

/** 失败原因 → 卡片主文案（ui.md 数据映射四类呈现） */
export function failReasonText(reason: PreviewFailReason): string {
  switch (reason) {
    case 'no-permission':
      return '无知识库权限'
    case 'deleted-or-invalid':
      return '文件已删除或分片已失效'
    case 'preview-disabled':
      return '仅预览模式未开启'
    case 'service-unreachable':
      return '服务不可达'
  }
}
