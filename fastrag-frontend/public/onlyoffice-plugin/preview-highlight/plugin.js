/**
 * OnlyOffice Plugin: PreviewHighlight —— 来源预览高亮桥（后台型插件，无 UI）
 *
 * <p>职责：接收宿主页面（OnlyOfficePreviewLite）下发的锚文本集合，在编辑器内部
 * 逐锚搜索定位，着色为 best-effort，并把逐锚状态回报给宿主。</p>
 *
 * <p>通道裁决（design 期 spike 实证）：OO 8.3.3 宿主 DocsAPI 无 SearchAndHighlight 命中、
 * Builder API 未随编辑器打包为宿主可调方法——插件运行在编辑器内部，callCommand 拿到的
 * Api（编辑器内部搜索/着色能力）是唯一通道。所有内部调用逐级 try/catch 降级，
 * 绝不让插件异常打断编辑器。</p>
 *
 * <p>协议（与宿主 OnlyOfficePreviewLite.vue 对偶）：
 * - 下行：宿主对本 window postMessage {type:'onExternalPluginMessage', data:{type:
 *   'oo-preview-highlight', anchors, focusIndex, color}}——api.js 收到经 _sendCommand
 *   打进编辑器帧，编辑器按 guid 路由进本插件帧；本插件两路接收：
 *   Asc.plugin.onExternalPluginMessage（harness 注入的官方分发）/
 *   window message（同源直投兜底）
 *   ⚠ 不得定义 window.plugin_onMessage：harness 的 message 处理器一旦发现该全局，
 *   plugin_init 消息（编辑器 eval 注入 executeMethod/callCommand 实现的唯一通道）
 *   会改道进 plugin_onMessage 被 handlePayload 丢弃——SDK 方法永不就绪（2026-11-24
 *   诊断实证：插件停在 waitBootstrap、无 ping 无回报）
 * - 上行：{type:'oo-preview-highlight-result', index, state}
 *   state ∈ 'highlighted'（着色成功）| 'scrolled'（命中滚动但着色不可用）| 'missed'（搜不到）
 *   经 window.top.postMessage（跨源直投宿主，主通道）+ BroadcastChannel +
 *   parent.postMessage 多通道回报；另带存活 ping（chunk-boundary 心跳同模式，
 *   宿主可据此感知插件失联）。</p>
 */
;(function () {
  'use strict'

  window.__fastragPreviewVer = 'B9-selfheal'
  console.log('[OO-PH] plugin.js 执行（top）：init=', typeof window.Asc?.plugin?.init, 'ver=', window.__fastragPreviewVer)

  // ==================== 最早引导（竞态关键） ====================
  // 编辑器的 init 消息事件可能插在「harness script 与本 script 之间」的解析间隙派发——
  // init 定义必须在此同步完成（不能等重试循环）：先无条件补齐命名空间，再挂 init 空实现。
  window.Asc = window.Asc || {}
  window.Asc.plugin = window.Asc.plugin || {}
  if (!window.Asc.plugin.init) {
    window.Asc.plugin.init = function () {}
  }

  // ==================== 状态 ====================
  var bc = null
  var lastPayloadKey = ''
  var lastPayloadTs = 0
  var highlighting = false
  var callRound = 0
  /** callCommand 回调看门狗超时：部分构建命令体内抛错时回调永不返回（B9） */
  var CALL_WATCHDOG_MS = 10000

  try { bc = new BroadcastChannel('fastrag-oo-preview-highlight') } catch (e) { /* 广播不可用时由 postMessage 兜底 */ }

  function ensureSdk() {
    // 编辑器 init 消息会调用 Asc.plugin.init（必须定义，否则 SDK 抛 init is not a function——chunk-boundary 先例）
    if (window.Asc && window.Asc.plugin && !window.Asc.plugin.init) {
      window.Asc.plugin.init = function () {}
    }
  }

  // ==================== 上行回报 ====================
  // 宿主页面(:3000)与插件帧(:8082)跨源：BroadcastChannel 与 parent.postMessage
  // （编辑器帧，同样收不到任意 type）都被源隔离——window.top.postMessage 直投宿主
  // window 是唯一可达通道（2026-11-24 诊断实证；postMessage 跨源投递合法）
  function report(index, state) {
    var msg = { type: 'oo-preview-highlight-result', index: index, state: state }
    try { if (window.top) window.top.postMessage(msg, '*') } catch (e) {}
    try { if (bc) bc.postMessage(msg) } catch (e) {}
    try { parent.postMessage(msg, '*') } catch (e) {}
    // OO 官方回调包裹形状：宿主 api.js 收到后经 onExternalPluginMessageCallback 转发顶层 window
    try { parent.postMessage({ type: 'onExternalPluginMessageCallback', data: msg }, '*') } catch (e) {}
  }

  /** 存活 ping（chunk-boundary 心跳同模式）：插件被 OO 挂起/关闭时信号消失，宿主可感知 */
  function ping() {
    var msg = { type: 'oo-preview-highlight-ping' }
    try { if (window.top) window.top.postMessage(msg, '*') } catch (e) {}
    try { if (bc) bc.postMessage(msg) } catch (e) {}
    try { parent.postMessage({ type: 'onExternalPluginMessageCallback', data: msg }, '*') } catch (e) {}
  }

  // ==================== 编辑器定位后路（view 构建专用，2026-11-24 诊断实证） ====================
  // view 构建下 callCommand 内 doc.Search 不可用（内部数据未初始化，连字面锚都全 miss 且抛
  // TypeError）；但编辑器自身搜索对话框可用（view 下 Ctrl+F 工作）。插件帧与编辑器帧同源
  // （:8082），可直接取 DE.getController('Main').api：
  // - pluginMethod_SearchNext({searchString, matchCase}, forward)：纯搜索+选中+滚动，不改文档
  //   （⚠ 同族 pluginMethod_SearchAndReplace 会替换文档文本，严禁调用）
  // - goToPage(n)：页级跳转（分片带页码时的兜底定位）
  function editorApi() {
    try {
      var w = window.parent
      var app = w && (w.DE || w.SSE || w.PE) // word=DE / 表格=SSE / 演示=PE
      if (app && typeof app.getController === 'function') {
        var main = app.getController('Main')
        if (main && main.api) return main.api
      }
    } catch (e) { /* 跨源/时序失败按无后路处理 */ }
    return null
  }

  // 与 callCommand 函数体内的 normalizeAnchor 保持同一规则（该体被序列化无法共享闭包）
  function normalizeAnchor(raw) {
    var t = String(raw == null ? '' : raw)
    t = t.replace(/^#{1,6}\s+/gm, '')
    t = t.replace(/\*\*|__|~~|`{1,3}/g, '')
    t = t.replace(/^[ \t]*[-*+][ \t]+/gm, '')
    t = t.replace(/[|│]/g, ' ')
    t = t.replace(/\s+/g, ' ').trim()
    return t
  }

  /** 锚文本的定位候选序列：最长行 → 行内前缀 60/24/12（跨段全文在渲染文档里不连续，不作为候选） */
  function locateCandidates(raw) {
    var longest = ''
    var lines = String(raw == null ? '' : raw).split(/\n+/)
    for (var i = 0; i < lines.length; i++) {
      var ln = normalizeAnchor(lines[i])
      if (ln.length > longest.length) longest = ln
    }
    var cands = [longest, longest.slice(0, 60), longest.slice(0, 24), longest.slice(0, 12)]
    var out = []
    for (var j = 0; j < cands.length; j++) {
      if (cands[j] && out.indexOf(cands[j]) < 0) out.push(cands[j])
    }
    return out
  }

  /**
   * view 构建后路：用编辑器搜索对话框机制逐锚定位（命中即选中+滚动，返回 true）。
   * 全 miss 且载荷带页码时 goToPage 页级兜底。绝不抛出。
   */
  function locateViaEditorSearch(anchorTexts, missedIdxs, page, focusIndex) {
    var api = editorApi()
    if (!api) return
    var anyHit = false
    var focusHit = false
    for (var j = 0; j < missedIdxs.length; j++) {
      var i = missedIdxs[j]
      var cands = locateCandidates(anchorTexts[i])
      var hit = false
      for (var k = 0; k < cands.length && !hit; k++) {
        try { hit = api.pluginMethod_SearchNext({ searchString: cands[k], matchCase: false }, true) === true } catch (e) { hit = false }
      }
      anyHit = anyHit || hit
      focusHit = focusHit || (hit && i === focusIndex)
      report(i, hit ? 'scrolled' : 'missed')
    }
    // 焦点锚最后补一次搜索，让视口停在用户点的那一条上
    if (typeof focusIndex === 'number' && focusIndex >= 0 && anchorTexts[focusIndex]) {
      var fc = locateCandidates(anchorTexts[focusIndex])
      for (var m = 0; m < fc.length; m++) {
        try { if (api.pluginMethod_SearchNext({ searchString: fc[m], matchCase: false }, true) === true) { focusHit = true; break } } catch (e) { /* ignore */ }
      }
    }
    // 页级兜底：锚文本一个都没定位到但分片带页码 → 跳到该页
    if (!anyHit && typeof page === 'number' && page > 0 && typeof api.goToPage === 'function') {
      try { api.goToPage(page) } catch (e) { /* ignore */ }
    }
  }

  // ==================== 下行接收 ====================
  function handlePayload(payload) {
    if (!payload || payload.type !== 'oo-preview-highlight') return
    // 宿主双形状：裸 {type, anchors, focusIndex} 与 {type, data:{anchors, focusIndex}}——
    // 包裹形状取内层（OnlyOfficePreviewLite.vue postMessage 对偶协议）
    if (!Array.isArray(payload.anchors) && payload.data && typeof payload.data === 'object') {
      payload = payload.data
    }
    // 双形状（裸 + 包裹）可能三路重复到达：500ms 窗口内相同载荷去重，防止重复搜索回报
    var key = JSON.stringify([payload.anchors, payload.focusIndex, payload.page])
    var now = Date.now()
    if (key === lastPayloadKey && now - lastPayloadTs < 500) return
    lastPayloadKey = key
    lastPayloadTs = now

    var anchors = Array.isArray(payload.anchors) ? payload.anchors : []
    var focusIndex = typeof payload.focusIndex === 'number' ? payload.focusIndex : null
    var page = typeof payload.page === 'number' ? payload.page : null
    var color = typeof payload.color === 'string' && payload.color ? payload.color : '046A82'

    if (highlighting) return // 上一轮 callCommand 在途：丢弃本轮（宿主 focusIndex 变化会重发） // 上一轮 callCommand 在途：丢弃本轮（宿主 focusIndex 变化会重发）
    if (!anchors.length) return

    var sdk = window.Asc && window.Asc.plugin
    if (!sdk || typeof sdk.callCommand !== 'function') {
      // 无 callCommand（SDK 未就绪/版本差异）：逐锚 missed，绝不抛错
      for (var k = 0; k < anchors.length; k++) report(k, 'missed')
      return
    }

    highlighting = true
    // ⚠ 看门狗（B9，2026-11-25 诊断）：部分构建（cell/word view）的命令体在编辑器内部
    // 抛错时 callCommand 回调永不返回，highlighting 锁死 → 后续所有载荷被丢弃。
    // 10s 无回调 → 放锁 + 未回报锚补报 missed + 走编辑器搜索定位后路。
    var round = ++callRound
    setTimeout(function () {
      if (!highlighting || callRound !== round) return
            highlighting = false
      var missed = []
      for (var wi = 0; wi < anchors.length; wi++) { missed.push(wi); report(wi, 'missed') }
      try { locateViaEditorSearch(anchors, missed, page, focusIndex) } catch (e) { /* ignore */ }
    }, CALL_WATCHDOG_MS)
    try {
      // callCommand：函数体在编辑器内部执行（Api = 编辑器内部 API；搜索→着色 best-effort→Select 滚动）
      // ⚠ 函数体会被序列化进编辑器执行：不得引用外层闭包，normalizeAnchor 必须内联在函数体内
      window.Asc.plugin.callCommand(
        function (anchorTexts, focus, highlightColor) {
          // 锚文本是分片的 Markdown 序列化形态（# 标题、**加粗**、│ 表格、- 列表、\n 连接多段），
          // 与文档渲染文本（样式化、无标记符、段落分立）字面不同——原样或折叠空格后 doc.Search
          // 都会 miss（跨段空格在渲染文档里不存在）。搜索候选按行展开：全文 → 最长行 → 行内前缀，
          // 逐个尝试直到命中（2026-11-24 诊断实证：全 miss → 行级命中）。
          // ⚠ 函数体会被序列化进编辑器执行：不得引用外层闭包，normalize 内联在函数体内
          function normalizeAnchor(raw) {
            var t = String(raw == null ? '' : raw)
            t = t.replace(/^#{1,6}\s+/gm, '')        // 标题井号
            t = t.replace(/\*\*|__|~~|`{1,3}/g, '')  // 加粗/斜体/删除线/代码标记
            t = t.replace(/^[ \t]*[-*+][ \t]+/gm, '') // 无序列表符
            t = t.replace(/[|│]/g, ' ')               // 表格竖线
            t = t.replace(/\s+/g, ' ').trim()
            return t
          }
          var states = []
          var doc = Api.GetDocument()
          for (var i = 0; i < anchorTexts.length; i++) {
            var st = 'missed'
            try {
              var raw = String(anchorTexts[i] == null ? '' : anchorTexts[i])
              var full = normalizeAnchor(raw)
              var longest = ''
              var lines = raw.split(/\n+/)
              for (var li = 0; li < lines.length; li++) {
                var ln = normalizeAnchor(lines[li])
                if (ln.length > longest.length) longest = ln
              }
              var candidates = [full, longest, longest.slice(0, 60), longest.slice(0, 24), longest.slice(0, 12)]
              var ranges = null
              for (var ci = 0; ci < candidates.length && !(ranges && ranges.length); ci++) {
                var c = candidates[ci]
                if (!c) continue
                try { ranges = doc.Search(c) } catch (eS) { ranges = null }
              }
              if (ranges && ranges.length) {
                try {
                  ranges[0].SetHighlight(highlightColor)
                  st = 'highlighted'
                } catch (eHL) {
                  st = 'scrolled' // view 构建不可写时着色失败，命中仍可滚动定位
                }
                try {
                  if (focus === i) ranges[0].Select() // 选中即滚动到该锚（focusIndex 定位）
                } catch (eSel) { /* ignore */ }
              }
            } catch (e2) {
              st = 'missed'
            }
            states.push(st)
          }
          return states
        },
        [anchors.map(function (a) { return a == null ? '' : String(a) }), focusIndex, color],
        false,
        function (ret) {
          highlighting = false
          var states = Array.isArray(ret) ? ret : []
          var missedIdxs = []
          for (var i = 0; i < anchors.length; i++) {
            var s = states[i]
            var norm = s === 'highlighted' || s === 'scrolled' ? s : 'missed'
            if (norm === 'missed') missedIdxs.push(i)
            report(i, norm)
          }
          // view 构建后路：doc.Search 全空时用编辑器搜索对话框机制逐锚定位（命中即选中+滚动）
          if (missedIdxs.length) locateViaEditorSearch(anchors, missedIdxs, page, focusIndex)
        }
      )
    } catch (e) {
      highlighting = false
      // callCommand 本身抛错：逐锚 missed 兜底 + 编辑器搜索后路，插件存活
      var missed = []
      for (var j = 0; j < anchors.length; j++) { missed.push(j); report(j, 'missed') }
      try { locateViaEditorSearch(anchors, missed, page, focusIndex) } catch (e2) { /* 绝不打断编辑器 */ }
    }
  }

  /** 三路接收去重入口 */
  function onMessageLike(data) {
    var payload = data
    if (typeof data === 'string') {
      try { payload = JSON.parse(data) } catch (e) { return }
    }
    if (!payload || typeof payload !== 'object') return
    // OO api.js 路由形状：{type:'onExternalPluginMessage', data:{...}} → 取内层
    if (payload.type === 'onExternalPluginMessage' && payload.data) payload = payload.data
    try { handlePayload(payload) } catch (e) { /* 绝不让插件异常打断编辑器 */ }
  }

  // 路 1：现代 SDK 官方回调（OO api.js 将外部消息路由到插件）
  function ensureExternalHook() {
    if (window.Asc && window.Asc.plugin && typeof window.Asc.plugin.callCommand === 'function'
      && !window.Asc.plugin.__fastragPreviewHooked) {
      window.Asc.plugin.__fastragPreviewHooked = true
      window.Asc.plugin.onExternalPluginMessage = onMessageLike
    }
  }

  // 路 2（已移除）：window.plugin_onMessage 会劫持 harness 的 plugin_init 处理
  // （r 处理器见 plugin_onMessage 即改道，eval 注入 SDK 方法实现被丢弃），永不定义。

  // 路 3：裸 window message（同源/直投兜底）+ 自愈轮询。
  // ⚠ 实证（2026-11-25 cell 构建）：sdk 注入 harness 后会移除「早期注册」的 message 监听
  // （新注册的可收、早注册的收不到，宿主下行随之全灭）——故用哨兵自检：每 2s 自派发一次
  // 探针事件，若本路监听已失效立即重挂；重复投递由 handlePayload 500ms 去重窗口吸收。
  var __l3Alive = false
  function registerInboundListener() {
    try {
      window.addEventListener('message', function (e) {
        __l3Alive = true
        try { onMessageLike(e && e.data !== undefined ? e.data : null) } catch (err) { /* 绝不让插件异常打断编辑器 */ }
      })
    } catch (e) { /* ignore */ }
  }
  registerInboundListener()
  setInterval(function () {
    if (!__l3Alive) registerInboundListener()
    __l3Alive = false
    try { window.dispatchEvent(new MessageEvent('message', { data: { __l3ping: 1 } })) } catch (e) { /* ignore */ }
  }, 2000)

  // ==================== 启动（chunk-boundary 同模式：等 SDK 就绪，永不打断编辑器） ====================
  ;(function waitBootstrap() {
    ensureSdk()
    ensureExternalHook()
    if (!waitBootstrap.__logged && window.Asc && window.Asc.plugin && window.Asc.plugin.callCommand) {
      waitBootstrap.__logged = true
      console.log('[OO-PH] SDK 就绪，高亮桥待命（callCommand 可用）')
    }
    if (window.Asc && window.Asc.plugin && (window.Asc.plugin.callCommand || window.Asc.plugin.executeMethod)) {
      ping()
      setInterval(ensureExternalHook, 2000) // SDK 迟到就绪时补挂官方回调
      setInterval(ping, 5000)
    } else {
      setTimeout(waitBootstrap, 500)
    }
  })()
})()
