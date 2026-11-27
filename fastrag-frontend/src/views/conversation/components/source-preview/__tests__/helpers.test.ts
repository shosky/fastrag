// 纯函数直测（tdd mock 边界：转换器/失败原因映射/路由分发禁 mock，一律真实现直测）。
// 追溯：S2 [转换]/[容忍] · S3 路由分发 · S6 失败映射 —— helpers.ts。
import { describe, expect, it } from 'vitest'
import {
  toSourceAnchor,
  classifyAnchorError,
  classifyConfigError,
  failReasonText,
  previewRouteOf,
  extOf,
} from '../helpers'

describe('toSourceAnchor（S2 转换：ChunkDto → SourceAnchor 三元组）', () => {
  it('ChunkDto 含 content/pageNumber/title 时映射三元组', () => {
    expect(
      toSourceAnchor({ content: '参考段落全文', pageNumber: 5, title: '第二章' }),
    ).toEqual({ content: '参考段落全文', pageNumber: 5, title: '第二章' })
  })

  it('pageNumber 缺省时（undefined/null/非数字）归一为 null，可空常态不报错', () => {
    // API-018 语义：docx 转换借页失败留空；xls/md/txt 恒空
    expect(toSourceAnchor({ content: 'c' }).pageNumber).toBeNull()
    expect(toSourceAnchor({ content: 'c', pageNumber: null }).pageNumber).toBeNull()
    expect(toSourceAnchor({ content: 'c', pageNumber: '3' }).pageNumber).toBeNull()
    expect(toSourceAnchor({ content: 'c', pageNumber: NaN }).pageNumber).toBeNull()
    expect(toSourceAnchor({ content: 'c', pageNumber: undefined }).pageNumber).toBeNull()
  })

  it('title 缺省与 content 缺省的兜底形状', () => {
    expect(toSourceAnchor({})).toEqual({ content: '', pageNumber: null, title: null })
    expect(toSourceAnchor(null).content).toBe('')
  })
})

// axios 语义锚点：HTTP 403 = 有 response.status 的 axios error；
// 网络失败 = 无 response 的 axios error（isAxiosError）；业务错误 = 纯 Error。
const http403 = Object.assign(new Error('无权限'), { response: { status: 403 } })
const networkError = Object.assign(new Error('Network Error'), { isAxiosError: true })
const businessError = new Error('服务异常') // HTTP 200 + code 500/404 经响应拦截器 reject 的形状

describe('classifyAnchorError（S6 映射：锚定查询失败）', () => {
  it('HTTP 403 → 无知识库权限', () => {
    expect(classifyAnchorError(http403)).toBe('no-permission')
  })
  it('网络失败（axios error 无 response）→ 服务不可达', () => {
    expect(classifyAnchorError(networkError)).toBe('service-unreachable')
  })
  it('业务错误（HTTP 200 + code 500 现状通用文案）→ 文件已删除或分片已失效（合并呈现）', () => {
    expect(classifyAnchorError(businessError)).toBe('deleted-or-invalid')
  })
})

describe('classifyConfigError（S6 映射：OO config 拉取失败）', () => {
  it('业务错误（OnlyOfficeController 503 未启用）→ 仅预览模式未开启', () => {
    expect(classifyConfigError(new Error('OnlyOffice 未启用（onlyoffice.enabled=false）'))).toBe(
      'preview-disabled',
    )
  })
  it('api.js/网络失败 → 服务不可达', () => {
    expect(classifyConfigError(networkError)).toBe('service-unreachable')
  })
  it('HTTP 403 → 无知识库权限', () => {
    expect(classifyConfigError(http403)).toBe('no-permission')
  })
})

describe('failReasonText（S6 四类呈现文案）', () => {
  it('四类原因一一对应 ui.md 数据映射文案', () => {
    expect(failReasonText('no-permission')).toBe('无知识库权限')
    expect(failReasonText('deleted-or-invalid')).toBe('文件已删除或分片已失效')
    expect(failReasonText('preview-disabled')).toBe('仅预览模式未开启')
    expect(failReasonText('service-unreachable')).toBe('服务不可达')
  })
})

describe('previewRouteOf + extOf（S3 预览路由分发）', () => {
  it('Office 六格式 → office（OO Lite）', () => {
    for (const ext of ['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx']) {
      expect(previewRouteOf(ext, false)).toBe('office')
    }
    expect(extOf('季度报告.DOCX')).toBe('docx')
  })
  it('pdf → pdf 页级定位；md/txt/markdown → doc chunks 视图', () => {
    expect(previewRouteOf('pdf', false)).toBe('pdf')
    expect(previewRouteOf('md', false)).toBe('doc')
    expect(previewRouteOf('txt', false)).toBe('doc')
    expect(extOf('手册.pdf')).toBe('pdf')
    expect(extOf('笔记.md')).toBe('md')
  })
  it('长尾（csv/html/音视频/无扩展名）→ guide 跳分片页兜底', () => {
    expect(previewRouteOf('csv', false)).toBe('guide')
    expect(previewRouteOf('html', false)).toBe('guide')
    expect(previewRouteOf('mp4', false)).toBe('guide')
    expect(previewRouteOf('', false)).toBe('guide')
  })
  it('imageKeys 存在 → image 网格（优先于扩展名）', () => {
    expect(previewRouteOf('pdf', true)).toBe('image')
    expect(previewRouteOf('csv', true)).toBe('image')
  })
  it('无扩展名/点尾扩展名 → 空串', () => {
    expect(extOf('无扩展名文件')).toBe('')
    expect(extOf('结尾点.')).toBe('')
    expect(extOf(undefined)).toBe('')
  })
})
