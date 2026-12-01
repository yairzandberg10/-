// Dot desktop UI - no framework, no build step.
"use strict";
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const TOKEN = new URLSearchParams(location.hash.slice(1)).get("t") || localStorageGet("dot.token");
const MOOD = { idle: "פנוי", thinking: "חושב…", waiting: "מחכה לאישור שלך", resting: "נח: המכסה מתמלאת", offline: "לא מחובר" };
const STATUS = { pending: "בתור", running: "בעבודה", waiting_approval: "מחכה לך", done: "הושלם", failed: "נכשל", paused: "מושהה" };

let tier = "", state = null, lastNote = 0, busy = false;

function localStorageGet(k) { try { return localStorage.getItem(k); } catch { return null; } }

async function api(path, body) {
  const h = { "Content-Type": "application/json" };
  if (TOKEN) h.Authorization = "Bearer " + TOKEN;
  const r = await fetch("/api/" + path, body === undefined ? { headers: h } : { method: "POST", headers: h, body: JSON.stringify(body) });
  if (!r.ok) throw new Error((await r.json().catch(() => ({}))).error || r.status);
  return r.json();
}

/* ---------- tiny, safe markdown ---------- */
const esc = s => s.replace(/[&<>"]/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
function md(src) {
  const blocks = [];
  src = src.replace(/```[\w-]*\n?([\s\S]*?)```/g, (_, c) => `\u0000${blocks.push(c) - 1}\u0000`);
  const inline = s => esc(s).replace(/`([^`]+)`/g, "<code>$1</code>").replace(/\*\*([^*]+)\*\*/g, "<b>$1</b>");
  let html = "", list = null;
  const close = () => { if (list) { html += `</${list}>`; list = null; } };
  for (const raw of src.split("\n")) {
    const l = raw.trimEnd();
    let m;
    if ((m = l.match(/^\u0000(\d+)\u0000$/))) { close(); html += `<pre><code>${esc(blocks[+m[1]].replace(/\n$/, ""))}</code></pre>`; }
    else if ((m = l.match(/^#{1,4}\s+(.*)/))) { close(); html += `<h3>${inline(m[1])}</h3>`; }
    else if ((m = l.match(/^\s*[-*•]\s+(.*)/))) { if (list !== "ul") { close(); html += "<ul>"; list = "ul"; } html += `<li>${inline(m[1])}</li>`; }
    else if ((m = l.match(/^\s*\d+[.)]\s+(.*)/))) { if (list !== "ol") { close(); html += "<ol>"; list = "ol"; } html += `<li>${inline(m[1])}</li>`; }
    else if (!l.trim()) close();
    else { close(); html += `<p>${inline(l)}</p>`; }
  }
  close();
  return html.replace(/\u0000(\d+)\u0000/g, (_, i) => `<pre><code>${esc(blocks[+i])}</code></pre>`);
}

const time = ts => new Date(ts * 1000).toLocaleTimeString("he-IL", { hour: "2-digit", minute: "2-digit" });
const day = ts => { const d = new Date(ts * 1000), t = new Date(); return d.toDateString() === t.toDateString() ? time(ts) : d.toLocaleDateString("he-IL", { day: "numeric", month: "short" }) + " · " + time(ts); };

/* ---------- conversation ---------- */
function addMsg(role, text, ts = Date.now() / 1000, cls = "") {
  $("#chatEmpty")?.remove();
  const el = document.createElement("div");
  el.className = `msg ${role === "user" ? "user" : "dot"} ${cls}`;
  el.innerHTML = `<div class="meta">${role === "user" ? "אתה" : "דוט"} · ${time(ts)}</div><div class="body"></div>`;
  const b = $(".body", el);
  if (role === "user") b.textContent = text; else b.innerHTML = md(text);
  $("#chatLog").append(el);
  scrollDown();
  return el;
}
const scrollDown = () => { const s = $("#chatScroll"); s.scrollTop = s.scrollHeight; };

async function send(text) {
  if (busy || !text.trim()) return;
  busy = true;
  addMsg("user", text);
  const t = document.createElement("div");
  t.className = "typing"; t.innerHTML = "<i></i><i></i><i></i><span class='doing'></span>";
  $("#chatLog").append(t); scrollDown(); setMood("thinking");
  let el = null, acc = "", final = null;
  try {
    const h = { "Content-Type": "application/json" };
    if (TOKEN) h.Authorization = "Bearer " + TOKEN;
    const r = await fetch("/api/chat?stream=1", { method: "POST", headers: h, body: JSON.stringify({ text: (text.startsWith("/") ? "" : tier) + text }) });
    if (!r.ok || !r.body) throw new Error(r.status);
    const reader = r.body.getReader(), dec = new TextDecoder();
    let buf = "";
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let i;
      while ((i = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, i); buf = buf.slice(i + 1);
        if (!line.trim()) continue;
        const e = JSON.parse(line);
        if (e.t === "delta") {
          acc += e.text;
          if (!el) { el = addMsg("dot", ""); $("#chatLog").append(t); }
          $(".body", el).innerHTML = md(acc); scrollDown();
        } else if (e.t === "tool") {
          $(".doing", t).textContent = e.text; $("#moodText").textContent = e.text; scrollDown();
        } else if (e.t === "done") final = e.reply;
      }
    }
    t.remove();
    if (el) $(".body", el).innerHTML = md(final || acc); else addMsg("dot", final || "…");
  } catch (e) {
    t.remove(); addMsg("dot", "לא הצלחתי להגיע לדוט (" + e.message + ").", undefined, "err");
  }
  busy = false; refresh();
}

const input = $("#input");
function grow() { input.style.height = "auto"; input.style.height = input.scrollHeight + "px"; $(".field").classList.toggle("has", !!input.value.trim()); }
input.addEventListener("input", grow);
input.addEventListener("keydown", e => { if (e.key === "Enter" && !e.shiftKey && !e.isComposing) { e.preventDefault(); $("#composer").requestSubmit(); } });
$("#composer").addEventListener("submit", e => { e.preventDefault(); const v = input.value; input.value = ""; grow(); send(v); });
$$("#tier button").forEach(b => b.onclick = () => { $$("#tier button").forEach(x => x.classList.toggle("on", x === b)); tier = b.dataset.tier; input.focus(); });
$$(".hints button").forEach(b => b.onclick = () => { input.value = b.dataset.fill; grow(); input.focus(); });

/* ---------- navigation ---------- */
function show(v) {
  $$("#nav button").forEach(b => b.classList.toggle("on", b.dataset.view === v));
  $$(".view").forEach(s => s.classList.toggle("on", s.id === "v-" + v));
  if (v === "memory") loadMemory();
  if (v === "feed") { $("#cFeed").textContent = ""; try { localStorage.setItem("dot.seen", lastNote); } catch {} }
  if (v === "chat") input.focus();
}
$$("#nav button").forEach(b => b.onclick = () => show(b.dataset.view));
document.addEventListener("keydown", e => {
  if (e.key === "Escape") { $("#pair").hidden = true; return; }
  if ((e.ctrlKey || e.altKey) && /^[1-5]$/.test(e.key)) { e.preventDefault(); show(["chat", "tasks", "approvals", "feed", "memory"][+e.key - 1]); }
  const ap = $("#apprList .ap");
  if (ap && $("#v-approvals").classList.contains("on") && document.activeElement.tagName !== "INPUT") {
    if (e.key === "a" || e.key === "ש") decide(+ap.dataset.id, true);
    if (e.key === "r" || e.key === "ר") decide(+ap.dataset.id, false);
  }
});

/* ---------- state ---------- */
function setMood(m) { $("#orb").dataset.mood = m; $("#moodText").textContent = m === "resting" && state ? `נח עד ${time(state.usage.blocked_until)}` : MOOD[m]; }

function render(s) {
  state = s;
  if (!busy) setMood(s.mood);
  if (s.activity && !busy) $("#moodText").textContent = s.activity;
  // quota
  const p = Math.min(s.usage.pressure, 1);
  $("#qFill").style.width = $("#qDot").style.insetInlineStart = (p * 100).toFixed(1) + "%";
  $("#qNum").textContent = Math.round(s.usage.pressure * 100) + "%";
  $("#qWeek").textContent = "שבוע " + s.usage.week.toFixed(2);
  $(".quota").classList.toggle("high", p > .6);
  // tasks
  const active = s.tasks.filter(t => ["pending", "running", "waiting_approval"].includes(t.status)).length;
  $("#cTasks").textContent = active || "";
  $("#taskList").innerHTML = s.tasks.length ? s.tasks.map(t => `
    <li><span class="st ${t.status}" title="${STATUS[t.status] || t.status}"></span>
      <div class="goal">${esc(t.goal)}</div><div class="steps">${STATUS[t.status] || t.status} · ${t.steps}/${t.max_steps}</div>
      ${t.result ? `<div class="res">${esc(String(t.result))}</div>` : ""}
      ${t.status === "running" ? `<div class="bar"><span style="width:${(100 * t.steps / t.max_steps).toFixed(0)}%"></span></div>` : ""}
    </li>`).join("") : `<div class="none">אין משימות פתוחות.</div>`;
  // approvals
  $("#cAppr").textContent = s.approvals.length || "";
  $("#apprList").innerHTML = s.approvals.length ? s.approvals.map(a => `
    <div class="ap" data-id="${a.id}"><div class="from">משימה #${a.task_id} · ${day(a.ts)}</div>
      <div class="what">${esc(a.action)}</div>${a.detail ? `<pre>${esc(a.detail)}</pre>` : ""}
      <div class="act"><button class="btn yes" onclick="decide(${a.id},true)">אשר <kbd>A</kbd></button>
      <button class="btn" onclick="decide(${a.id},false)">דחה <kbd>R</kbd></button></div></div>`).join("")
    : `<div class="none">אין על מה לחתום. הכל שקט.</div>`;
  // feed
  if (s.notes.length) {
    lastNote = Math.max(lastNote, s.notes[0].id);
    const seen = +(localStorageGet("dot.seen") || 0), fresh = s.notes.filter(n => n.id > seen).length;
    if (!$("#v-feed").classList.contains("on")) $("#cFeed").textContent = fresh || "";
  }
  $("#feedList").innerHTML = s.notes.length ? s.notes.map(n => `
    <li class="p${n.priority}"><div class="t">${day(n.ts)}</div><div class="tt">${esc(n.title)}</div><div class="b">${esc(n.body)}</div></li>`).join("")
    : `<div class="none">עוד לא קרה כלום ששווה לספר.</div>`;
}

async function refresh() {
  try { render(await api("state")); }
  catch { setMood("offline"); }
}
window.decide = async (id, yes) => { await api("approve", { id, approve: yes }); refresh(); };

$("#taskForm").onsubmit = async e => { e.preventDefault(); const v = $("#taskInput").value.trim(); if (!v) return; $("#taskInput").value = ""; await api("task", { goal: v }); refresh(); };
$("#memForm").onsubmit = async e => { e.preventDefault(); const v = $("#memInput").value.trim(); if (!v) return; $("#memInput").value = ""; await api("remember", { text: v }); loadMemory(); };
async function loadMemory() {
  const m = await api("memory").catch(() => []);
  const K = { fact: "עובדה", preference: "העדפה", episode: "אירוע" };
  $("#memList").innerHTML = m.length ? m.map(x => `<li><span class="k">${K[x.kind] || x.kind}</span><span>${esc(x.text)}</span></li>`).join("") : `<div class="none">הזיכרון ריק. ספר לי משהו.</div>`;
}

/* ---------- pairing ---------- */
let pinTimer;
$("#pairBtn").onclick = async () => {
  try {
    const d = await api("pair/new", {});
    $("#pinCode").textContent = d.pin.replace(/(\d{3})(\d{3})/, "$1 $2");
    $("#pinAddr").textContent = (d.ips[0] || "?") + ":" + d.port;
    $("#pair").hidden = false;
    const end = Date.now() + 300000; clearInterval(pinTimer);
    pinTimer = setInterval(() => { const left = end - Date.now(); $("#pinBar").style.width = Math.max(0, left / 3000) + "%"; if (left <= 0) { clearInterval(pinTimer); $("#pinCode").textContent = "פג תוקף"; } }, 1000);
  } catch (e) { alert("Pairing is available only from the computer running Dot."); }
};
$("#pairClose").onclick = () => $("#pair").hidden = true;

/* ---------- boot ---------- */
(async () => {
  try {
    const h = await api("history");
    h.forEach(m => addMsg(m.role === "user" ? "user" : "dot", m.text, m.ts));
  } catch {}
  refresh();
  setInterval(() => { if (!document.hidden && !busy) refresh(); }, 4000);
  input.focus();
})();
