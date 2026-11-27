/**
 * unload 权限策略违规探针（idd-diagnose 2026-11-24 反馈回路）。
 *
 * 症状：会话中心来源预览打开时 DevTools 报
 *   plugins.js:40 [Violation] Permissions policy violation: unload is not allowed in this document.
 *
 * 回路：无头 Chrome 打开真实 OO 嵌入链，捕获 unload 权限策略违规（CDP Log 域 +
 * Playwright console 双通道——后者覆盖跨站 OOPIF 帧），并逐帧读取
 * document.permissionsPolicy.allowsFeature('unload')（策略事实，不依赖控制台文案）。
 *
 * 判据（退出码）：0 = 绿（FastRAG 插件 SDK 零 unload 注册）；1 = 红（复现 N 次）。
 * Document Server 自带代码的 unload 注册（编辑模式 app.js 的 window.onunload，在 DS
 * 镜像内、不在本仓）只报告不计入判据。
 *
 * 无头 Chrome 的新建 profile 拿不到 Finch 下发的弃用配置（unload 默认仍允许），须以
 * --enable-features DeprecateUnload 复现 Chrome 155+ / Edge 155+ 真实用户的默认档。
 *
 * 用法（cwd = fastrag-frontend）：
 *   node scripts/oo-unload-policy-probe.mjs --mode top|real|probe [--enable-features DeprecateUnload]
 *     [--runs N] [--wait MS] [--kb ID] [--file ID] [--sessions N] [--rows N] [--row-wait MS] [--dump]
 *   mode=top   顶层直载插件文档（不依赖后端/登录——最短回路）
 *   mode=real  登录 SPA → 会话中心 → 预览原文（用户真实路径，只读 view 模式）
 *   mode=probe __oo_probe.html 最小 DocsAPI 嵌入（编辑模式；DS 自带 app.js 的注册在此可见）
 */
import { chromium } from 'playwright-core'
import { createHmac } from 'node:crypto'

const argv = process.argv.slice(2)
const argOf = (name, fallback) => {
  const i = argv.indexOf(name)
  return i >= 0 && argv[i + 1] ? argv[i + 1] : fallback
}
const mode = argOf('--mode', 'top')
const runs = Number(argOf('--runs', '1'))
const waitMs = Number(argOf('--wait', mode === 'top' ? '4000' : '20000'))
const enableFeatures = argOf('--enable-features', '')
const disableFeatures = argOf('--disable-features', '')
const dump = argv.includes('--dump')

const VIOLATION_RE = /Permissions policy violation: unload is not allowed/i
/** FastRAG 自有插件目录（docker-compose 挂载为 sdkjs-plugins/fastrag-*） */
const OWNED_RE = /\/sdkjs-plugins\/fastrag-/
const PH_FRAME_RE = /sdkjs-plugins\/fastrag-preview-highlight/
// 任一 FastRAG 插件帧即载入 v1/plugins.js（DS 的 autostart 队列「上一个关闭才轮到下一个」）
const PLUGIN_FRAME_RE = /sdkjs-plugins\/fastrag-(preview-highlight|chunk-boundary)/
const DS = 'http://localhost:8082'
const shortUrl = (u) => String(u || '').replace(/^https?:\/\/[^/]+/, '').replace(/\/8\.3\.3-[0-9a-f]+/, '')

const browser = await chromium.launch({
  executablePath: process.env.OO_CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe',
  headless: true,
  args: [
    ...(enableFeatures ? [`--enable-features=${enableFeatures}`] : []),
    ...(disableFeatures ? [`--disable-features=${disableFeatures}`] : []),
  ],
})
console.log(`[loop] browser=${browser.version()} headless viewport=1600x900 network=no-throttle(localhost) mode=${mode} runs=${runs} enable-features=${enableFeatures || '(none)'} disable-features=${disableFeatures || '(none)'}`)

let red = 0
for (let run = 1; run <= runs; run++) {
  const ctx = await browser.newContext({ viewport: { width: 1600, height: 900 } })
  const page = await ctx.newPage()
  // 宿主侧上行记录器：插件回报/ping 经 window.top 直投宿主 window（跨源主通道）
  await page.addInitScript(() => {
    window.__phMsgs = []
    window.addEventListener('message', (e) => {
      const d = e && e.data
      if (d && typeof d === 'object' && /^oo-preview-highlight/.test(String(d.type))) {
        const extra = Array.isArray(d.anchors) ? ` anchorsLen=${d.anchors.length} first="${String(d.anchors[0] || '').slice(0, 36)}"` : ''
        window.__phMsgs.push(`${d.type}:${d.index !== undefined ? d.index : '-'}${d.state ? ':' + d.state : ''}${extra}`)
      }
    })
  })
  const cdp = await ctx.newCDPSession(page)
  const entries = []
  cdp.on('Log.entryAdded', ({ entry }) => {
    entries.push({ source: entry.source, level: entry.level, text: entry.text, url: entry.url || '', line: entry.lineNumber })
  })
  await cdp.send('Log.enable')
  const consoleLines = []
  page.on('console', (m) => {
    let loc = { url: '', lineNumber: 0 }
    try { loc = m.location() } catch { /* 无来源定位的条目 */ }
    consoleLines.push({ type: m.type(), url: loc.url || '', line: loc.lineNumber || 0, text: m.text().slice(0, 200) })
  })
  page.on('pageerror', (e) => consoleLines.push({ type: 'pageerror', url: '', line: 0, text: e.message.slice(0, 200) }))
  const netLog = []
  page.on('response', (r) => {
    if (/plugins\.json|sdkjs-plugins|web-apps\/apps\/api|onlyoffice/i.test(r.url())) {
      netLog.push(`${r.status()} ${r.request().resourceType()} ${r.url().slice(0, 150)}`)
    }
  })

  // 顶层 about:blank 的策略事实：不经任何响应头，直接反映浏览器对 unload 的默认允许面
  const blankPolicy = await page.evaluate(() => {
    const pp = document.permissionsPolicy || document.featurePolicy
    return pp ? pp.allowsFeature('unload') : null
  })

  try {
    if (mode === 'top') {
      await page.goto(`${DS}/sdkjs-plugins/fastrag-preview-highlight-v2/index.html`, { waitUntil: 'load', timeout: 30000 })
      await page.waitForTimeout(waitMs)
    } else if (mode === 'probe') {
      await page.goto(probeUrl(), { waitUntil: 'domcontentloaded', timeout: 30000 })
      await page.waitForTimeout(waitMs)
    } else {
      await realFlow(page)
    }
  } catch (e) {
    console.log(`[loop] run ${run}: flow error: ${String(e?.message || e).slice(0, 200)}`)
  }

  const frames = []
  for (const f of page.frames()) {
    try {
      frames.push(await f.evaluate(() => {
        const pp = document.permissionsPolicy || document.featurePolicy
        return { href: location.href, allowsUnload: pp ? pp.allowsFeature('unload') : null }
      }))
    } catch (e) {
      frames.push({ href: f.url(), allowsUnload: null, err: String(e?.message || e).slice(0, 80) })
    }
  }

  // 双通道可能记录同一事件：按「来源文件:行」去重后计数
  const seen = [
    ...entries.filter((v) => VIOLATION_RE.test(v.text)).map((v) => ({ url: v.url, line: v.line, text: v.text })),
    ...consoleLines.filter((c) => VIOLATION_RE.test(c.text)).map((c) => ({ url: c.url, line: c.line, text: c.text })),
  ]
  const bySource = new Map()
  for (const v of seen) bySource.set(`${shortUrl(v.url)}:${v.line + 1}`, v.text)
  const owned = [...bySource.keys()].filter((k) => OWNED_RE.test(k))
  const foreign = [...bySource.keys()].filter((k) => !OWNED_RE.test(k))

  const phFrames = frames.filter((f) => PH_FRAME_RE.test(f.href))
  const pluginFrames = frames.filter((f) => PLUGIN_FRAME_RE.test(f.href))
  const pluginLines = consoleLines.filter((c) => /\[OO(-PH)?\]/.test(c.text)).length
  const phLines = consoleLines.filter((c) => /\[OO-PH\]/.test(c.text)).length

  console.log(`-`.repeat(72))
  console.log(`[loop] run ${run}/${runs}`)
  console.log(`[loop]   about:blank(all pages, no header) allowsFeature('unload') = ${blankPolicy}`)
  console.log(`[loop]   frames=${frames.length}  pluginSdkFrames=${pluginFrames.length}  previewHighlightFrames=${phFrames.length}`)
  for (const f of frames.filter((f) => /sdkjs-plugins\/fastrag-|\/web-apps\/apps\/(documenteditor|api)/.test(f.href))) {
    console.log(`[loop]     frame allowsUnload=${f.allowsUnload}  ${shortUrl(f.href).slice(0, 110)}${f.err ? '  err=' + f.err : ''}`)
  }
  console.log(`[loop]   unload violations (distinct url:line) = ${bySource.size}  FastRAG plugin SDK = ${owned.length}  Document Server own code = ${foreign.length}`)
  for (const k of owned) console.log(`[loop]     FastRAG  ${k}`)
  for (const k of foreign) console.log(`[loop]     DS-own   ${k}`)
  for (const text of new Set(seen.map((v) => v.text))) console.log(`[loop]     text: "${text}"`)
  console.log(`[loop]   plugin functional signal: [OO]/[OO-PH] console lines=${pluginLines}  plugin frames=${pluginFrames.length} (preview-highlight=${phFrames.length})`)
  if (dump) for (const v of entries.filter((v) => v.source === 'violation')) console.log(`[loop]     (violation) [${v.level}] ${v.text.slice(0, 140)} @ ${shortUrl(v.url).slice(-80)}:${v.line + 1}`)
  if (mode !== 'top') {
    for (const l of netLog.slice(0, 14)) console.log(`[loop]     (net) ${l}`)
    for (const c of consoleLines.filter((c) => /error|pageerror|OO-PH|plugin/i.test(c.type + c.text)).slice(0, 14)) console.log(`[loop]     (console) ${c.type}|${shortUrl(c.url).slice(0, 70)}|${c.text.slice(0, 150)}`)
    for (const l of await iframeAttributes(page)) console.log(`[loop]     (iframe) ${l}`)
    if (mode === 'real') {
      const phMsgs = await page.evaluate(() => window.__phMsgs || []).catch(() => [])
      const maskGone = await page.evaluate(() => !document.querySelector('.oo-preview-lite__loading')).catch(() => null)
      const hintShown = await page.evaluate(() => !!document.querySelector('.sp-miss-hint')).catch(() => null)
      const tally = {}
      for (const m of phMsgs) {
        const mm = m.match(/^oo-preview-highlight-result:(\d+):(\w+)$/)
        if (mm) tally[mm[2]] = (tally[mm[2]] || 0) + 1
      }
      console.log(`[loop]   uplink at host (window.top): ${phMsgs.length}  states tally=${JSON.stringify(tally)}  pings=${phMsgs.filter((m) => m.startsWith('oo-preview-highlight-ping')).length}`)
      console.log(`[loop]   preview loading mask gone: ${maskGone}   miss hint shown: ${hintShown}`)
      // 定位效果观测：编辑器当前页码（若 >1 或变化说明视口发生了滚动）
      const editorFrame = page.frames().find((f) => /web-apps\/apps\/documenteditor\/main/.test(f.url()))
      if (editorFrame) {
        try {
          const pg = await editorFrame.evaluate(() => {
            const app = window.DE || window.SSE || window.PE
            const main = app && app.getController ? app.getController('Main') : null
            const api = main && main.api
            return api && typeof api.getCurrentPage === 'function' ? api.getCurrentPage() : null
          })
          console.log(`[loop]   editor current page after flow: ${pg}`)
        } catch { /* ignore */ }
      }
      for (const f of page.frames()) {
        if (PLUGIN_FRAME_RE.test(f.url())) {
          try { console.log(`[loop]   PH frame __phMsgs (自帧创建起): ${(await f.evaluate(() => (window.__phMsgs || []).slice(0, 4).join(' | '))) || '(nothing)'}`) } catch { /* frame gone */ }
        }
      }
    }
      // 帧拓扑：插件帧的父帧是谁 + 跨源索引访问编辑器子帧是否可行
      for (const f of page.frames()) {
        if (PLUGIN_FRAME_RE.test(f.url())) {
          console.log(`[loop]   PH parent frame: ${shortUrl(f.parentFrame()?.url() || '(none)').slice(0, 100)}`)
        }
      }
      const sprayProbe = await page.evaluate(() => {
        // 与组件同款查找：src 含 /web-apps/ 的 iframe（DocsAPI replaceChild 后 placeholder 已不存在）
        const el = document.querySelector('iframe[src*="/web-apps/"]')
        if (!el) return 'editor iframe NOT FOUND by src selector'
        const win = el.contentWindow
        const out = { srcTail: String(el.src).slice(-46), length: null, indexedType: null, postErr: '' }
        try { out.length = win.length } catch (e) { out.length = 'throw:' + String(e).slice(0, 60) }
        try { out.indexedType = typeof win[0] } catch (e) { out.indexedType = 'throw:' + String(e).slice(0, 60) }
        try { if (win[0]) win[0].postMessage({ type: 'oo-preview-highlight', anchors: ['probe'], focusIndex: null }, '*') } catch (e) { out.postErr = String(e).slice(0, 80) }
        return JSON.stringify(out)
      }).catch((e) => 'eval fail: ' + String(e).slice(0, 80))
      console.log(`[loop]   spray probe (host→editor children): ${sprayProbe}`)
      // 定位后路两段实测（E2E，2026-11-25）：
      // ① 文档真实标题锚 → SearchNext 命中 → scrolled 回报；② 不存在文本 + page:5 → 全 miss → goToPage(5) 跳页
      const sprayAnchors = async (anchors, payloadPage) => {
        await page.evaluate(({ anchors, page }) => {
          const el = document.querySelector('iframe[src*="/web-apps/"]')
          const w = el && el.contentWindow
          if (w) {
            for (let i = 0; i < w.length; i++) {
              try { w[i].postMessage({ type: 'oo-preview-highlight', anchors, focusIndex: null, page }, '*') } catch (e) { /* ignore */ }
            }
          }
        }, { anchors, page: payloadPage }).catch(() => { /* ignore */ })
      }
      await sprayAnchors(['第二部分：小微ICT标准化产品包'], null)
      await page.waitForTimeout(2000)
      await sprayAnchors(['zzqqnoexistxyzq'], 5)
      await page.waitForTimeout(12000) // 跨过插件 10s 看门狗窗口（cell/view 构建回调不返回时由看门狗补报）
      for (const f of page.frames()) {
        if (PLUGIN_FRAME_RE.test(f.url())) {
          try {
            const phState = await f.evaluate(() => {
              const msgs = window.__phMsgs || []
              const tally = {}
              for (const m of msgs) {
                const mm = m.match(/^oo-preview-highlight-result:(\d+):(\w+)$/)
                if (mm) tally[mm[2]] = (tally[mm[2]] || 0) + 1
              }
              // 在插件帧内直接合成同型 message 事件，检验本帧分发链（路1/路3）是否存活
              // 监听器存活实验：新注册监听器 + 同步派发，检验 addEventListener 通道是否被整体拔除
              let probeGot = false
              const probeFn = (e) => { if (e && e.data && e.data.__probe === 1) probeGot = true }
              window.addEventListener("message", probeFn)
              try { window.dispatchEvent(new MessageEvent("message", { data: { __probe: 1 } })) } catch (e) { /* ignore */ }
              window.removeEventListener("message", probeFn)
              var listenerAlive = probeGot
              try { window.dispatchEvent(new MessageEvent('message', { data: { type: 'oo-preview-highlight', anchors: ['zzqqnoexistxyzq'], page: 5 } })) } catch (e) { /* ignore */ }
              return JSON.stringify({ ver: window.__fastragPreviewVer || null, listenerAlive: listenerAlive, tally, hooked: !!(window.Asc && window.Asc.plugin && window.Asc.plugin.__fastragPreviewHooked), extHook: window.Asc && window.Asc.plugin ? typeof window.Asc.plugin.onExternalPluginMessage : 'n/a', last4: msgs.slice(-4) })
            })
            console.log(`[loop]   PH after live spray (①命中锚+②跳页载荷+帧内合成): ${phState}`)
            await page.waitForTimeout(2500)
            const after = await f.evaluate(() => {
              const msgs = window.__phMsgs || []
              const resultTail = msgs.filter((m) => m.startsWith('oo-preview-highlight-result')).slice(-6)
              return JSON.stringify({ resultTail })
            })
            console.log(`[loop]   PH frame-synthesized result tail: ${after}`)
          } catch { /* frame gone */ }
        }
      }
      // 定位效果终态观测：编辑器当前页（②应停在 page=5）
      const editorFrameAfter = page.frames().find((f) => /web-apps\/apps\/documenteditor\/main/.test(f.url()))
      if (editorFrameAfter) {
        try {
          const pg = await editorFrameAfter.evaluate(() => {
            const main = window.DE && window.DE.getController ? window.DE.getController('Main') : null
            const api = main && main.api
            return api && typeof api.getCurrentPage === 'function' ? api.getCurrentPage() : null
          })
          console.log(`[loop]   editor current page after live sprays (期望 5): ${pg}`)
        } catch { /* ignore */ }
      }
      // 编辑器帧内部原语盘点：DE.getController('Main').api（web-apps 惯例挂载点）
      const editorFrame = page.frames().find((f) => /web-apps\/apps\/documenteditor\/main/.test(f.url()))
      if (editorFrame) {
        try {
          // ① asc_findText（Ctrl+F 同机制）能否在 view 模式命中并滚动
          const findTest = await editorFrame.evaluate(() => {
            const main = window.DE && window.DE.getController ? window.DE.getController('Main') : null
            const api = main && main.api
            if (!api || typeof api.asc_findText !== 'function') return 'no DE.Main.api.asc_findText'
            const pageOf = () => {
              for (const k of ['asc_GetCurrentPageNumber', 'asc_GetCurrentPage']) {
                if (typeof api[k] === 'function') { try { return api[k]() } catch (e) { return 'throw' } }
              }
              return null
            }
            const before = pageOf()
            let res
            try { res = api.asc_findText('第一部分：小微ICT业务介绍', false, false, true) } catch (e) { return 'find throw: ' + String(e).slice(0, 90) }
            const after = pageOf()
            const kind = res === undefined ? 'undefined' : res === null ? 'null' : Array.isArray(res) ? 'array(len=' + res.length + ')' : typeof res
            const jumpers = ['asc_JumpToPageNumber', 'asc_JumpToPage', 'asc_gotoPage'].filter((k) => typeof api[k] === 'function')
            return JSON.stringify({ before, kind, after, jumpers })
          })
          console.log(`[loop]   asc_findText test → ${findTest}`)
          // ② 页级跳转原语实测：扫原型链（asc_* 方法大多在原型而非自有属性）
          const jumpTest = await editorFrame.evaluate(() => {
            const main = window.DE && window.DE.getController ? window.DE.getController('Main') : null
            const api = main && main.api
            if (!api) return 'no api'
            const sig = (k) => { try { return String(api[k]).slice(0, 220).replace(/\s+/g, ' ') } catch (e) { return '(unstr)' } }
            const out = {
              signatures: {
                pluginMethod_SearchAndReplace: sig('pluginMethod_SearchAndReplace'),
                pluginMethod_SearchNext: sig('pluginMethod_SearchNext'),
                goToPage: sig('goToPage'),
                getCurrentPage: sig('getCurrentPage'),
              },
            }
            const pageOf = () => { try { return api.getCurrentPage() } catch (e) { return 'throw:' + String(e).slice(0, 40) } }
            out.pageBefore = pageOf()
            try { api.goToPage(3); out.goToPage3 = 'ok pageAfter=' + pageOf() } catch (e) { out.goToPage3 = 'throw:' + String(e).slice(0, 80) }
            // 插件官方搜索桥：SearchAndReplace 传 replace 为 null/空应只搜索定位
            try {
              const r = api.pluginMethod_SearchAndReplace('第一部分：小微ICT业务介绍', null, false, false)
              out.searchAndReplace = 'returned=' + String(r).slice(0, 60) + ' pageAfter=' + pageOf()
            } catch (e) { out.searchAndReplace = 'throw:' + String(e).slice(0, 100) }
            try {
              const r2 = api.pluginMethod_SearchAndReplace('小微', null, false, false)
              out.searchShort = 'returned=' + String(r2).slice(0, 60) + ' pageAfter=' + pageOf()
            } catch (e) { out.searchShort = 'throw:' + String(e).slice(0, 100) }
            return JSON.stringify(out)
          })
          console.log(`[loop]   page jump test → ${jumpTest}`)
        } catch (e) { console.log(`[loop]   editor introspect failed: ${String(e?.message || e).slice(0, 140)}`) }
      }
  }

  // unload 判据：FastRAG SDK 零违规；real 模式附加功能面判据：PH 帧挂载且执行
  const featureOk = mode !== 'real' || (phFrames.length > 0 && phLines > 0)
  if (owned.length > 0 || (mode === 'real' && !featureOk)) red++
  console.log(`[loop] run ${run} verdict: ${owned.length > 0 ? 'RED — FastRAG 插件 SDK 复现 unload 权限策略违规' : featureOk ? 'GREEN — 零 unload 违规 + preview-highlight 帧已挂载执行' : 'GREEN(unload)/RED(功能面) — 零 unload 违规但 preview-highlight 帧未挂载'}`)
  await ctx.close()
}
await browser.close()
console.log(`[loop] repro rate: ${red}/${runs}`)
process.exit(red ? 1 : 0)

// ── probe 模式：与 oo-plugin-probe.mjs 同源的 raw 面签名 URL ──
function probeUrl() {
  // 2026-11-24 实测有效；失效时以 --kb/--file 覆盖（可从 onlyoffice/config 请求 URL 取得）
  const kbId = argOf('--kb', process.env.OO_PROBE_KB || '2123403288551411714')
  const fileId = argOf('--file', process.env.OO_PROBE_FILE || '2124860994486071297')
  const b64u = (buf) => Buffer.from(buf).toString('base64url')
  const nowSec = Math.floor(Date.now() / 1000)
  const header = b64u(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))
  const payload = b64u(JSON.stringify({ sub: JSON.stringify({ kbId, fileId, scope: 'onlyoffice-raw' }), iat: nowSec, exp: nowSec + 1800 }))
  const data = `${header}.${payload}`
  const sig = b64u(createHmac('sha256', Buffer.from('fastrag-onlyoffice-dev-secret-change-me', 'utf8')).update(data).digest())
  return `http://localhost:3000/__oo_probe.html?kbId=${kbId}&fileId=${fileId}&token=${data}.${sig}`
}

// ── real 模式：登录 SPA → 会话中心 → 找含知识来源的会话 → 预览原文 → 切到 Office 来源 ──
async function realFlow(page) {
  await page.goto('http://localhost:3000/login', { waitUntil: 'domcontentloaded', timeout: 30000 })
  const userInput = page.getByPlaceholder('请输入账号或邮箱')
  await userInput.waitFor({ state: 'visible', timeout: 20000 })
  await userInput.fill('admin')
  await page.getByPlaceholder('请输入密码').fill('admin123')
  await page.getByRole('button').filter({ hasText: /登\s*录/ }).first().click()
  await page.waitForTimeout(3000)
  console.log(`[real] after login url=${page.url()}`)

  await page.goto('http://localhost:3000/conversation', { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForTimeout(3000)
  const items = page.locator('[class*="session-item"]')
  const n = await items.count()
  console.log(`[real] conversation url=${page.url()} session items=${n}`)

  const maxSessions = Number(argOf('--sessions', '8'))
  const fromSession = Number(argOf('--from-session', '0'))
  for (let i = fromSession; i < Math.min(n, maxSessions); i++) {
    await items.nth(i).click()
    await page.waitForTimeout(2500)
    const header = page.getByText(/📚 知识来源/).first()
    if ((await header.count()) === 0) continue
    await header.click()
    await page.waitForTimeout(1000)
    const previewBtn = page.locator('.source-btn.source-btn-preview').first()
    if ((await previewBtn.count()) === 0) continue
    await previewBtn.click()
    await page.waitForTimeout(2500)
    const rows = page.locator('.sp-drawer .sp-row')
    const rowCount = await rows.count()
    console.log(`[real] session ${i}: opened preview panel, rows=${rowCount}`)
    // 逐条切来源直到 OO 编辑器挂载（非 Office 来源走 PDF/md 路由，无插件帧）
    const maxRows = Number(argOf('--rows', '8'))
    for (let r = 0; r < Math.min(rowCount, maxRows); r++) {
      if (r > 0) { await rows.nth(r).click(); await page.waitForTimeout(2500) }
      const fileName = (await page.locator('.sp-drawer .sp-row').nth(r).locator('.sp-row-name').first().innerText().catch(() => '?')).slice(0, 60)
      const found = await waitForPluginFrame(page, Number(argOf('--row-wait', '12000')))
      console.log(`[real]   row ${r} (${fileName}): ${found ? 'OO plugin frame mounted' : 'no plugin frame (non-Office or failed)'}`)
      if (found) {
        // 在插件帧内装消息探头：看下行是否真正抵达插件帧窗口
        const phFrame = page.frames().find((f) => PLUGIN_FRAME_RE.test(f.url()))
        if (phFrame) {
          try {
            await phFrame.evaluate(() => {
              window.__phTap = []
              window.addEventListener('message', (e) => {
                const d = e && e.data
                if (d && typeof d === 'object' && /oo-preview-highlight|plugin_init/.test(String(d.type || ''))) {
                  window.__phTap.push(`${d.type}${Array.isArray(d.anchors) ? ` anchorsLen=${d.anchors.length}` : ''}${d.data && Array.isArray(d.data.anchors) ? ` wrappedLen=${d.data.anchors.length}` : ''}`)
                }
              })
            })
            console.log('[real]   PH frame tap installed')
          } catch (e) { console.log(`[real]   PH tap failed: ${String(e?.message || e).slice(0, 80)}`) }
        }
      }
      if (found) {
        await page.waitForTimeout(waitMs)
        return
      }
    }
    await page.keyboard.press('Escape')
    await page.waitForTimeout(800)
  }
  console.log('[real] !! 未找到可打开 OO 预览的来源')
}

async function waitForPluginFrame(page, timeout) {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    if (page.frames().some((f) => PLUGIN_FRAME_RE.test(f.url()))) return true
    await page.waitForTimeout(500)
  }
  return false
}

// 链路上各 iframe 容器的 allow / sandbox 属性——排查显式策略限制（unload 被祖先容器收窄）
async function iframeAttributes(page) {
  const out = []
  const top = page.frames()[0]
  for (const f of await top.evaluate(() => [...document.querySelectorAll('iframe')].map((el) => ({ src: el.src, allow: el.getAttribute('allow'), sandbox: el.getAttribute('sandbox') }))).catch(() => [])) {
    out.push(`host→editor src=${String(f.src).slice(0, 70)} allow=${JSON.stringify(f.allow)} sandbox=${JSON.stringify(f.sandbox)}`)
  }
  const editor = page.frames().find((f) => /web-apps\/apps\/documenteditor\/main/.test(f.url()))
  if (!editor) return out
  for (const f of await editor.evaluate(() => [...document.querySelectorAll('iframe')].map((el) => ({ src: el.src, allow: el.getAttribute('allow'), sandbox: el.getAttribute('sandbox') }))).catch(() => [])) {
    out.push(`editor→plugin src=${f.src.slice(0, 110)} allow=${JSON.stringify(f.allow)} sandbox=${JSON.stringify(f.sandbox)}`)
  }
  return out
}
