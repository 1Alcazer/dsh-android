//! Embedded Desktop-Parity + Mobile-Native DSH 0.2.3-alpha.3 Workstation UI.
//! Uses @deepseek-ai/dsh-web-frontend aesthetics, Montserrat typography,
//! SQLite FTS5 search, live OpenCode Zen/Go/Free & DeepSeek model catalog,
//! forkpty() Bash 5.3 terminal, QuickJS PTC REPL, CoW Reality Studio & WASM JIT.

pub const INDEX_HTML: &str = r####"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />
<title>DeepSeek Harness · ARM64 Workstation</title>
<link rel="icon" type="image/svg+xml" href="/favicon-dark.svg" />
<style>
@font-face{font-family:Montserrat;font-style:normal;font-weight:300;font-display:swap;src:url(/assets/fonts/montserrat-light-Cvd2VjE_.woff2) format("woff2")}
@font-face{font-family:Montserrat;font-style:normal;font-weight:400;font-display:swap;src:url(/assets/fonts/montserrat-regular-DYep38cA.woff2) format("woff2")}
@font-face{font-family:Montserrat;font-style:normal;font-weight:500;font-display:swap;src:url(/assets/fonts/montserrat-medium-B4OyO9CN.woff2) format("woff2")}

:root {
  --bg-base: #ffffff;
  --bg-elev: #f6f7f9;
  --bg-card: #ffffff;
  --bg-hover: rgba(15,17,21,.05);
  --txt-1: #0f1115;
  --txt-2: #4b5059;
  --txt-3: #81858c;
  --border: rgba(0,0,0,.10);
  --brand: #4d6bfe;
  --brand-soft: rgba(77,107,254,.12);
  --cyan: #0891b2;
  --green: #059669;
  --amber: #d97706;
  --red: #dc2626;
  --mono: ui-monospace, "SF Mono", "JetBrains Mono", Menlo, Consolas, monospace;
}
body[data-ds-dark-theme] {
  --bg-base: #0f1115;
  --bg-elev: #151922;
  --bg-card: #1a1f2b;
  --bg-hover: rgba(255,255,255,.06);
  --txt-1: #f9fafb;
  --txt-2: #cfd3d6;
  --txt-3: #8b929d;
  --border: rgba(255,255,255,.11);
  --brand: #4d6bfe;
  --brand-soft: rgba(77,107,254,.18);
  --cyan: #22d3ee;
  --green: #10b981;
  --amber: #f59e0b;
  --red: #ef4444;
}

*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html,body{margin:0;padding:0;height:100%;background:var(--bg-base);color:var(--txt-1);font-family:Montserrat,-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;font-size:13.5px;overflow:hidden}
button,input,select,textarea{font-family:inherit;color:inherit}

.shell{display:flex;flex-direction:column;height:100dvh;width:100vw}
.topbar{height:48px;min-height:48px;display:flex;align-items:center;justify-content:space-between;padding:0 10px;border-bottom:1px solid var(--border);background:var(--bg-elev);gap:8px;z-index:20}
.tb-left,.tb-right{display:flex;align-items:center;gap:6px;min-width:0}
.brand{display:flex;align-items:center;gap:7px;font-weight:600;letter-spacing:.02em;white-space:nowrap}
.brand img{width:20px;height:20px;border-radius:5px}
.badge{font-size:10.5px;padding:2px 7px;border-radius:99px;border:1px solid var(--border);background:var(--bg-card);color:var(--txt-2);font-family:var(--mono);white-space:nowrap}
.badge.brand{background:var(--brand-soft);border-color:rgba(77,107,254,.4);color:#7fa0ff;cursor:pointer}
.badge.ok{background:rgba(16,185,129,.14);border-color:rgba(16,185,129,.35);color:var(--green)}
.icon-btn{background:var(--bg-card);border:1px solid var(--border);border-radius:8px;padding:5px 9px;font-size:12px;cursor:pointer;display:inline-flex;align-items:center;gap:4px;white-space:nowrap}
.icon-btn:hover{background:var(--bg-hover)}
.icon-btn.pri{background:var(--brand);border-color:var(--brand);color:#fff}
.icon-btn.ok{background:rgba(16,185,129,.18);border-color:var(--green);color:var(--green)}
.icon-btn.warn{background:rgba(245,158,11,.15);border-color:var(--amber);color:var(--amber)}

.workspace{flex:1;display:flex;min-height:0;position:relative;overflow:hidden}
.sidebar{width:265px;min-width:265px;border-right:1px solid var(--border);background:var(--bg-elev);display:flex;flex-direction:column;min-height:0;transition:margin .18s ease}
.sidebar.collapsed{margin-left:-265px}
.center{flex:1;min-width:0;display:flex;flex-direction:column;background:var(--bg-base);position:relative}
.workbench{width:410px;min-width:410px;border-left:1px solid var(--border);background:var(--bg-elev);display:flex;flex-direction:column;min-height:0;transition:margin .18s ease}
.workbench.collapsed{margin-right:-410px}

@media (max-width:959px){
  .sidebar{position:absolute;top:0;bottom:0;left:0;z-index:30;box-shadow:8px 0 28px rgba(0,0,0,.45)}
  .sidebar.collapsed{margin-left:-280px}
  .workbench{position:absolute;top:0;bottom:0;right:0;width:min(100vw,430px);min-width:0;z-index:30;box-shadow:-8px 0 28px rgba(0,0,0,.45)}
  .workbench.collapsed{margin-right:-450px}
  .hide-sm{display:none!important}
}

.side-hdr{padding:10px;border-bottom:1px solid var(--border);display:flex;flex-direction:column;gap:7px}
.filter-row{display:flex;gap:4px}
.filter-pill{flex:1;font-size:11px;padding:4px 6px;border-radius:6px;border:1px solid var(--border);background:transparent;cursor:pointer;color:var(--txt-3)}
.filter-pill.active{background:var(--brand-soft);color:var(--txt-1);border-color:rgba(77,107,254,.4)}
.sess-list{flex:1;overflow-y:auto;padding:6px;display:flex;flex-direction:column;gap:4px}
.sess-item{padding:8px 9px;border-radius:9px;border:1px solid transparent;cursor:pointer;display:flex;flex-direction:column;gap:4px}
.sess-item:hover{background:var(--bg-hover)}
.sess-item.active{background:var(--brand-soft);border-color:rgba(77,107,254,.38)}
.sess-top{display:flex;align-items:center;justify-content:space-between;gap:6px;font-weight:500;font-size:12.5px}
.sess-title{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.sess-acts{display:flex;gap:4px;opacity:.75}
.sess-acts button{border:none;background:none;padding:2px 4px;cursor:pointer;font-size:11px;border-radius:4px}
.sess-acts button:hover{background:var(--bg-hover)}
.fts-box{max-height:190px;overflow-y:auto;border-bottom:1px solid var(--border);background:var(--bg-card);padding:6px;display:none;flex-direction:column;gap:5px}
.fts-hit{padding:6px;border-radius:7px;border:1px solid var(--border);font-size:11.5px;cursor:pointer}
.fts-hit mark{background:var(--brand-soft);color:var(--cyan);padding:0 2px;border-radius:3px}

/* Center Chat Stream */
.chat-scroll{flex:1;overflow-y:auto;padding:14px 16px;display:flex;flex-direction:column;gap:12px}
.empty-hero{margin:auto;max-width:520px;text-align:center;display:flex;flex-direction:column;align-items:center;gap:12px;padding:20px 10px}
.chips{display:flex;flex-wrap:wrap;justify-content:center;gap:7px}
.chip{padding:7px 11px;border-radius:99px;border:1px solid var(--border);background:var(--bg-elev);font-size:12px;cursor:pointer}
.chip:hover{border-color:var(--brand);background:var(--brand-soft)}

.msg{max-width:860px;width:fit-content;padding:10px 13px;border-radius:12px;line-height:1.5;word-break:break-word}
.msg.user{align-self:flex-end;max-width:86%;background:var(--brand);color:#fff}
.msg.assistant{align-self:flex-start;width:100%;background:var(--bg-elev);border:1px solid var(--border)}
.msg.tool{align-self:flex-start;width:100%;font-family:var(--mono);font-size:11.5px;background:var(--bg-card);border:1px solid var(--border);border-left:3px solid var(--cyan)}
.msg.reason{align-self:flex-start;width:100%;font-size:12px;color:var(--txt-2);background:var(--bg-card);border:1px solid var(--border);border-left:3px solid var(--amber)}
.md-code{position:relative;margin:7px 0;background:#090c12;color:#e2e8f0;border:1px solid var(--border);border-radius:8px;overflow:hidden}
.md-code-hdr{display:flex;justify-content:space-between;align-items:center;padding:4px 9px;background:rgba(255,255,255,.04);font-size:10.5px;font-family:var(--mono);color:#94a3b8}
.md-code pre{margin:0;padding:9px;overflow:auto;font-family:var(--mono);font-size:11.5px;max-height:290px;white-space:pre-wrap}

.composer-wrap{border-top:1px solid var(--border);background:var(--bg-elev);padding:9px 12px calc(9px + env(safe-area-inset-bottom));display:flex;flex-direction:column;gap:7px;position:relative}
.slash-pop{position:absolute;bottom:100%;left:12px;right:12px;max-width:440px;background:var(--bg-card);border:1px solid var(--border);border-radius:10px;box-shadow:0 -8px 24px rgba(0,0,0,.35);display:none;flex-direction:column;overflow:hidden;z-index:25}
.slash-item{padding:7px 11px;display:flex;justify-content:space-between;font-size:12px;cursor:pointer;border-bottom:1px solid var(--border)}
.slash-item:hover{background:var(--brand-soft)}
.att-strip{display:flex;gap:6px;flex-wrap:wrap}
.att-pill{display:inline-flex;align-items:center;gap:6px;padding:4px 8px;border-radius:8px;background:var(--bg-card);border:1px solid var(--border);font-size:11px}
.att-pill img{width:24px;height:24px;border-radius:4px;object-fit:cover}
.comp-row{display:flex;gap:7px;align-items:flex-end}
textarea,input[type=text],input[type=password],select{background:var(--bg-card);border:1px solid var(--border);border-radius:9px;padding:8px 10px;font-size:13px;outline:none;width:100%}
textarea{resize:none;min-height:42px;max-height:130px;line-height:1.4}
textarea:focus,input:focus,select:focus{border-color:var(--brand)}
.comp-meta{display:flex;justify-content:space-between;align-items:center;gap:6px;flex-wrap:wrap;font-size:11px;color:var(--txt-3)}

/* Right Workbench Tabs */
.wb-tabs{display:flex;overflow-x:auto;border-bottom:1px solid var(--border);padding:4px 6px;gap:4px;scrollbar-width:none}
.wb-tabs::-webkit-scrollbar{display:none}
.wb-tab{border:1px solid transparent;background:none;padding:6px 9px;border-radius:7px;font-size:11.5px;font-weight:500;color:var(--txt-3);cursor:pointer;white-space:nowrap}
.wb-tab.active{background:var(--brand-soft);color:var(--txt-1);border-color:rgba(77,107,254,.35)}
.wb-body{flex:1;min-height:0;overflow-y:auto;padding:10px;display:none;flex-direction:column;gap:9px}
.wb-body.active{display:flex}
.panel-card{background:var(--bg-card);border:1px solid var(--border);border-radius:11px;padding:10px;display:flex;flex-direction:column;gap:7px}
.panel-hdr{display:flex;justify-content:space-between;align-items:center;font-weight:600;font-size:12px;color:var(--cyan)}
.file-row{display:flex;justify-content:space-between;align-items:center;padding:5px 7px;border-radius:6px;cursor:pointer;font-size:12px;font-family:var(--mono)}
.file-row:hover{background:var(--bg-hover)}
.pty-screen{background:#070a0f;color:#d6deeb;font-family:var(--mono);font-size:11.5px;line-height:1.35;border:1px solid var(--border);border-radius:9px;padding:9px;height:280px;overflow-y:auto;white-space:pre-wrap;word-break:break-all}
.softkeys{display:flex;flex-wrap:wrap;gap:4px}
.softkeys button{padding:4px 8px;font-size:11px;font-family:var(--mono);border-radius:6px;border:1px solid var(--border);background:var(--bg-card);cursor:pointer}
.model-list{max-height:220px;overflow-y:auto;display:flex;flex-direction:column;gap:4px}
.model-opt{padding:7px 9px;border-radius:8px;border:1px solid var(--border);cursor:pointer;display:flex;justify-content:space-between;align-items:center;gap:8px;font-size:12px}
.model-opt.active{border-color:var(--brand);background:var(--brand-soft)}
.step-row{display:flex;justify-content:space-between;align-items:center;padding:6px 8px;border-radius:7px;background:var(--bg-elev);border:1px solid var(--border);font-size:11.5px;gap:6px}
.stat-kv{display:flex;justify-content:space-between;font-size:11.5px;padding:3px 0;border-bottom:1px solid var(--border)}
</style>
</head>
<body data-ds-dark-theme="1">
<div class="shell">
  <header class="topbar">
    <div class="tb-left">
      <button class="icon-btn" id="toggleSideBtn" title="Sessions">☰</button>
      <div class="brand">
        <img src="/favicon-dark.svg" onerror="this.style.display='none'" alt="" />
        <span>DeepSeek Harness</span>
        <span class="badge hide-sm">0.2.3-alpha.3 · ARM64</span>
      </div>
    </div>
    <div class="tb-right">
      <span class="badge brand" id="topModelPill" onclick="openWorkbench('models')">loading...</span>
      <span class="badge ok hide-sm" id="topCowBadge">CoW 0</span>
      <button class="icon-btn" id="themeBtn" title="Toggle Dark/Light Theme">◐</button>
      <button class="icon-btn" id="toggleWbBtn">Workbench ⧉</button>
      <button class="icon-btn hide-sm" id="browserBtn">↗</button>
    </div>
  </header>

  <div class="workspace">
    <!-- Left Sidebar: Sessions + SQLite FTS5 Search -->
    <aside class="sidebar collapsed" id="sidebar">
      <div class="side-hdr">
        <button class="icon-btn pri" style="width:100%;justify-content:center" id="newSessBtn">+ New Session</button>
        <input type="text" id="ftsSearchIn" placeholder="SQLite FTS5 search transcripts..." />
        <div class="filter-row">
          <button class="filter-pill active" data-f="active">Active</button>
          <button class="filter-pill" data-f="pinned">Pinned</button>
          <button class="filter-pill" data-f="archived">Archived</button>
        </div>
      </div>
      <div class="fts-box" id="ftsResults"></div>
      <div class="sess-list" id="sessList"></div>
      <div style="padding:8px;border-top:1px solid var(--border);display:flex;gap:5px">
        <button class="icon-btn" style="flex:1;justify-content:center;font-size:11px" onclick="exportSession('md')">Export MD</button>
        <button class="icon-btn" style="flex:1;justify-content:center;font-size:11px" onclick="exportSession('json')">JSONL</button>
      </div>
    </aside>

    <!-- Center: Streaming Chat & Multimodal Composer -->
    <section class="center" id="dropZone">
      <div class="chat-scroll" id="chatLog">
        <div class="empty-hero" id="emptyHero">
          <div style="font-size:18px;font-weight:600">DSH Hybrid 0.2.3 · Native ARM64 Workstation</div>
          <div style="font-size:12.5px;color:var(--txt-2)">Pure Zig NEON + C11/C++20 CoW + Rust HTTP/WS + Bash 5.3 + Git 2.56 + Ripgrep + QuickJS-NG ES2023 + SQLite FTS5. Zero proot, zero Node.js overhead.</div>
          <div class="chips">
            <button class="chip" onclick="quickPrompt('/demo uname -a && bash --version | head -n1 && git --version && rg --version | head -n1')">Check Native Toolchain</button>
            <button class="chip" onclick="quickPrompt('Inspect this workspace with project_recon')">Workspace Recon</button>
            <button class="chip" onclick="quickPrompt('/ptc dsh.ls(\'.\')')">Run QuickJS PTC Script</button>
            <button class="chip" onclick="quickPrompt('Run 4-way cow_speculate demo test')">4-Way CoW Speculate</button>
            <button class="chip" onclick="openWorkbench('models')">Switch OpenCode / DeepSeek Model</button>
          </div>
        </div>
      </div>

      <div class="composer-wrap">
        <div class="slash-pop" id="slashPop">
          <div class="slash-item" onclick="applySlash('/demo ')"><span><b>/demo</b> &lt;shell cmd&gt;</span><span>0 tokens native bash</span></div>
          <div class="slash-item" onclick="applySlash('/ptc ')"><span><b>/ptc</b> &lt;js&gt;</span><span>QuickJS-NG ES2023 PTC</span></div>
          <div class="slash-item" onclick="openWorkbench('cow');hideSlash()"><span><b>/cow</b></span><span>Open Transactional Reality</span></div>
          <div class="slash-item" onclick="openWorkbench('pty');hideSlash()"><span><b>/term</b></span><span>Open Bash 5.3 PTY</span></div>
          <div class="slash-item" onclick="openWorkbench('models');hideSlash()"><span><b>/model</b></span><span>OpenCode / DeepSeek Catalog</span></div>
        </div>
        <div class="att-strip" id="attStrip"></div>
        <input type="file" id="fileInput" multiple style="display:none" />
        <div class="comp-row">
          <button class="icon-btn" id="attachBtn" title="Upload files or images" style="height:42px">📎</button>
          <textarea id="promptIn" placeholder="Ask DSH or type / for quick tools, paste images, or attach files..."></textarea>
          <button class="icon-btn warn" id="stopBtn" style="height:42px;display:none">■</button>
          <button class="icon-btn pri" id="sendBtn" style="height:42px;padding:0 14px">↑</button>
        </div>
        <div class="comp-meta">
          <span id="compStatus">Ready · Native CoW + JIT armed</span>
          <span id="compEffort" style="cursor:pointer" onclick="openWorkbench('models')">Configure Provider &amp; Keys ⚙</span>
        </div>
      </div>
    </section>

    <!-- Right Workbench Studio -->
    <aside class="workbench collapsed" id="workbench">
      <div class="wb-tabs">
        <button class="wb-tab active" data-tab="files">Files</button>
        <button class="wb-tab" data-tab="git">Git</button>
        <button class="wb-tab" data-tab="pty">Terminal</button>
        <button class="wb-tab" data-tab="ptc">PTC JS</button>
        <button class="wb-tab" data-tab="cow">CoW</button>
        <button class="wb-tab" data-tab="jit">WASM JIT</button>
        <button class="wb-tab" data-tab="models">Models</button>
        <button class="wb-tab" data-tab="stats">Goals &amp; Sys</button>
      </div>

      <!-- 1. Files Explorer & Editor -->
      <div class="wb-body active" id="tab-files">
        <div class="panel-card">
          <div class="panel-hdr">
            <span>Workspace Explorer</span>
            <div style="display:flex;gap:4px">
              <button class="icon-btn" style="padding:2px 7px;font-size:11px" onclick="loadFiles('..')">Up</button>
              <button class="icon-btn" style="padding:2px 7px;font-size:11px" onclick="loadFiles(curDir)">↻</button>
            </div>
          </div>
          <div style="font-family:var(--mono);font-size:11px;color:var(--txt-3)" id="filesPwd">.</div>
          <div id="filesList" style="max-height:220px;overflow-y:auto"></div>
        </div>
        <div class="panel-card" style="flex:1;min-height:210px">
          <div class="panel-hdr">
            <span id="editorPath">Select a file</span>
            <button class="icon-btn ok" style="padding:3px 9px;font-size:11px" id="saveFileBtn">Save</button>
          </div>
          <textarea id="fileEditor" style="flex:1;min-height:170px;font-family:var(--mono);font-size:11.5px;white-space:pre;overflow:auto"></textarea>
        </div>
      </div>

      <!-- 2. Git Control -->
      <div class="wb-body" id="tab-git">
        <div class="panel-card">
          <div class="panel-hdr">
            <span>Git Repository (<span id="gitBranch">—</span>)</span>
            <button class="icon-btn" style="padding:3px 8px;font-size:11px" onclick="refreshGit()">↻ Refresh</button>
          </div>
          <pre id="gitStatusOut" style="font-family:var(--mono);font-size:11px;background:#070a0f;color:#e2e8f0;padding:8px;border-radius:8px;max-height:160px;overflow:auto;margin:0"></pre>
        </div>
        <div class="panel-card">
          <div class="panel-hdr"><span>Working Diff</span></div>
          <pre id="gitDiffOut" style="font-family:var(--mono);font-size:11px;background:#070a0f;color:#93c5fd;padding:8px;border-radius:8px;max-height:200px;overflow:auto;margin:0"></pre>
        </div>
        <div class="panel-card">
          <div class="panel-hdr"><span>Recent Commits</span></div>
          <pre id="gitLogOut" style="font-family:var(--mono);font-size:11px;background:#070a0f;color:#cbd5e1;padding:8px;border-radius:8px;max-height:140px;overflow:auto;margin:0"></pre>
        </div>
      </div>

      <!-- 3. Native Interactive forkpty() Bash 5.3 Terminal -->
      <div class="wb-body" id="tab-pty">
        <div class="panel-card">
          <div class="panel-hdr">
            <span>Bash 5.3 Native PTY (<span id="ptyStat">Disconnected</span>)</span>
            <div style="display:flex;gap:4px">
              <button class="icon-btn ok" style="padding:3px 8px;font-size:11px" onclick="connectPty(true)">Connect</button>
              <button class="icon-btn" style="padding:3px 8px;font-size:11px" onclick="document.getElementById('ptyScreen').textContent=''">Clear</button>
            </div>
          </div>
          <div class="pty-screen" id="ptyScreen" tabindex="0"></div>
          <div class="softkeys">
            <button onclick="sendPtyRaw('\x03')">Ctrl+C</button>
            <button onclick="sendPtyRaw('\t')">Tab</button>
            <button onclick="sendPtyRaw('\x1b[A')">↑</button>
            <button onclick="sendPtyRaw('\x1b[B')">↓</button>
            <button onclick="sendPtyLine('ls -la')">ls -la</button>
            <button onclick="sendPtyLine('git status -sb')">git</button>
            <button onclick="sendPtyLine('qjs -v; rg --version | head -n1')">tools</button>
          </div>
          <div style="display:flex;gap:6px">
            <input type="text" id="ptyCmdIn" placeholder="Type command and press Enter..." style="font-family:var(--mono);font-size:12px" />
            <button class="icon-btn pri" onclick="submitPtyLine()">Run</button>
          </div>
        </div>
      </div>

      <!-- 4. QuickJS-NG ES2023 Programmatic Tool Calling REPL -->
      <div class="wb-body" id="tab-ptc">
        <div class="panel-card">
          <div class="panel-hdr">
            <span>QuickJS-NG ES2023 PTC Sandbox</span>
            <button class="icon-btn pri" style="padding:4px 10px;font-size:11px" onclick="runPtc()">Execute JS</button>
          </div>
          <div style="font-size:11px;color:var(--txt-3)">Globals: <code>dsh.read</code>, <code>dsh.write</code>, <code>dsh.ls</code>, <code>dsh.grep</code>, <code>dsh.bash</code>, <code>dsh.readJson</code>, <code>console.log</code></div>
          <textarea id="ptcCode" style="min-height:150px;font-family:var(--mono);font-size:11.5px">const entries = dsh.ls('.');
console.log('Workspace entries:', entries.length);
const ver = dsh.bash('git --version');
({ files: entries.slice(0, 8), git: ver.output.trim() });</textarea>
          <pre id="ptcOut" style="font-family:var(--mono);font-size:11px;background:#070a0f;color:#6ee7b7;padding:8px;border-radius:8px;max-height:220px;overflow:auto;margin:0"></pre>
        </div>
      </div>

      <!-- 5. Transactional Reality Copy-on-Write Studio -->
      <div class="wb-body" id="tab-cow">
        <div class="panel-card">
          <div class="panel-hdr">
            <span>Transactional Reality (CoW + SQLite)</span>
            <div style="display:flex;gap:4px">
              <button class="icon-btn" style="padding:3px 7px;font-size:11px" onclick="snapCow()">+ Snapshot</button>
              <button class="icon-btn ok" style="padding:3px 7px;font-size:11px" id="proxyBtn" onclick="toggleProxy()">2PC Proxy: OFF</button>
            </div>
          </div>
          <div id="cowTimeline" style="display:flex;flex-direction:column;gap:5px"></div>
          <pre id="cowOut" style="font-family:var(--mono);font-size:11px;background:#070a0f;color:#cbd5e1;padding:8px;border-radius:8px;max-height:130px;overflow:auto;margin:0;display:none"></pre>
        </div>
        <div class="panel-card">
          <div class="panel-hdr"><span>4-Way Parallel Speculation</span><button class="icon-btn pri" style="padding:3px 8px;font-size:11px" onclick="runSpeculate()">Fork 4</button></div>
          <input type="text" id="sb1" value="echo 'strategy_A' > spec.txt && false" style="font-family:var(--mono);font-size:11px" />
          <input type="text" id="sb2" value="echo 'strategy_B' > spec.txt && true" style="font-family:var(--mono);font-size:11px" />
          <input type="text" id="sb3" value="echo 'strategy_C' > spec.txt && false" style="font-family:var(--mono);font-size:11px" />
          <input type="text" id="sb4" value="echo 'strategy_D' > spec.txt && false" style="font-family:var(--mono);font-size:11px" />
          <input type="text" id="sbVerify" value="grep -q 'strategy_B' spec.txt" style="font-family:var(--mono);font-size:11px" />
          <pre id="specOut" style="font-family:var(--mono);font-size:11px;background:#070a0f;color:#6ee7b7;padding:8px;border-radius:8px;max-height:140px;overflow:auto;margin:0;display:none"></pre>
        </div>
        <div class="panel-card">
          <div class="panel-hdr"><span>2PC Outbox (<span id="outboxCnt">0</span>)</span><button class="icon-btn warn" style="padding:3px 8px;font-size:11px" onclick="flushOutbox()">Flush Staged</button></div>
          <div id="outboxList" style="font-size:11px;color:var(--txt-2)">No staged HTTP mutations.</div>
        </div>
      </div>

      <!-- 6. Trace-to-WASM JIT -->
      <div class="wb-body" id="tab-jit">
        <div class="panel-card">
          <div class="panel-hdr"><span>Trace-to-WASM JIT Compiler</span><button class="icon-btn pri" style="padding:3px 8px;font-size:11px" onclick="compileSampleWasm()">+ Compile Sample</button></div>
          <div id="jitList" style="display:flex;flex-direction:column;gap:6px"></div>
        </div>
        <div class="panel-card">
          <div class="panel-hdr"><span>Profiler Candidates</span></div>
          <div id="jitCand" style="font-size:11.5px;color:var(--txt-2)">Repeating multi-step tool sequences crystallize automatically into .wasm bytecode.</div>
        </div>
      </div>

      <!-- 7. Models & OpenCode Zen / Go / Free + DeepSeek Settings -->
      <div class="wb-body" id="tab-models">
        <div class="panel-card">
          <div class="panel-hdr"><span>Provider &amp; Account</span></div>
          <label style="font-size:11px;color:var(--txt-3)">Provider Preset</label>
          <select id="cfgProv" onchange="onProviderPresetChange()"></select>
          <label style="font-size:11px;color:var(--txt-3)">API Base URL</label>
          <input type="text" id="cfgUrl" placeholder="https://opencode.ai/zen/v1" />
          <label style="font-size:11px;color:var(--txt-3)">Protocol</label>
          <select id="cfgProto">
            <option value="auto">Auto (OpenCode Zen/Go per-model routing)</option>
            <option value="openai">OpenAI Chat Completions (/chat/completions)</option>
            <option value="anthropic">Anthropic Messages (/messages)</option>
            <option value="responses">OpenAI Responses API (/responses)</option>
          </select>
          <label style="font-size:11px;color:var(--txt-3)">Selected Model ID</label>
          <input type="text" id="cfgModel" placeholder="big-pickle" />
          <label style="font-size:11px;color:var(--txt-3)">API Key (for your OpenCode Zen / Go / DeepSeek / OpenRouter account)</label>
          <input type="password" id="cfgKey" placeholder="sk-... or leave empty for public free/local" />
          <div style="display:grid;grid-template-columns:1fr 1fr;gap:6px">
            <div>
              <label style="font-size:11px;color:var(--txt-3)">Thinking Effort</label>
              <select id="cfgEffort"><option value="high">high</option><option value="low">low</option><option value="off">off</option></select>
            </div>
            <div>
              <label style="font-size:11px;color:var(--txt-3)">Mode</label>
              <select id="cfgDemo"><option value="false">Live API</option><option value="true">Offline Kernel Demo</option></select>
            </div>
          </div>
          <div style="display:flex;gap:6px;margin-top:4px">
            <button class="icon-btn pri" style="flex:1;justify-content:center" onclick="saveCfg()">Save Config</button>
            <button class="icon-btn ok" style="flex:1;justify-content:center" onclick="startOAuth()">DeepSeek OAuth ↗</button>
          </div>
          <div id="cfgNote" style="font-size:11px;color:var(--green)"></div>
        </div>

        <div class="panel-card">
          <div class="panel-hdr">
            <span>Catalog (<span id="catSrc">presets</span>)</span>
            <button class="icon-btn" style="padding:3px 8px;font-size:11px" onclick="refreshCatalogModels()">↻ Fetch Live Models</button>
          </div>
          <input type="text" id="modelFilter" placeholder="Filter OpenCode Zen / Go / DeepSeek models..." oninput="renderModelsList()" />
          <div class="model-list" id="modelList"></div>
        </div>
      </div>

      <!-- 8. Goals, Todos & Mobile Hardware Telemetry -->
      <div class="wb-body" id="tab-stats">
        <div class="panel-card">
          <div class="panel-hdr"><span>Todos</span><button class="icon-btn" style="padding:2px 7px;font-size:11px" onclick="addTodo()">+ Add</button></div>
          <div id="todosList" style="display:flex;flex-direction:column;gap:4px"></div>
        </div>
        <div class="panel-card">
          <div class="panel-hdr"><span>ARM64 Native Workstation &amp; Telemetry</span><button class="icon-btn" style="padding:2px 7px;font-size:11px" onclick="loadStats()">↻</button></div>
          <div id="statsBody"></div>
        </div>
      </div>
    </aside>
  </div>
</div>

<script>
const $=id=>document.getElementById(id);
let curSession='', allSessions=[], sessFilter='active';
let pendingAtts=[], providerPresets=[], catalogModels=[], curModelsCfg={};
let curDir='.', curFilePath='';
let ptyWs=null, sse=null;
let activeStreamEl=null, activeStreamRaw='', activeReasonEl=null, activeReasonRaw='';

const api=(p,o)=>fetch(p,o).then(r=>r.json());

// Theme Toggle
$('themeBtn').onclick=()=>{
  const b=document.body;
  if(b.hasAttribute('data-ds-dark-theme')) b.removeAttribute('data-ds-dark-theme');
  else b.setAttribute('data-ds-dark-theme','1');
};
$('toggleSideBtn').onclick=()=>$('sidebar').classList.toggle('collapsed');
$('toggleWbBtn').onclick=()=>$('workbench').classList.toggle('collapsed');
$('browserBtn').onclick=()=>{
  const u=location.href;
  if(window.DSH_HOST&&DSH_HOST.openInBrowser) DSH_HOST.openInBrowser(u);
  else window.open(u,'_blank');
};

function openWorkbench(tab){
  $('workbench').classList.remove('collapsed');
  document.querySelectorAll('.wb-tab').forEach(b=>b.classList.toggle('active',b.dataset.tab===tab));
  document.querySelectorAll('.wb-body').forEach(p=>p.classList.toggle('active',p.id==='tab-'+tab));
  if(tab==='files') loadFiles(curDir);
  if(tab==='git') refreshGit();
  if(tab==='pty') connectPty(false);
  if(tab==='cow') loadCow();
  if(tab==='jit') loadJit();
  if(tab==='stats') loadStats();
}
document.querySelectorAll('.wb-tab').forEach(btn=>{
  btn.onclick=()=>openWorkbench(btn.dataset.tab);
});

// Simple Safe Markdown + Code Block Renderer
function escHtml(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}
function renderMarkdown(txt){
  const parts=String(txt||'').split(/```([\w-]*)\n([\s\S]*?)```/g);
  let out='';
  for(let i=0;i<parts.length;i+=3){
    let plain=escHtml(parts[i]||'')
      .replace(/`([^`]+)`/g,'<code style="background:rgba(127,127,127,.18);padding:1px 4px;border-radius:4px;font-family:var(--mono);font-size:12px">$1</code>')
      .replace(/\*\*([^*]+)\*\*/g,'<b>$1</b>')
      .replace(/\n/g,'<br/>');
    out+=plain;
    if(i+2<parts.length){
      const lang=parts[i+1]||'text', code=parts[i+2]||'';
      const cid='cb_'+Math.random().toString(36).slice(2,8);
      out+=`<div class="md-code"><div class="md-code-hdr"><span>${escHtml(lang)}</span><button class="icon-btn" style="padding:1px 6px;font-size:10px" onclick="navigator.clipboard&&navigator.clipboard.writeText(document.getElementById('${cid}').textContent)">Copy</button></div><pre id="${cid}">${escHtml(code)}</pre></div>`;
    }
  }
  return out;
}

function appendMsg(role,text,toolName){
  $('emptyHero').style.display='none';
  const el=document.createElement('div');
  if(role==='user'){ el.className='msg user'; el.textContent=text; }
  else if(role==='reason'){ el.className='msg reason'; el.textContent='Thinking: '+text; }
  else if(role==='tool'){
    el.className='msg tool';
    el.innerHTML=`<div style="font-weight:600;margin-bottom:3px">⚡ ${escHtml(toolName||'tool')}</div><pre style="margin:0;white-space:pre-wrap;max-height:180px;overflow:auto">${escHtml(text)}</pre>`;
  } else {
    el.className='msg assistant';
    el.innerHTML=renderMarkdown(text);
  }
  $('chatLog').appendChild(el);
  $('chatLog').scrollTop=$('chatLog').scrollHeight;
  return el;
}

// Sessions & SQLite 3.54 FTS5 Search
async function loadSessions(){
  const d=await api('/api/sessions');
  curSession=d.active_session_id||'';
  allSessions=d.sessions||[];
  renderSessionsList();
  renderActiveSessionMessages();
}
function renderSessionsList(){
  const list=$('sessList'); list.innerHTML='';
  const filtered=allSessions.filter(s=>{
    if(sessFilter==='pinned') return s.pinned && !s.archived;
    if(sessFilter==='archived') return s.archived;
    return !s.archived;
  }).sort((a,b)=>(b.pinned-a.pinned)||((b.updated_ms||0)-(a.updated_ms||0)));
  for(const s of filtered){
    const row=document.createElement('div');
    row.className='sess-item'+(s.id===curSession?' active':'');
    row.innerHTML=`<div class="sess-top"><span class="sess-title">${s.pinned?'★ ':''}${escHtml(s.title||'Session')}</span><span style="font-size:10px;color:var(--txt-3)">${(s.messages||[]).length}m</span></div>
      <div class="sess-acts" onclick="event.stopPropagation()">
        <button onclick="sessAction('${s.id}','pin')">★</button>
        <button onclick="renameSess('${s.id}')">✎</button>
        <button onclick="sessAction('${s.id}','archive')">📦</button>
        <button onclick="sessAction('${s.id}','delete')">🗑</button>
      </div>`;
    row.onclick=async()=>{ await sessAction(s.id,'switch'); if(window.innerWidth<960) $('sidebar').classList.add('collapsed'); };
    list.appendChild(row);
  }
}
function renderActiveSessionMessages(){
  const log=$('chatLog');
  log.querySelectorAll('.msg').forEach(n=>n.remove());
  const sess=allSessions.find(s=>s.id===curSession);
  const msgs=(sess&&sess.messages)||[];
  $('emptyHero').style.display=msgs.length?'none':'flex';
  for(const m of msgs){
    if(m.reasoning) appendMsg('reason',m.reasoning);
    if(m.role==='tool') appendMsg('tool',m.content,m.tool_name);
    else appendMsg(m.role,m.content);
  }
}
async function sessAction(id,action,title){
  await api('/api/sessions/action',{method:'POST',body:JSON.stringify({session_id:id,action,title})});
  await loadSessions();
}
function renameSess(id){
  const t=prompt('Rename session:');
  if(t&&t.trim()) sessAction(id,'rename',t.trim());
}
$('newSessBtn').onclick=async()=>{
  await api('/api/sessions',{method:'POST',body:JSON.stringify({title:'New Session'})});
  await loadSessions();
};
document.querySelectorAll('.filter-pill').forEach(b=>{
  b.onclick=()=>{
    sessFilter=b.dataset.f;
    document.querySelectorAll('.filter-pill').forEach(x=>x.classList.toggle('active',x===b));
    renderSessionsList();
  };
});
function exportSession(fmt){
  window.open('/api/sessions/export?session_id='+encodeURIComponent(curSession)+'&format='+fmt,'_blank');
}

let ftsTimer=null;
$('ftsSearchIn').oninput=()=>{
  clearTimeout(ftsTimer);
  const q=$('ftsSearchIn').value.trim();
  if(!q){ $('ftsResults').style.display='none'; return; }
  ftsTimer=setTimeout(async()=>{
    const r=await api('/api/sessions/search?q='+encodeURIComponent(q)+'&limit=12');
    const box=$('ftsResults'); box.innerHTML=''; box.style.display='flex';
    const hits=r.results||[];
    if(!hits.length){ box.innerHTML='<div style="font-size:11px;color:var(--txt-3)">No FTS5 matches.</div>'; return; }
    for(const h of hits){
      const d=document.createElement('div'); d.className='fts-hit';
      const sn=escHtml(h.snippet||'').replace(/&lt;&lt;(.*?)&gt;&gt;/g,'<mark>$1</mark>');
      d.innerHTML=`<div style="font-weight:600;font-size:10.5px;color:var(--cyan)">${escHtml(h.session_id)} · ${escHtml(h.role)}</div><div>${sn}</div>`;
      d.onclick=async()=>{ await sessAction(h.session_id,'switch'); box.style.display='none'; };
      box.appendChild(d);
    }
  },180);
};

// Upload & Composer
$('attachBtn').onclick=()=>$('fileInput').click();
$('fileInput').onchange=async e=>{ await uploadFiles(e.target.files); e.target.value=''; };
$('dropZone').ondragover=e=>e.preventDefault();
$('dropZone').ondrop=e=>{ e.preventDefault(); if(e.dataTransfer.files.length) uploadFiles(e.dataTransfer.files); };
$('promptIn').onpaste=e=>{
  const files=[...(e.clipboardData?.items||[])].filter(i=>i.kind==='file').map(i=>i.getAsFile()).filter(Boolean);
  if(files.length) uploadFiles(files);
};
async function uploadFiles(files){
  for(const f of files){
    const r=await fetch('/api/upload?name='+encodeURIComponent(f.name)+'&sessionId='+encodeURIComponent(curSession||'default'),{
      method:'POST', headers:{'Content-Type':'application/octet-stream'}, body:f
    }).then(x=>x.json());
    if(r.ok && r.value){ pendingAtts.push(r.value); renderAtts(); }
  }
}
function renderAtts(){
  $('attStrip').innerHTML=pendingAtts.map((a,i)=>
    `<span class="att-pill">${a.is_image?`<img src="/api/attachments/${a.id}" alt=""/>`:'📄'}<b>${escHtml(a.name)}</b> <span>(${Math.round(a.size/1024)}KB)</span> <span style="cursor:pointer" onclick="pendingAtts.splice(${i},1);renderAtts()">✕</span></span>`
  ).join('');
}

function hideSlash(){ $('slashPop').style.display='none'; }
function applySlash(prefix){ $('promptIn').value=prefix; $('promptIn').focus(); hideSlash(); }
$('promptIn').oninput=()=>{
  const v=$('promptIn').value;
  $('slashPop').style.display=(v.startsWith('/')&&!v.includes(' '))?'flex':'none';
};
$('promptIn').onkeydown=e=>{
  if(e.key==='Enter'&&!e.shiftKey){ e.preventDefault(); sendChat(); }
};
$('sendBtn').onclick=sendChat;
$('stopBtn').onclick=()=>api('/api/cancel',{method:'POST'});

function quickPrompt(txt){ $('promptIn').value=txt; sendChat(); }
async function sendChat(){
  const raw=$('promptIn').value.trim();
  if(!raw && !pendingAtts.length) return;
  if(raw.startsWith('/ptc ')){
    openWorkbench('ptc');
    $('ptcCode').value=raw.slice(5);
    $('promptIn').value='';
    return runPtc();
  }
  const atts=pendingAtts.map(a=>a.id);
  appendMsg('user',raw || '(attached files)');
  $('promptIn').value=''; pendingAtts=[]; renderAtts(); hideSlash();
  activeStreamEl=null; activeStreamRaw=''; activeReasonEl=null; activeReasonRaw='';
  $('stopBtn').style.display='inline-flex'; $('compStatus').textContent='Streaming native ARM64 agent...';
  await api('/api/chat',{method:'POST',body:JSON.stringify({session_id:curSession,prompt:raw,attachments:atts})});
}

// Real-Time SSE Events
function initEvents(){
  if(sse) sse.close();
  sse=new EventSource('/api/events');
  sse.addEventListener('reasoning_token',e=>{
    const t=JSON.parse(e.data); activeReasonRaw+=t;
    if(!activeReasonEl) activeReasonEl=appendMsg('reason','');
    activeReasonEl.textContent='Thinking: '+activeReasonRaw;
    $('chatLog').scrollTop=$('chatLog').scrollHeight;
  });
  sse.addEventListener('stream_token',e=>{
    const t=JSON.parse(e.data); activeStreamRaw+=t;
    if(!activeStreamEl) activeStreamEl=appendMsg('assistant','');
    activeStreamEl.innerHTML=renderMarkdown(activeStreamRaw);
    $('chatLog').scrollTop=$('chatLog').scrollHeight;
  });
  sse.addEventListener('tool_start',e=>{
    const d=JSON.parse(JSON.parse(e.data));
    $('compStatus').textContent='Running tool: '+d.name+'...';
    activeStreamEl=null; activeStreamRaw='';
  });
  sse.addEventListener('tool_result',e=>{
    const d=JSON.parse(JSON.parse(e.data));
    appendMsg('tool',`exit=${d.exit_code}\n${d.output}`,d.name);
  });
  sse.addEventListener('cow_update',()=>loadCow());
  sse.addEventListener('jit_update',()=>loadJit());
  sse.addEventListener('error',e=>appendMsg('tool',JSON.parse(e.data),'error'));
  sse.addEventListener('turn_complete',()=>{
    $('stopBtn').style.display='none'; $('compStatus').textContent='Ready · Native CoW + JIT armed';
    loadCow(); loadJit();
  });
}

// Files Explorer & Code Editor
async function loadFiles(dir){
  if(dir==='..'){
    const parts=curDir.split('/').filter(Boolean); parts.pop();
    dir=parts.length?parts.join('/'):'.';
  }
  const d=await api('/api/files/list?dir='+encodeURIComponent(dir));
  curDir=d.rel||'.'; $('filesPwd').textContent=(d.workspace||'')+' / '+curDir;
  const el=$('filesList'); el.innerHTML='';
  for(const item of (d.entries||[])){
    const row=document.createElement('div'); row.className='file-row';
    row.innerHTML=`<span>${item.is_dir?'📁 ':'📄 '}${escHtml(item.name)}</span><span style="color:var(--txt-3);font-size:10px">${item.is_dir?'dir':(item.size+'B')}</span>`;
    row.onclick=()=>item.is_dir?loadFiles(item.path):openFile(item.path);
    el.appendChild(row);
  }
}
async function openFile(rel){
  const r=await api('/api/files/read?path='+encodeURIComponent(rel));
  if(r.ok){ curFilePath=rel; $('editorPath').textContent=rel; $('fileEditor').value=r.content||''; }
}
$('saveFileBtn').onclick=async()=>{
  if(!curFilePath) return;
  const r=await api('/api/files/write',{method:'POST',body:JSON.stringify({path:curFilePath,content:$('fileEditor').value})});
  alert(r.ok?`Saved ${r.bytes} bytes`:'Error: '+r.error);
};

// Git Status & Diff
async function refreshGit(){
  const [st,df]=await Promise.all([api('/api/git/status'),api('/api/git/diff')]);
  $('gitBranch').textContent=st.branch||'detached';
  $('gitStatusOut').textContent=st.status||'(clean or not a git repo)';
  $('gitLogOut').textContent=st.log||'';
  $('gitDiffOut').textContent=df.diff||'(no unstaged diff)';
}

// Native forkpty() Bash 5.3 Terminal WebSocket
function stripAnsi(s){return s.replace(/\x1b\[[0-9;?]*[A-Za-z]/g,'').replace(/\x1b\][^\x07]*\x07/g,'');}
function connectPty(force){
  if(ptyWs && !force && ptyWs.readyState<=1) return;
  if(ptyWs) try{ptyWs.close()}catch(_){}
  const proto=location.protocol==='https:'?'wss:':'ws:';
  ptyWs=new WebSocket(`${proto}//${location.host}/ws/pty?cols=72&rows=24`);
  $('ptyStat').textContent='Connecting...';
  ptyWs.onopen=()=>{$('ptyStat').textContent='Connected (bash 5.3)';};
  ptyWs.onmessage=ev=>{
    try{
      const j=JSON.parse(ev.data);
      if(j.type==='data'){
        const scr=$('ptyScreen');
        scr.textContent+=stripAnsi(j.data||'');
        if(scr.textContent.length>40000) scr.textContent=scr.textContent.slice(-30000);
        scr.scrollTop=scr.scrollHeight;
      } else if(j.type==='exit'){ $('ptyStat').textContent='Exited'; }
    }catch(_){}
  };
  ptyWs.onclose=()=>{$('ptyStat').textContent='Disconnected';};
}
function sendPtyRaw(d){ if(ptyWs&&ptyWs.readyState===1) ptyWs.send(JSON.stringify({type:'input',data:d})); }
function sendPtyLine(s){ sendPtyRaw(s+'\n'); }
function submitPtyLine(){ const v=$('ptyCmdIn').value; $('ptyCmdIn').value=''; sendPtyRaw(v+'\n'); }
$('ptyCmdIn').onkeydown=e=>{ if(e.key==='Enter') submitPtyLine(); };

// QuickJS-NG PTC REPL
async function runPtc(){
  $('ptcOut').textContent='Executing inside QuickJS-NG ARM64...';
  const r=await api('/api/ptc/run',{method:'POST',body:JSON.stringify({code:$('ptcCode').value})});
  $('ptcOut').textContent=JSON.stringify(r,null,2);
}

// CoW Transactional Reality Studio
async function loadCow(){
  const d=await api('/api/cow/worlds');
  const steps=d.timeline||[], outbox=d.outbox||[];
  $('topCowBadge').textContent='CoW '+steps.length;
  $('proxyBtn').textContent='2PC Proxy: '+(d.staging_proxy_enabled?'ON':'OFF');
  $('cowTimeline').innerHTML=steps.slice().reverse().map(s=>
    `<div class="step-row"><div><b>#${s.step_index}</b> ${escHtml(s.label||'')}</div><div style="display:flex;gap:4px">
      <button class="icon-btn" style="padding:2px 6px;font-size:10px" onclick="diffCow(${s.step_index})">Diff</button>
      <button class="icon-btn warn" style="padding:2px 6px;font-size:10px" onclick="ttCow(${s.step_index})">Rewind</button>
    </div></div>`
  ).join('') || '<div style="font-size:11.5px;color:var(--txt-3)">No CoW steps yet.</div>';
  $('outboxCnt').textContent=outbox.filter(x=>x.status==='staged').length;
  $('outboxList').innerHTML=outbox.map(x=>`<div class="stat-kv"><span>${escHtml(x.method)} ${escHtml(x.url)}</span><b>${x.status}</b></div>`).join('')||'No staged HTTP mutations.';
}
async function snapCow(){ await api('/api/cow/begin',{method:'POST',body:JSON.stringify({label:'manual_snap'})}); loadCow(); }
async function toggleProxy(){
  const en=!$('proxyBtn').textContent.includes('ON');
  await api('/api/cow/proxy',{method:'POST',body:JSON.stringify({enabled:en})}); loadCow();
}
async function diffCow(step){
  const r=await api('/api/cow/diff?step='+step);
  $('cowOut').style.display='block'; $('cowOut').textContent=JSON.stringify(r,null,2);
}
async function ttCow(step){
  const hint=prompt('Optional hint to inject after rewinding:');
  const r=await api('/api/cow/timetravel',{method:'POST',body:JSON.stringify({step_index:step,hint})});
  $('cowOut').style.display='block'; $('cowOut').textContent=JSON.stringify(r,null,2); loadCow();
}
async function runSpeculate(){
  const branches=[$('sb1').value,$('sb2').value,$('sb3').value,$('sb4').value].filter(Boolean);
  const r=await api('/api/cow/speculate',{method:'POST',body:JSON.stringify({branches,verify_cmd:$('sbVerify').value})});
  $('specOut').style.display='block'; $('specOut').textContent=JSON.stringify(r,null,2); loadCow();
}
async function flushOutbox(){
  const r=await api('/api/cow/outbox/flush',{method:'POST',body:'{}'});
  $('cowOut').style.display='block'; $('cowOut').textContent=JSON.stringify(r,null,2); loadCow();
}

// Trace-to-WASM JIT
async function loadJit(){
  const d=await api('/api/jit/status');
  const rs=d.routines||[], cs=d.candidates||[];
  $('jitList').innerHTML=rs.map(r=>
    `<div class="step-row"><div><b>${escHtml(r.name||r.id)}</b><div style="font-size:10px;color:var(--txt-3)">${r.wasm_bytes}B .wasm · saved ~${r.tokens_saved||0} tok</div></div>
     <div style="display:flex;gap:4px">
       <button class="icon-btn ok" style="padding:2px 6px;font-size:10px" onclick="runWasm('${r.id}')">Run 0-tok</button>
       <a class="icon-btn" style="padding:2px 6px;font-size:10px;text-decoration:none" href="/api/jit/wasm/${r.id}.wasm">.wasm</a>
     </div></div>`
  ).join('') || '<div style="font-size:11.5px;color:var(--txt-3)">No compiled WASM routines yet.</div>';
  $('jitCand').innerHTML=cs.map(c=>`<div class="stat-kv"><span>${escHtml(c.signature||'')}</span><b>${c.count} hits</b></div>`).join('')||'No repeated traces profiled yet.';
}
async function runWasm(rid){
  const r=await api('/api/jit/run',{method:'POST',body:JSON.stringify({routine_id:rid})});
  alert(JSON.stringify(r,null,2)); loadJit();
}
async function compileSampleWasm(){
  const r=await api('/api/jit/compile',{method:'POST',body:JSON.stringify({
    name:'env_probe',
    steps:[{tool:'bash',args_json:'{"command":"echo WASM_OK && uname -m"}',assert_mode:1,assert_pat:'WASM_OK',bind_var:'out'}]
  })});
  loadJit();
}

// Models, OpenCode Zen / Go / Free Catalog & DeepSeek Config
async function loadCatalogAndConfig(){
  const [cat,cfg]=await Promise.all([api('/api/providers/catalog'),api('/api/config')]);
  providerPresets=cat.presets||[]; curModelsCfg=cfg;
  $('cfgProv').innerHTML=providerPresets.map(p=>`<option value="${p.id}">${escHtml(p.name)}</option>`).join('');
  $('cfgProv').value=cfg.provider||'deepseek-api';
  $('cfgUrl').value=cfg.base_url||'';
  $('cfgProto').value=cfg.protocol||'auto';
  $('cfgModel').value=cfg.model||'';
  $('cfgKey').value=cfg.api_key||'';
  $('cfgEffort').value=cfg.thinking_effort||'high';
  $('cfgDemo').value=cfg.demo_mode?'true':'false';
  $('topModelPill').textContent=`${cfg.provider||'dsh'} · ${cfg.model||'model'}`;
  await refreshCatalogModels();
}
function onProviderPresetChange(){
  const p=providerPresets.find(x=>x.id===$('cfgProv').value);
  if(p){
    $('cfgUrl').value=p.base_url;
    $('cfgProto').value=p.protocol;
    $('cfgModel').value=p.default_model;
    $('cfgDemo').value=(p.id==='demo')?'true':'false';
  }
  refreshCatalogModels();
}
async function refreshCatalogModels(){
  const prov=$('cfgProv').value, url=$('cfgUrl').value;
  $('catSrc').textContent='fetching...';
  const r=await api('/api/providers/models?provider='+encodeURIComponent(prov)+'&base_url='+encodeURIComponent(url));
  catalogModels=r.models||[];
  $('catSrc').textContent=(r.source||'ok')+' ('+catalogModels.length+')';
  renderModelsList();
}
function renderModelsList(){
  const q=($('modelFilter').value||'').toLowerCase(), cur=$('cfgModel').value;
  const list=$('modelList'); list.innerHTML='';
  const hits=catalogModels.filter(m=>!q||m.id.toLowerCase().includes(q)||(m.name||'').toLowerCase().includes(q)).slice(0,120);
  for(const m of hits){
    const d=document.createElement('div');
    d.className='model-opt'+(m.id===cur?' active':'');
    const freeTag=m.is_free?'<span class="badge ok">FREE</span>':'';
    const ctx=m.context_limit?Math.round(m.context_limit/1000)+'k':'';
    d.innerHTML=`<div style="min-width:0"><div style="font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${escHtml(m.id)}</div>
      <div style="font-size:10.5px;color:var(--txt-3)">${escHtml(m.name||'')} · ${m.recommended_api||''} ${ctx}</div></div><div>${freeTag}</div>`;
    d.onclick=()=>{ $('cfgModel').value=m.id; renderModelsList(); };
    list.appendChild(d);
  }
}
async function saveCfg(){
  const payload={
    provider:$('cfgProv').value, protocol:$('cfgProto').value, base_url:$('cfgUrl').value.trim(),
    model:$('cfgModel').value.trim(), api_key:$('cfgKey').value.trim(),
    thinking_effort:$('cfgEffort').value, demo_mode:$('cfgDemo').value==='true'
  };
  const r=await api('/api/config',{method:'POST',body:JSON.stringify(payload)});
  $('cfgNote').textContent='Saved: '+r.provider+' · '+r.model;
  $('topModelPill').textContent=`${r.provider} · ${r.model}`;
}
async function startOAuth(){
  const r=await api('/api/oauth/deepseek/start',{method:'POST',body:JSON.stringify({origin:location.origin})});
  if(r.ok && r.authorize_url){
    if(window.DSH_HOST&&DSH_HOST.openInBrowser) DSH_HOST.openInBrowser(r.authorize_url);
    else window.open(r.authorize_url,'_blank');
  } else alert('OAuth start: '+JSON.stringify(r));
}

// Todos & Telemetry
async function loadStats(){
  const [st,td]=await Promise.all([api('/api/stats'),api('/api/todos')]);
  const m=st.mobile||{}, w=st.workstation||{};
  $('statsBody').innerHTML=[
    ['Engine',st.version],['Port',st.port],['Process RSS',(m.rss_kb||0)+' KB'],
    ['Avail RAM',Math.round((m.mem_avail_kb||0)/1024)+' MB / '+Math.round((m.mem_total_kb||0)/1024)+' MB'],
    ['CPUs Online',m.cpu_online||'-'],['Thermal',(m.thermal_mc? (m.thermal_mc/1000).toFixed(1)+' °C':'-')],
    ['bash / git / rg / curl / qjs',['bash','git','rg','curl','qjs'].map(k=>k+':'+(w[k]?'✓':'✕')).join(' ')]
  ].map(([k,v])=>`<div class="stat-kv"><span>${k}</span><b>${escHtml(String(v))}</b></div>`).join('');
  const todos=td.todos||[];
  $('todosList').innerHTML=todos.map(t=>`<div class="stat-kv"><span>${escHtml(t.content)}</span><b>${escHtml(t.status)}</b></div>`).join('')||'<div style="font-size:11px;color:var(--txt-3)">No todos yet.</div>';
}
async function addTodo(){
  const content=prompt('New todo item:');
  if(!content) return;
  const cur=await api('/api/todos');
  const list=cur.todos||[]; list.push({id:'t'+Date.now(),content,status:'pending'});
  await api('/api/todos',{method:'POST',body:JSON.stringify({todos:list})});
  loadStats();
}

(async()=>{
  initEvents();
  await Promise.all([loadSessions(),loadCatalogAndConfig(),loadCow(),loadJit()]);
  if(window.innerWidth>=960){
    $('sidebar').classList.remove('collapsed');
  }
})();
</script>
</body>
</html>
"####;
