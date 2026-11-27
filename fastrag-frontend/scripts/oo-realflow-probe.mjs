/**
 * 真实全流程探针（source-preview 诊断，2026-11-22）：
 * 登录 SPA → 会话中心 → 打开带知识来源的会话 → 点击「预览原文」→
 * 枚举全部 frame + 捕获全帧 console，断言 preview-highlight 插件帧的 [OO-PH] 日志。
 */
import { chromium } from 'playwright-core'

const waitMs = Number((process.argv.find(a=>a==='--wait')?.[1]) ?? process.env.OO_REAL_WAIT ?? 15000)
const browser = await chromium.launch({
  executablePath: 'C:/Program Files/Google/Chrome/Application/chrome.exe',
  headless: true,
})
const logs = []
const ctx = await browser.newContext({ viewport: { width: 1600, height: 900 } })
const page = await ctx.newPage()
page.on('console', (m) => {
  let u = ''
  try { u = m.location().url } catch {}
  const tag = u.includes('preview-highlight') ? 'PH' : u.includes('chunk-boundary') ? 'CB' : 'host'
  const line = `[C-${tag}] ${m.text().slice(0, 160)}`
  logs.push(line)
  if (/OO-PH|preview-highlight|TypeError|plugin script/.test(line)) console.log(line)
})
page.on('pageerror', (e) => { const l = `[PAGEERROR] ${e.message.slice(0,200)}`; logs.push(l); console.log(l) })

await page.goto('http://localhost:3000/login', { waitUntil: 'domcontentloaded', timeout: 30000 })
const userInput = page.getByPlaceholder('请输入账号或邮箱')
try { await userInput.waitFor({ state: 'visible', timeoutMs: 20000 }) } catch (e) { console.log('[flow] login input not visible:', e.message.slice(0,80)) }
await userInput.fill('admin')
await page.getByPlaceholder('请输入密码').fill('admin123')
await page.getByRole('button').filter({ hasText: /登\s*录|登录/ }).first().click()
await page.waitForTimeout(3000)
console.log('[flow] after login url=', page.url())

await page.goto('http://localhost:3000/conversation', { waitUntil: 'domcontentloaded', timeout: 30000 })
await page.waitForTimeout(3000)
console.log('[flow] conversation url=', page.url())

const E2E = process.env.OO_E2E === '1'
if (!E2E) {
  // 老路径：遍历既有会话找知识来源
  const items = page.locator('[class*="session-item"]')
  const n = await items.count()
  console.log('[flow] session items =', n)
  let opened = false
  for (let i = 0; i < Math.min(n, 6); i++) {
    await items.nth(i).click()
    await page.waitForTimeout(2500)
    const hasSrc = await page.getByText('知识来源', { exact: false }).count()
    console.log(`[flow] item ${i}: 知识来源 count =`, hasSrc)
    if (hasSrc > 0) {
      await page.getByText(/📚 知识来源/).first().click()
      await page.waitForTimeout(1200)
      opened = true
      break
    }
  }
  if (!opened) console.log('[flow] !! 未找到含知识来源的会话')
} else {
  // E2E 新对话：新建 → 选小微知识库 → 提问 → 等回答与来源
  await page.getByRole('button', { name: /新建对话|新对话/ }).first().click()
  await page.waitForTimeout(2000)
  await page.locator('.kb-picker-btn').click()
  await page.waitForTimeout(1500)
  const kbItem = page.locator('.kb-item').filter({ hasText: '小微知识库' }).first()
  if ((await kbItem.count()) === 0) { console.log('[flow][FATAL] 未找到小微知识库条目'); process.exit(1) }
  await kbItem.click()
  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)
  const composer = page.getByPlaceholder('输入您的问题...（输入 @ 唤起技能）')
  await composer.fill('文档里说了什么？请简要回答')
  await composer.press('Control+Enter')
  console.log('[flow] question sent, waiting for answer...')
  // 等回答与来源块出现（最多 90s）
  for (let i = 0; i < 30; i++) {
    await page.waitForTimeout(3000)
    const hasSrc = await page.getByText('知识来源', { exact: false }).count()
    const streaming = await page.locator('.send-button.stop').count()
      if (hasSrc > 0 && streaming === 0) { console.log(`[flow] sources ready after ${(i+1)*3}s`); break }
  }
  const diag = await page.evaluate(
    "JSON.stringify({ kbCount: (document.querySelector('.kb-count')||{}).textContent || '0', tail: document.body.innerText.slice(-600) })",
  )
  console.log('[DIAG-PAGE]', diag)
  await page.getByText(/📚 知识来源/).first().click()
  await page.waitForTimeout(1500)
  const previewBtn = page.getByText('预览原文', { exact: false }).first()
  try { await previewBtn.click({ timeout: 8000 }); console.log('[flow] clicked 预览原文 (new conversation)') } catch (e) { console.log('[flow] 预览原文 not found:', e.message.slice(0,80)) }
  await page.waitForTimeout(waitMs)
}

// 页面状态转储
const pageState = await page.evaluate(
  "JSON.stringify({ drawer: !!document.querySelector('.el-drawer'), ooIframes: document.querySelectorAll('iframe').length, failText: (document.body.innerText.match(/仅预览模式未开启|服务不可达|无知识库权限|文件已删除或分片已失效|分片已失效|未能定位参考段落/g)||[]).join('|'), phBtn: (document.body.innerText.match(/预览原文/g)||[]).length })",
)
console.log('[STATE]', pageState)

// 枚举全部 frame
const frames = page.frames()
console.log('='.repeat(60))
console.log(`[DIAG] frames(${frames.length}):`)
for (const f of frames) console.log(`[DIAG]   ${f.url().slice(0, 140)}`)
const ph = frames.find((f) => /preview-highlight/.test(f.url()))
if (ph) {
  try {
    const info = await ph.evaluate(() => ({
      init: typeof window.Asc?.plugin?.init,
      harness: typeof window.plugin_onMessage,
      callCommand: typeof window.Asc?.plugin?.callCommand,
    }))
    console.log('[DIAG] preview-highlight frame state:', JSON.stringify(info))
  } catch (e) { console.log('[DIAG] PH frame evaluate failed:', e.message.slice(0,100)) }
} else {
  console.log('[DIAG] !! preview-highlight frame NOT FOUND')
}
const phLogs = logs.filter((l) => l.includes('[C-PH]'))
console.log(`[DIAG] PH console lines: ${phLogs.length}`)
for (const l of phLogs.slice(0, 8)) console.log('   ', l)
const errs = logs.filter((l) => /PAGEERROR|TypeError/.test(l))
console.log(`[DIAG] TypeError/pageerror lines: ${errs.length}`)
for (const l of errs.slice(0, 5)) console.log('   ', l.slice(0, 160))
await browser.close()
process.exit(0)
