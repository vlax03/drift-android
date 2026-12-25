package com.drift.recorder.sync

import android.content.Context
import com.drift.recorder.ai.LocalMeetingSummarizer
import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LaptopBridgeState(
    val isRunning: Boolean = false,
    val url: String? = null,
    val pin: String? = null,
    val error: String? = null
)

/**
 * Lightweight, zero-dependency local Wi-Fi web portal built into Drift so your laptop browser
 * can filter meetings, inspect summaries & action items by party/deadline, download CSV/Markdown,
 * or copy filtered AI prompt packs for Claude/ChatGPT/Gemini — $0 and zero software to install.
 *
 * Protected by a per-session 6-digit PIN and runs only while explicitly toggled ON.
 */
class LaptopBridgeServer(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private val _state = MutableStateFlow(LaptopBridgeState())
    val state: StateFlow<LaptopBridgeState> = _state.asStateFlow()

    fun start() {
        if (_state.value.isRunning) return
        val ip = findLocalWifiIpv4()
        if (ip == null) {
            _state.value = LaptopBridgeState(
                isRunning = false,
                error = "Connect your phone to Wi-Fi first"
            )
            return
        }

        val pin = "%06d".format(Locale.US, SecureRandom().nextInt(1_000_000))
        val socket = runCatching { ServerSocket(DEFAULT_PORT) }
            .getOrElse { runCatching { ServerSocket(0) }.getOrNull() }

        if (socket == null) {
            _state.value = LaptopBridgeState(
                isRunning = false,
                error = "Could not open local port"
            )
            return
        }

        serverSocket = socket
        val port = socket.localPort
        _state.value = LaptopBridgeState(
            isRunning = true,
            url = "http://$ip:$port",
            pin = pin,
            error = null
        )

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                launch { handleClient(client, pin) }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        _state.value = LaptopBridgeState(isRunning = false)
    }

    private suspend fun handleClient(socket: Socket, expectedPin: String) {
        socket.use { client ->
            client.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            // Drain HTTP headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            if (method != "GET") {
                writeResponse(client, 405, "text/plain; charset=utf-8", "Method Not Allowed")
                return
            }

            val (path, query) = parsePathAndQuery(rawTarget)
            if (path == "/" || path == "/index.html") {
                writeResponse(client, 200, "text/html; charset=utf-8", buildPortalHtml())
                return
            }

            val suppliedPin = query["pin"].orEmpty()
            if (!constantTimeEquals(expectedPin, suppliedPin)) {
                writeResponse(
                    client,
                    401,
                    "application/json; charset=utf-8",
                    """{"error":"Invalid PIN"}"""
                )
                return
            }

            val dao = DriftDatabase.get(appContext).dao()
            val recordings = dao.getAllRecordingsOnce()
            val summariesById = dao.getAllSummariesOnce().associateBy { it.recordingId }
            val allActions = dao.getAllActionItemsOnce()
            val actionsByRec = allActions.groupBy { it.recordingId }

            when (path) {
                "/api/data.json" -> {
                    val segmentsByRec = recordings.associate { it.id to dao.getSegmentsOnce(it.id) }
                    val json = buildExportJson(recordings, summariesById, actionsByRec, segmentsByRec)
                    writeResponse(client, 200, "application/json; charset=utf-8", json)
                }

                "/api/meetings.csv" -> {
                    val csv = TranscriptExporter.formatMeetingsSummaryCsv(recordings, summariesById, actionsByRec)
                    writeResponse(
                        client,
                        200,
                        "text/csv; charset=utf-8",
                        csv,
                        extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"drift-meetings.csv\"")
                    )
                }

                "/api/actions.csv" -> {
                    val csv = TranscriptExporter.formatActionItemsCsv(recordings.associateBy { it.id }, allActions)
                    writeResponse(
                        client,
                        200,
                        "text/csv; charset=utf-8",
                        csv,
                        extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"drift-action-items.csv\"")
                    )
                }

                "/api/brief.md" -> {
                    val md = buildMasterMarkdown(recordings, summariesById, actionsByRec)
                    writeResponse(
                        client,
                        200,
                        "text/markdown; charset=utf-8",
                        md,
                        extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"drift-brief.md\"")
                    )
                }

                "/api/report.txt" -> {
                    val segmentsByRec = recordings.associate { it.id to dao.getSegmentsOnce(it.id) }
                    val txt = TranscriptExporter.formatBatchStructuredTxt(
                        recordings = recordings,
                        summariesById = summariesById,
                        actionsByRecordingId = actionsByRec,
                        segmentsByRecordingId = segmentsByRec
                    )
                    writeResponse(
                        client,
                        200,
                        "text/plain; charset=utf-8",
                        txt,
                        extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"drift-report.txt\"")
                    )
                }

                else -> writeResponse(client, 404, "text/plain; charset=utf-8", "Not Found")
            }
        }
    }

    private fun writeResponse(
        socket: Socket,
        status: Int,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val statusText = when (status) {
            200 -> "OK"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            extraHeaders.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        const val DEFAULT_PORT = 8765

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        internal fun parsePathAndQuery(rawTarget: String): Pair<String, Map<String, String>> {
            val qIdx = rawTarget.indexOf('?')
            if (qIdx < 0) return rawTarget to emptyMap()
            val path = rawTarget.substring(0, qIdx)
            val queryStr = rawTarget.substring(qIdx + 1)
            val map = linkedMapOf<String, String>()
            queryStr.split('&').forEach { pair ->
                if (pair.isEmpty()) return@forEach
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                runCatching {
                    map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
                }
            }
            return path to map
        }

        internal fun findLocalWifiIpv4(): String? = runCatching {
            val candidates = mutableListOf<Pair<Int, String>>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase(Locale.US)
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val priority = when {
                            name.startsWith("wlan") || name.startsWith("wifi") -> 0
                            addr.isSiteLocalAddress -> 1
                            else -> 2
                        }
                        candidates += priority to ip
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        }.getOrNull()

        fun buildExportJson(
            recordings: List<RecordingEntity>,
            summariesById: Map<String, MeetingSummaryEntity>,
            actionsByRec: Map<String, List<ActionItemEntity>>,
            segmentsByRec: Map<String, List<SegmentEntity>>
        ): String {
            val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
            val arr = JSONArray()
            recordings.forEach { rec ->
                val sum = summariesById[rec.id]
                val segs = segmentsByRec[rec.id].orEmpty()
                val acts = actionsByRec[rec.id].orEmpty()
                val speakers = segs.map { it.speakerLabel }.distinct()
                val d = Date(rec.createdAtMs)

                arr.put(
                    JSONObject().apply {
                        put("id", rec.id)
                        put("title", rec.title)
                        put("date", dateFmt.format(d))
                        put("time", timeFmt.format(d))
                        put("createdAtMs", rec.createdAtMs)
                        put("durationSec", (rec.speechDurationMs.takeIf { it > 0L } ?: rec.durationMs) / 1000L)
                        put("tag", rec.tagLabel ?: "")
                        put("status", rec.transcriptionStatus)
                        put("participants", JSONArray(speakers))
                        put("overview", sum?.overview ?: "")
                        put("keyPoints", JSONArray(LocalMeetingSummarizer.parseStringList(sum?.keyPointsJson)))
                        put("decisions", JSONArray(LocalMeetingSummarizer.parseStringList(sum?.decisionsJson)))
                        put("actionItems", JSONArray().apply {
                            acts.forEach { a ->
                                put(JSONObject().apply {
                                    put("owner", a.owner)
                                    put("task", a.task)
                                    put("deadline", a.deadline)
                                    put("deadlineIso", a.deadlineIso ?: "")
                                    put("completed", a.completed)
                                })
                            }
                        })
                        put("transcript", segs.joinToString("\n") { "${it.speakerLabel}: ${it.originalText}" })
                    }
                )
            }
            return JSONObject().apply {
                put("generatedAtMs", System.currentTimeMillis())
                put("meetings", arr)
            }.toString()
        }

        fun buildMasterMarkdown(
            recordings: List<RecordingEntity>,
            summariesById: Map<String, MeetingSummaryEntity>,
            actionsByRec: Map<String, List<ActionItemEntity>>
        ): String {
            val sb = StringBuilder()
            sb.appendLine("# Drift Field Meetings & Action Items")
            sb.appendLine()
            recordings.forEach { rec ->
                sb.appendLine(
                    TranscriptExporter.formatSummaryMarkdown(
                        recording = rec,
                        summary = summariesById[rec.id],
                        actionItems = actionsByRec[rec.id].orEmpty()
                    )
                )
                sb.appendLine()
                sb.appendLine("---")
                sb.appendLine()
            }
            return sb.toString().trim()
        }

        private fun buildPortalHtml(): String = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Drift — Laptop Bridge</title>
<style>
  :root { --bg:#fff; --ink:#0a0a0a; --ice:#dff0ff; --blue:#2b6cb0; --line:#e6e6e6; --muted:#666; }
  * { box-sizing:border-box; }
  body { margin:0; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; background:var(--bg); color:var(--ink); }
  header { padding:20px 28px; border-bottom:1px solid var(--line); display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:12px; }
  .brand { font-weight:800; letter-spacing:2px; font-size:15px; }
  .sub { font-size:12px; color:var(--blue); font-weight:600; }
  main { max-width:1100px; margin:0 auto; padding:24px 28px 60px; }
  .card { border:1px solid var(--line); border-radius:12px; padding:18px; margin-bottom:14px; background:#fff; }
  .pin-box { max-width:360px; margin:60px auto; text-align:center; }
  input, select { padding:9px 12px; border:1px solid var(--line); border-radius:8px; font-size:13px; background:#fff; color:var(--ink); }
  button { padding:9px 14px; border-radius:20px; border:1px solid var(--ink); background:var(--ink); color:#fff; font-size:12px; font-weight:600; cursor:pointer; }
  button.ghost { background:#fff; color:var(--ink); }
  button.blue { background:var(--ice); color:var(--blue); border-color:transparent; }
  .bar { display:flex; flex-wrap:wrap; gap:8px; margin-bottom:16px; align-items:center; }
  .pill { display:inline-block; padding:3px 9px; border-radius:12px; background:var(--ice); color:var(--blue); font-size:11px; font-weight:700; margin-right:6px; }
  .meta { font-size:12px; color:var(--muted); margin:4px 0 10px; }
  table { width:100%; border-collapse:collapse; font-size:13px; }
  th, td { text-align:left; padding:10px 8px; border-bottom:1px solid var(--line); vertical-align:top; }
  th { font-size:11px; text-transform:uppercase; letter-spacing:.8px; color:var(--blue); }
  details { margin-top:10px; }
  pre { white-space:pre-wrap; font-family:ui-monospace,SFMono-Regular,monospace; font-size:12px; background:#fafafa; padding:12px; border-radius:8px; border:1px solid var(--line); }
  .hidden { display:none; }
  .toast { position:fixed; bottom:20px; right:20px; background:var(--ink); color:#fff; padding:10px 16px; border-radius:20px; font-size:12px; }
</style>
</head>
<body>
<header>
  <div><span class="brand">DRIFT</span> <span class="sub">LAPTOP BRIDGE · LOCAL WI-FI</span></div>
  <div id="hdrActions" class="bar hidden" style="margin:0">
    <button class="blue" onclick="copyAiPack()">Copy Filtered AI Prompt Pack</button>
    <button class="ghost" onclick="downloadTxt()">Structured .TXT</button>
    <button class="ghost" onclick="downloadCsv('meetings')">Meetings CSV</button>
    <button class="ghost" onclick="downloadCsv('actions')">Action Items CSV</button>
    <button class="ghost" onclick="downloadBrief()">Markdown Brief</button>
  </div>
</header>
<main>
  <div id="pinView" class="card pin-box">
    <h3 style="margin-top:0">Enter 6-Digit PIN from Drift</h3>
    <p class="meta">Shown in Drift → Settings → Laptop Bridge</p>
    <div style="display:flex;gap:8px;justify-content:center;margin-top:14px">
      <input id="pinInput" maxlength="6" placeholder="123456" style="width:140px;text-align:center;font-size:18px;letter-spacing:3px"/>
      <button onclick="unlock()">Connect</button>
    </div>
    <p id="pinErr" class="meta" style="color:#c53030"></p>
  </div>

  <div id="appView" class="hidden">
    <div class="bar">
      <input id="q" placeholder="Search meetings, people, tasks..." oninput="render()" style="flex:1;min-width:200px"/>
      <select id="personFilter" onchange="render()"><option value="">All People</option></select>
      <select id="tagFilter" onchange="render()"><option value="">All Tags</option></select>
      <select id="dateFilter" onchange="render()">
        <option value="all">All Dates</option>
        <option value="7">Last 7 Days</option>
        <option value="30">Last 30 Days</option>
      </select>
      <button id="btnMeetings" onclick="setView('meetings')">Meetings</button>
      <button id="btnActions" class="ghost" onclick="setView('actions')">Action Items</button>
    </div>
    <div id="content"></div>
  </div>
</main>
<div id="toast" class="toast hidden"></div>
<script>
let PIN = '';
let MEETINGS = [];
let VIEW = 'meetings';

function toast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg; el.classList.remove('hidden');
  setTimeout(() => el.classList.add('hidden'), 2400);
}
function esc(s) {
  return String(s || '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}
async function unlock() {
  PIN = document.getElementById('pinInput').value.trim();
  const res = await fetch('/api/data.json?pin=' + encodeURIComponent(PIN));
  if (!res.ok) { document.getElementById('pinErr').textContent = 'Invalid PIN. Check Drift on your phone.'; return; }
  const data = await res.json();
  MEETINGS = data.meetings || [];
  populateFilters();
  document.getElementById('pinView').classList.add('hidden');
  document.getElementById('appView').classList.remove('hidden');
  document.getElementById('hdrActions').classList.remove('hidden');
  render();
}
function populateFilters() {
  const people = new Set(), tags = new Set();
  MEETINGS.forEach(m => {
    (m.participants || []).forEach(p => people.add(p));
    (m.actionItems || []).forEach(a => { if (a.owner) people.add(a.owner); });
    if (m.tag) tags.add(m.tag);
  });
  const pf = document.getElementById('personFilter');
  [...people].sort().forEach(p => pf.insertAdjacentHTML('beforeend', '<option value="'+esc(p)+'">'+esc(p)+'</option>'));
  const tf = document.getElementById('tagFilter');
  [...tags].sort().forEach(t => tf.insertAdjacentHTML('beforeend', '<option value="'+esc(t)+'">'+esc(t)+'</option>'));
}
function setView(v) {
  VIEW = v;
  document.getElementById('btnMeetings').className = v === 'meetings' ? '' : 'ghost';
  document.getElementById('btnActions').className = v === 'actions' ? '' : 'ghost';
  render();
}
function filteredMeetings() {
  const q = document.getElementById('q').value.trim().toLowerCase();
  const person = document.getElementById('personFilter').value;
  const tag = document.getElementById('tagFilter').value;
  const days = document.getElementById('dateFilter').value;
  const cutoff = days === 'all' ? 0 : (Date.now() - Number(days) * 86400000);
  return MEETINGS.filter(m => {
    if (cutoff && m.createdAtMs < cutoff) return false;
    if (tag && m.tag !== tag) return false;
    if (person) {
      const inPart = (m.participants || []).includes(person);
      const inAct = (m.actionItems || []).some(a => a.owner === person);
      if (!inPart && !inAct) return false;
    }
    if (q) {
      const hay = [m.title, m.tag, m.overview, m.transcript, ...(m.participants||[]), ...(m.actionItems||[]).map(a => a.owner+' '+a.task+' '+a.deadline)].join(' ').toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
}
function render() {
  const list = filteredMeetings();
  const el = document.getElementById('content');
  if (list.length === 0) { el.innerHTML = '<div class="card">No matching meetings.</div>'; return; }
  if (VIEW === 'actions') {
    const rows = [];
    list.forEach(m => (m.actionItems || []).forEach(a => rows.push({ m, a })));
    if (rows.length === 0) { el.innerHTML = '<div class="card">No action items in filtered meetings.</div>'; return; }
    el.innerHTML = '<div class="card"><table><thead><tr><th>Date</th><th>Meeting</th><th>Party</th><th>Action Item</th><th>Deadline</th><th>Status</th></tr></thead><tbody>' +
      rows.map(({m, a}) => '<tr><td>'+esc(m.date)+'</td><td>'+esc(m.title)+'</td><td><span class="pill">'+esc(a.owner)+'</span></td><td>'+esc(a.task)+'</td><td>'+esc(a.deadline||'—')+'</td><td>'+(a.completed?'Done':'Open')+'</td></tr>').join('') +
      '</tbody></table></div>';
    return;
  }
  el.innerHTML = list.map(m => {
    const actions = (m.actionItems || []).map(a => '<tr><td><span class="pill">'+esc(a.owner)+'</span></td><td>'+esc(a.task)+'</td><td>'+esc(a.deadline||'—')+'</td><td>'+(a.completed?'Done':'Open')+'</td></tr>').join('');
    const decisions = (m.decisions || []).map(d => '<li>'+esc(d)+'</li>').join('');
    return '<div class="card">' +
      '<div style="display:flex;justify-content:space-between;align-items:center;gap:8px"><h3 style="margin:0">'+esc(m.title)+'</h3>' +
      (m.tag ? '<span class="pill">'+esc(m.tag)+'</span>' : '') + '</div>' +
      '<div class="meta">'+esc(m.date)+' '+esc(m.time)+' · People: '+esc((m.participants||[]).join(', ')||'—')+'</div>' +
      (m.overview ? '<p style="line-height:1.55">'+esc(m.overview)+'</p>' : '') +
      (decisions ? '<div><strong>Decisions</strong><ul>'+decisions+'</ul></div>' : '') +
      (actions ? '<div><strong>Action Items & Deadlines</strong><table><thead><tr><th>Party</th><th>Task</th><th>Deadline</th><th>Status</th></tr></thead><tbody>'+actions+'</tbody></table></div>' : '') +
      (m.transcript ? '<details><summary style="cursor:pointer;color:var(--blue);font-size:12px;font-weight:600">Show Full Transcript</summary><pre>'+esc(m.transcript)+'</pre></details>' : '') +
      '</div>';
  }).join('');
}
function downloadCsv(kind) {
  window.location = '/api/' + kind + '.csv?pin=' + encodeURIComponent(PIN);
}
function downloadBrief() {
  window.location = '/api/brief.md?pin=' + encodeURIComponent(PIN);
}
function downloadTxt() {
  window.location = '/api/report.txt?pin=' + encodeURIComponent(PIN);
}
async function copyAiPack() {
  const list = filteredMeetings();
  const prompt = [
    'Use the following Drift field meeting summaries and transcripts to build structured profiles, tables, and follow-up reports (grouped by person and deadline):',
    '',
    ...list.map(m => [
      '=== ' + m.date + ' — ' + m.title + (m.tag ? ' ['+m.tag+']' : '') + ' ===',
      'Participants: ' + (m.participants||[]).join(', '),
      m.overview ? 'Summary: ' + m.overview : '',
      ...(m.actionItems||[]).map(a => '- ['+(a.completed?'x':' ')+'] ' + a.owner + ': ' + a.task + (a.deadline ? ' (Due: '+a.deadline+')' : '')),
      m.transcript ? '\nTranscript:\n' + m.transcript : ''
    ].filter(Boolean).join('\n'))
  ].join('\n\n');
  await navigator.clipboard.writeText(prompt);
  toast('Copied ' + list.length + ' meeting(s) for Claude / ChatGPT / Gemini');
}
document.getElementById('pinInput').addEventListener('keydown', e => { if (e.key === 'Enter') unlock(); });
</script>
</body>
</html>
        """.trimIndent()
    }
}
