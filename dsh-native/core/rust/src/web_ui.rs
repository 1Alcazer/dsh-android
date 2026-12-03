//! Embedded Mobile-First DSH 0.2.3 Hybrid Web Studio UI (Served natively by Rust HTTP/WS Server).

pub const INDEX_HTML: &str = r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />
<title>DSH Native Hybrid 0.2.3</title>
<style>
:root{--bg:#090d14;--card:rgba(20,27,38,.88);--border:rgba(148,163,184,.16);--accent:#4d6bfe;--cyan:#22d3ee;--green:#10b981;--amber:#f59e0b;--red:#ef4444;--t1:#f1f5f9;--t2:#94a3b8;--mono:ui-monospace,SFMono-Regular,Menlo,monospace}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html,body{margin:0;padding:0;height:100%;background:radial-gradient(circle at top right,#121c33,var(--bg) 55%);color:var(--t1);font-family:system-ui,-apple-system,sans-serif;font-size:14px;overflow:hidden}
.app{display:flex;flex-direction:column;height:100dvh}
.hdr{display:flex;align-items:center;justify-content:space-between;padding:10px 14px;border-bottom:1px solid var(--border);background:rgba(9,13,20,.9);backdrop-filter:blur(12px)}
.brand{display:flex;align-items:center;gap:8px;font-weight:700;letter-spacing:-.02em}
.pill{font-size:10px;padding:3px 8px;border-radius:99px;background:rgba(77,107,254,.18);color:#93c5fd;border:1px solid rgba(77,107,254,.35);font-family:var(--mono)}
.pill.ok{background:rgba(16,185,129,.16);color:#6ee7b7;border-color:rgba(16,185,129,.35)}
.main{flex:1;overflow:hidden;position:relative}
.pane{position:absolute;inset:0;overflow-y:auto;padding:12px;display:none;flex-direction:column;gap:10px}
.pane.active{display:flex}
.card{background:var(--card);border:1px solid var(--border);border-radius:14px;padding:12px;display:flex;flex-direction:column;gap:8px}
.ctitle{display:flex;align-items:center;justify-content:space-between;font-weight:600;font-size:13px;color:var(--cyan)}
.chat-log{flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:8px;padding-bottom:8px}
.msg{padding:10px 12px;border-radius:12px;line-height:1.45;word-break:break-word;white-space:pre-wrap}
.msg.user{align-self:flex-end;max-width:88%;background:linear-gradient(135deg,#3b5bfd,#4d6bfe);color:#fff}
.msg.assistant{align-self:flex-start;max-width:96%;background:var(--card);border:1px solid var(--border)}
.msg.tool{font-family:var(--mono);font-size:11px;background:rgba(15,23,42,.9);border-left:3px solid var(--cyan);color:#cbd5e1;max-height:220px;overflow:auto}
.msg.reason{font-size:12px;color:var(--t2);border-left:2px solid var(--amber);padding-left:8px;font-style:italic}
.att-bar{display:flex;gap:6px;flex-wrap:wrap}
.att-chip{display:inline-flex;align-items:center;gap:6px;padding:4px 8px;border-radius:8px;background:rgba(34,211,238,.12);border:1px solid rgba(34,211,238,.3);font-size:11px}
.composer{display:flex;flex-direction:column;gap:6px;padding-top:6px;border-top:1px solid var(--border);background:rgba(9,13,20,.95)}
.row{display:flex;gap:6px;align-items:center}
input,textarea,select{width:100%;background:#0f1623;color:var(--t1);border:1px solid var(--border);border-radius:10px;padding:8px 10px;font:inherit;outline:none}
textarea{resize:none;min-height:42px;max-height:110px}
button{cursor:pointer;border:1px solid var(--border);background:#172030;color:var(--t1);border-radius:10px;padding:8px 12px;font-weight:600;font-size:12px}
button.pri{background:var(--accent);border-color:var(--accent);color:#fff}
button.ok{background:rgba(16,185,129,.2);border-color:var(--green);color:#6ee7b7}
button.warn{background:rgba(245,158,11,.18);border-color:var(--amber);color:#fcd34d}
.dock{display:grid;grid-template-columns:repeat(5,1fr);border-top:1px solid var(--border);background:rgba(9,13,20,.96);padding-bottom:env(safe-area-inset-bottom)}
.dock button{border:none;background:none;border-radius:0;padding:10px 4px;font-size:11px;color:var(--t2)}
.dock button.active{color:var(--cyan);box-shadow:inset 0 2px 0 var(--cyan)}
pre{margin:0;font-family:var(--mono);font-size:11px;background:#06090f;border:1px solid var(--border);border-radius:8px;padding:8px;overflow:auto;max-height:240px;white-space:pre-wrap}
.grid2{display:grid;grid-template-columns:1fr 1fr;gap:6px}
.stat-row{display:flex;justify-content:space-between;padding:4px 0;border-bottom:1px solid rgba(255,255,255,.05);font-size:12px}
</style>
</head>
<body>
<div class="app">
  <header class="hdr">
    <div class="brand">
      <span>⚡ DSH Hybrid</span>
      <span class="pill">0.2.3 · Rust+Zig+C++</span>
    </div>
    <div style="display:flex;gap:6px;align-items:center">
      <span id="hdrStat" class="pill ok">Native</span>
      <button id="openBrowserBtn" style="padding:4px 8px;font-size:11px">Browser ↗</button>
    </div>
  </header>

  <main class="main">
    <!-- TAB 1: AGENT & MULTIMODAL UPLOADS -->
    <section id="pane-chat" class="pane active">
      <div class="chat-log" id="chatLog">
        <div class="card">
          <div class="ctitle">DSH 0.2.3-alpha.3 Native ARM64 Harness <span class="pill" id="worldTag">World w_0</span></div>
          <div style="font-size:12px;color:var(--t2);line-height:1.45">
            Running 100% natively in Rust + Zig SIMD/TLS/WASM + C++20 CoW VFS (zero Node, zero proot).<br>
            Supports <b>DeepSeek V4.1-Flash / V4-Pro</b>, <b>File &amp; Image Uploads</b>, <b>4-Way CoW Speculative Branching</b>, <b>Time-Travel Replay</b>, and <b>Trace-to-WASM JIT</b>.
          </div>
          <div class="grid2">
            <button class="qbtn" data-p="Run project_recon and inspect workspace">/demo Recon</button>
            <button class="qbtn" data-p="/demo uname -a && id && free -m">/demo Kernel Bench</button>
          </div>
        </div>
      </div>
      <div class="att-bar" id="attBar"></div>
      <div class="composer">
        <div class="row">
          <input type="file" id="fileInput" multiple style="display:none" />
          <button id="attachBtn" title="Upload files or images (multipart/octet-stream)">📎 Upload</button>
          <textarea id="promptBox" placeholder="Ask DeepSeek Harness 0.2.3 (or /demo cmd)... Drop files or paste images here"></textarea>
          <button id="sendBtn" class="pri">Send</button>
          <button id="stopBtn" style="display:none" class="warn">Stop</button>
        </div>
      </div>
    </section>

    <!-- TAB 2: EVERY STEP IS A COPY-ON-WRITE WORLD -->
    <section id="pane-cow" class="pane">
      <div class="card">
        <div class="ctitle">Transactional Reality (CoW Micro-Snapshots) <button id="cowRefreshBtn">Refresh</button></div>
        <div class="row">
          <button id="cowSnapBtn" class="pri">+ Snapshot World</button>
          <label style="display:flex;align-items:center;gap:6px;font-size:12px;white-space:nowrap">
            <input type="checkbox" id="proxy2pcChk" style="width:auto" /> 2PC API Staging Proxy
          </label>
        </div>
        <div id="cowTimeline" style="display:flex;flex-direction:column;gap:6px"></div>
      </div>

      <div class="card">
        <div class="ctitle">4-Way Speculative Parallel Branching</div>
        <input id="b0" value="echo 'strategy 0: fast cache' > strategy.out && false" />
        <input id="b1" value="echo 'strategy 1: verified native fix' > strategy.out && true" />
        <input id="b2" value="echo 'strategy 2: slow fallback' > strategy.out && false" />
        <input id="b3" value="echo 'strategy 3: stub' > strategy.out && false" />
        <input id="bVerify" value="grep -q 'verified native fix' strategy.out" placeholder="Verify test command..." />
        <button id="specRunBtn" class="ok">Fork 4 Worlds → Run & Verify Concurrently → Commit Winner</button>
        <pre id="specOut">Ready to fork 4 isolated CoW worlds.</pre>
      </div>

      <div class="card">
        <div class="ctitle">Time-Travel Debugger & 2PC Outbox</div>
        <div class="grid2">
          <input id="ttStep" type="number" min="0" value="0" placeholder="Step index" />
          <button id="ttDiffBtn">Diff Step</button>
        </div>
        <input id="ttPatch" placeholder="Optional edited tool output..." />
        <input id="ttHint" placeholder="Optional injected hint for replay..." />
        <button id="ttRestoreBtn" class="warn">⏮ Time-Travel Restore & Inject Hint</button>
        <pre id="ttOut">Select a step above.</pre>
      </div>
    </section>

    <!-- TAB 3: INTELLIGENCE COMPILES DOWN TO CODE (TRACE-TO-WASM JIT) -->
    <section id="pane-jit" class="pane">
      <div class="card">
        <div class="ctitle">Trace-to-WASM JIT Compiler & VM <button id="jitRefreshBtn">Refresh</button></div>
        <div class="grid2">
          <button id="jitCompileSampleBtn" class="pri">Compile Demo Workflow → .wasm</button>
          <button id="jitDeoptTestBtn" class="warn">Trigger DeoptGuard Check</button>
        </div>
        <div id="jitRoutines" style="display:flex;flex-direction:column;gap:6px"></div>
      </div>
      <div class="card">
        <div class="ctitle">Hot Traces & Deopt Anomaly Log</div>
        <pre id="jitLog">Profiler waiting for recurring tool sequences...</pre>
      </div>
    </section>

    <!-- TAB 4: WARM ARM64 SHELL & CONTROL -->
    <section id="pane-shell" class="pane">
      <div class="card">
        <div class="ctitle">Native Persistent ARM64 Shell (&lt;0.6ms dispatch)</div>
        <div class="row">
          <input id="shCmd" value="uname -a && id && free -m" />
          <button id="shRunBtn" class="pri">Run</button>
        </div>
        <pre id="shOut">Ready.</pre>
      </div>
      <div class="card" id="androidCtrlCard">
        <div class="ctitle">Mobile Elevation &amp; Storage Bridge <button id="statsRefreshBtn">Refresh Stats</button></div>
        <div class="grid2" id="androidHostBtns" style="display:none">
          <button class="pri" onclick="window.DSH&&DSH.requestShizukuPermission()">Grant Shizuku/Stellar</button>
          <button onclick="window.DSH&&DSH.bootstrapAdbLoopback()">Enable ADB :5555</button>
          <button onclick="window.DSH&&DSH.openAllFilesSettings()">All-Files Access</button>
          <button onclick="window.DSH&&DSH.pickSafFolder()">Grant SAF Folder</button>
        </div>
        <div id="mobStats"></div>
        <pre id="perfOut"></pre>
      </div>
    </section>

    <!-- TAB 5: AUTH (DEEPSEEK ACCOUNT / API) & CONFIG -->
    <section id="pane-cfg" class="pane">
      <div class="card">
        <div class="ctitle">DeepSeek Account OAuth PKCE &amp; Models (0.2.3-alpha.3)</div>
        <div class="row">
          <button id="dsLoginBtn" class="pri">Sign in with DeepSeek Account</button>
          <span id="acctBadge" class="pill">Not signed in</span>
        </div>
        <div class="grid2">
          <button class="preset" data-prov="deepseek-api" data-proto="anthropic" data-url="https://api.deepseek.com/anthropic" data-model="deepseek-flash">V4.1-Flash (1M)</button>
          <button class="preset" data-prov="deepseek-api" data-proto="anthropic" data-url="https://api.deepseek.com/anthropic" data-model="deepseek-v4-pro">V4-Pro (1M)</button>
          <button class="preset" data-prov="openai-compat" data-proto="openai" data-url="https://api.deepseek.com/v1" data-model="deepseek-chat">DeepSeek Chat OAI</button>
          <button class="preset" data-prov="openai-compat" data-proto="openai" data-url="https://openrouter.ai/api/v1" data-model="deepseek/deepseek-chat">OpenRouter</button>
        </div>
        <input id="cfgUrl" placeholder="Base URL (e.g. https://api.deepseek.com/anthropic)" />
        <input id="cfgModel" placeholder="Model ID (e.g. deepseek-flash)" />
        <input id="cfgKey" type="password" placeholder="API Key (sk-...)" />
        <label style="display:flex;align-items:center;gap:6px;font-size:12px">
          <input type="checkbox" id="cfgDemo" style="width:auto" /> Offline Demo Mode (0 network tokens)
        </label>
        <button id="cfgSaveBtn" class="ok">Save Config</button>
      </div>
    </section>
  </main>

  <nav class="dock">
    <button class="active" data-tab="chat">💬 Agent</button>
    <button data-tab="cow">⏱ CoW Worlds</button>
    <button data-tab="jit">⚙ WASM JIT</button>
    <button data-tab="shell">⌨ Shell</button>
    <button data-tab="cfg">🔑 Config</button>
  </nav>
</div>
<script>
const $=id=>document.getElementById(id);
let curSession='default', pendingAtts=[], activeAssistant=null, activeReason=null;

document.querySelectorAll('.dock button').forEach(b=>b.onclick=()=>{
  document.querySelectorAll('.dock button').forEach(x=>x.classList.remove('active'));
  document.querySelectorAll('.pane').forEach(x=>x.classList.remove('active'));
  b.classList.add('active'); $('pane-'+b.dataset.tab).classList.add('active');
  if(b.dataset.tab==='cow') refreshCow();
  if(b.dataset.tab==='jit') refreshJit();
  if(b.dataset.tab==='shell') refreshStats();
  if(b.dataset.tab==='cfg') loadConfig();
});

async function api(path, opts={}){
  const r = await fetch(path, opts);
  return r.json();
}

function addMsg(role, text){
  const d=document.createElement('div');
  d.className='msg '+role;
  d.textContent=text;
  $('chatLog').appendChild(d);
  $('chatLog').scrollTop=$('chatLog').scrollHeight;
  return d;
}

// SSE Live Stream
const es=new EventSource('/api/events');
es.addEventListener('stream_token',e=>{
  if(!activeAssistant){ activeAssistant=addMsg('assistant',''); }
  activeAssistant.textContent += JSON.parse(e.data);
  $('chatLog').scrollTop=$('chatLog').scrollHeight;
});
es.addEventListener('reasoning_token',e=>{
  if(!activeReason){ activeReason=addMsg('reason','Thinking: '); }
  activeReason.textContent += JSON.parse(e.data);
});
es.addEventListener('tool_start',e=>{
  const d=JSON.parse(JSON.parse(e.data));
  addMsg('tool','▶ Running '+d.name+'...');
});
es.addEventListener('tool_result',e=>{
  const d=JSON.parse(JSON.parse(e.data));
  addMsg('tool','✓ '+d.name+' (exit='+d.exit_code+')\n'+d.output);
});
es.addEventListener('cow_update',()=>refreshCow());
es.addEventListener('jit_update',()=>refreshJit());
es.addEventListener('error',e=>{
  if(e.data) addMsg('tool','⚠ '+JSON.parse(e.data));
});
es.addEventListener('turn_complete',()=>{
  activeAssistant=null; activeReason=null;
  $('sendBtn').style.display='inline-block'; $('stopBtn').style.display='none';
});

// File Uploads (multipart/octet-stream + drag-drop + paste)
async function uploadFiles(files){
  for(const f of files){
    const buf = await f.arrayBuffer();
    const q = new URLSearchParams({sessionId:curSession, name:f.name});
    if(f.type && f.type.startsWith('image/')) q.set('mediaType', f.type);
    const res = await fetch('/api/upload?'+q.toString(), {
      method:'POST',
      headers:{'Content-Type':'application/octet-stream'},
      body:buf
    }).then(r=>r.json());
    if(res.ok && res.value){
      pendingAtts.push(res.value);
      renderAtts();
    } else {
      alert('Upload error: '+JSON.stringify(res));
    }
  }
}
function renderAtts(){
  $('attBar').innerHTML = pendingAtts.map((a,i)=>
    `<span class="att-chip">${a.isImage?'🖼':'📄'} ${a.name} (${a.size}B${a.width?' '+a.width+'x'+a.height:''}) <b onclick="removeAtt(${i})" style="cursor:pointer">×</b></span>`
  ).join('');
}
window.removeAtt=i=>{ pendingAtts.splice(i,1); renderAtts(); };
$('attachBtn').onclick=()=>$('fileInput').click();
$('fileInput').onchange=e=>{ uploadFiles(e.target.files); e.target.value=''; };
document.addEventListener('dragover',e=>e.preventDefault());
document.addEventListener('drop',e=>{ e.preventDefault(); if(e.dataTransfer.files.length) uploadFiles(e.dataTransfer.files); });
$('promptBox').addEventListener('paste',e=>{
  const files=[...(e.clipboardData?.items||[])].filter(x=>x.kind==='file').map(x=>x.getAsFile()).filter(Boolean);
  if(files.length) uploadFiles(files);
});

async function sendPrompt(p){
  const prompt = (p ?? $('promptBox').value).trim();
  if(!prompt && pendingAtts.length===0) return;
  if(!p) $('promptBox').value='';
  addMsg('user', prompt + (pendingAtts.length? `\n[+${pendingAtts.length} attached files]` : ''));
  const attIds = pendingAtts.map(a=>a.id);
  pendingAtts=[]; renderAtts();
  activeAssistant=null; activeReason=null;
  $('sendBtn').style.display='none'; $('stopBtn').style.display='inline-block';
  await api('/api/chat',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({session_id:curSession,prompt,attachments:attIds})});
}
$('sendBtn').onclick=()=>sendPrompt();
$('stopBtn').onclick=()=>api('/api/cancel',{method:'POST'});
document.querySelectorAll('.qbtn').forEach(b=>b.onclick=()=>sendPrompt(b.dataset.p));

// CoW Worlds
async function refreshCow(){
  const d = await api('/api/cow/worlds');
  if(d.active_world_id) $('worldTag').textContent='World '+d.active_world_id;
  $('proxy2pcChk').checked = !!d.staging_proxy_enabled;
  $('cowTimeline').innerHTML = (d.timeline||[]).slice(-10).reverse().map(s=>`
    <div class="card" style="padding:8px">
      <div class="stat-row"><b>Step ${s.step_index}: ${s.label}</b><span class="pill">${s.world_id}</span></div>
      <div style="font-size:11px;color:var(--t2)">Tool: ${s.tool_name} · ${s.user_hint?'Hint: '+s.user_hint:''}</div>
      <div class="row">
        <button onclick="$('ttStep').value=${s.step_index};$('ttDiffBtn').click()">Diff</button>
        <button class="warn" onclick="$('ttStep').value=${s.step_index}">Select for Time-Travel</button>
      </div>
    </div>
  `).join('') || '<div style="color:var(--t2)">No CoW snapshots yet.</div>';
}
$('cowRefreshBtn').onclick=refreshCow;
$('cowSnapBtn').onclick=async()=>{ await api('/api/cow/begin',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({label:'manual'})}); refreshCow(); };
$('proxy2pcChk').onchange=async e=>{
  await api('/api/cow/proxy',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({enabled:e.target.checked})});
};
$('specRunBtn').onclick=async()=>{
  $('specOut').textContent='Forking 4 CoW worlds concurrently...';
  const r = await api('/api/cow/speculate',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    branches:[$('b0').value,$('b1').value,$('b2').value,$('b3').value],
    verify_cmd:$('bVerify').value
  })});
  $('specOut').textContent=JSON.stringify(r,null,2);
  refreshCow();
};
$('ttDiffBtn').onclick=async()=>{
  const r = await api('/api/cow/diff?step='+$('ttStep').value);
  $('ttOut').textContent=JSON.stringify(r,null,2);
};
$('ttRestoreBtn').onclick=async()=>{
  const r = await api('/api/cow/timetravel',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    step_index:+$('ttStep').value, patched_output:$('ttPatch').value||null, hint:$('ttHint').value||null
  })});
  $('ttOut').textContent=JSON.stringify(r,null,2);
  refreshCow();
};

// WASM JIT
async function refreshJit(){
  const d = await api('/api/jit/status');
  $('jitRoutines').innerHTML = (d.routines||[]).map(r=>`
    <div class="card" style="padding:8px">
      <div class="stat-row"><b>${r.name} (${r.id})</b><span class="pill ok">${r.wasm_bytes}B .wasm</span></div>
      <div style="font-size:11px;color:var(--t2)">Runs: ${r.runs} · Tokens saved: ${r.tokens_saved} · Avg: ${r.avg_us} µs · Deopts: ${r.deopt_count}</div>
      <div class="row">
        <button class="ok" onclick="runWasm('${r.id}')">▶ Execute (0 LLM Tokens)</button>
        <a href="${r.download_url}" style="color:var(--cyan);font-size:12px">Download .wasm</a>
      </div>
    </div>
  `).join('') || '<div style="color:var(--t2)">No compiled WASM routines yet. Click "Compile Demo Workflow" or run repeated tool sequences.</div>';
  $('jitLog').textContent = JSON.stringify({hot_patterns:d.hot_patterns, deopt_log:d.deopt_log}, null, 2);
}
window.runWasm=async id=>{
  const r = await api('/api/jit/run',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({routine_id:id})});
  $('jitLog').textContent=JSON.stringify(r,null,2);
  refreshJit();
};
$('jitRefreshBtn').onclick=refreshJit;
$('jitCompileSampleBtn').onclick=async()=>{
  await api('/api/jit/compile',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    name:'env_audit_wasm',
    steps:[
      {tool:'bash',args_json:'{"command":"uname -m && nproc"}',assert_mode:0,assert_pat:'',bind_var:'arch'},
      {tool:'bash',args_json:'{"command":"echo ARCH=$arch OK"}',assert_mode:1,assert_pat:'OK',bind_var:'summary'}
    ]
  })});
  refreshJit();
};
$('jitDeoptTestBtn').onclick=async()=>{
  const c = await api('/api/jit/compile',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    name:'strict_schema_guard',
    steps:[{tool:'bash',args_json:'{"command":"echo SCHEMA_DRIFT_ERROR"}',assert_mode:1,assert_pat:'EXPECTED_OK_TOKEN',bind_var:'out'}]
  })});
  if(c.id) await window.runWasm(c.id);
};

// Shell & Stats
$('shRunBtn').onclick=async()=>{
  const r = await api('/api/shell',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({command:$('shCmd').value})});
  $('shOut').textContent = r.output || JSON.stringify(r);
};
async function refreshStats(){
  const d = await api('/api/stats');
  if(window.DSH){
    $('androidHostBtns').style.display='grid';
    try{ d.android_elevation = JSON.parse(window.DSH.getStatsSnapshot()).elevation; }catch{}
  }
  $('perfOut').textContent = JSON.stringify(d, null, 2);
  $('hdrStat').textContent = 'RSS '+(d.mobile?.rss_kb? Math.round(d.mobile.rss_kb/1024)+'MB':'Native');
}
$('statsRefreshBtn').onclick=refreshStats;
$('openBrowserBtn').onclick=()=>{
  if(window.DSH_HOST && window.DSH_HOST.openInBrowser) window.DSH_HOST.openInBrowser(location.href);
  else window.open(location.href,'_blank');
};

// Config & DeepSeek OAuth
async function loadConfig(){
  const c = await api('/api/config');
  $('cfgUrl').value=c.base_url||'';
  $('cfgModel').value=c.model||'';
  $('cfgKey').value=c.api_key||'';
  $('cfgDemo').checked=!!c.demo_mode;
  $('acctBadge').textContent = c.account_signed_in ? 'DeepSeek Account Signed In' : 'Not signed in';
  $('acctBadge').className = 'pill ' + (c.account_signed_in ? 'ok' : '');
}
document.querySelectorAll('.preset').forEach(b=>b.onclick=()=>{
  $('cfgUrl').value=b.dataset.url; $('cfgModel').value=b.dataset.model;
  $('cfgDemo').checked=false;
  api('/api/config',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    provider:b.dataset.prov, protocol:b.dataset.proto, base_url:b.dataset.url, model:b.dataset.model, demo_mode:false
  })}).then(loadConfig);
});
$('cfgSaveBtn').onclick=async()=>{
  await api('/api/config',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    base_url:$('cfgUrl').value, model:$('cfgModel').value, api_key:$('cfgKey').value, demo_mode:$('cfgDemo').checked
  })});
  loadConfig();
};
$('dsLoginBtn').onclick=async()=>{
  const r = await api('/api/oauth/deepseek/start',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({origin:location.origin})});
  if(r.authorize_url){
    if(window.DSH_HOST && window.DSH_HOST.openInBrowser) window.DSH_HOST.openInBrowser(r.authorize_url);
    else window.open(r.authorize_url,'_blank');
  } else alert('OAuth init error: '+JSON.stringify(r));
};

(async()=>{
  const s = await api('/api/sessions');
  if(s.active_session_id) curSession=s.active_session_id;
  refreshStats();
})();
</script>
</body>
</html>
"#;
