package com.dengerobotu.app.report

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** A self-contained HTML page for a sealed record, to share with the jury. */
object ReportHtml {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun n(v: Double) = String.format(Locale.US, "%.2f", v)

    fun build(body: JSONObject, sig: JSONObject, v: ReportStore.Verification): String {
        val task = body.optJSONObject("task") ?: JSONObject()
        val pass = body.optString("verdict") == "PASS"
        val crit = body.optJSONArray("criteria") ?: JSONArray()
        val meas = body.optJSONObject("measurements") ?: JSONObject()
        val video = body.optJSONObject("video")
        val sb = StringBuilder()
        sb.append("""<!DOCTYPE html><html lang="tr"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(body.optString("id"))}</title>
<style>body{font:15px/1.45 system-ui,sans-serif;margin:24px auto;max-width:860px;padding:0 16px;color:#1b1f23}
h1{font-size:22px;margin:0 0 4px}h2{font-size:17px;margin:26px 0 8px}.muted{color:#667}
.verdict{display:inline-block;padding:6px 14px;border-radius:8px;font-weight:700;font-size:18px;color:#fff;background:${if (pass) "#1e7d4f" else "#b3261e"}}
table{border-collapse:collapse;width:100%}td,th{padding:5px 8px;border-bottom:1px solid #e3e6ea;text-align:left;vertical-align:top}
th{font-weight:600;color:#445}.ok{color:#1e7d4f;font-weight:600}.bad{color:#b3261e;font-weight:600}
code,pre{font:12px ui-monospace,Consolas,monospace}pre{white-space:pre-wrap;word-break:break-all;background:#f5f6f8;padding:10px;border-radius:6px}
svg{background:#fafbfc;border:1px solid #e3e6ea;border-radius:6px}</style></head><body>""")
        sb.append("<h1>${esc(task.optString("code"))} · ${esc(task.optString("title"))}</h1>")
        sb.append("<p class=muted>Kayıt ${esc(body.optString("id"))} · başlangıç ${esc(body.optString("started_at"))} · süre ${n(body.optDouble("duration_ms") / 1000)} s · bitiş: ${esc(body.optString("end_reason"))}</p>")
        sb.append("<p><span class=verdict>${if (pass) "BAŞARILI (PASS)" else "BAŞARISIZ (FAIL)"}</span></p>")

        sb.append("<h2>Ölçütler</h2><table><tr><th>Ölçüt</th><th>Ölçülen</th><th>Sınır</th><th>Sonuç</th></tr>")
        for (i in 0 until crit.length()) {
            val c = crit.getJSONObject(i)
            val ok = c.optBoolean("pass")
            val req = c.optBoolean("required", true)
            sb.append("<tr><td>${esc(c.optString("title"))}${if (req) "" else " <span class=muted>(bilgi)</span>"}</td><td>${esc(c.optString("measured"))}</td><td>${esc(c.optString("limit"))}</td>")
            sb.append("<td class=${if (ok) "ok" else "bad"}>${if (ok) "✔" else "✘"}</td></tr>")
        }
        sb.append("</table>")

        sb.append("<h2>Ölçümler</h2><table>")
        for (k in meas.keys()) sb.append("<tr><td><code>${esc(k)}</code></td><td>${esc(meas.opt(k)?.toString() ?: "null")}</td></tr>")
        sb.append("</table>")

        trajectory(body.optJSONArray("camera"))?.let { sb.append("<h2>Kamerada yol (üstten, m)</h2>").append(it) }
        tiltChart(body.optJSONArray("telemetry"))?.let { sb.append("<h2>Eğim ve şarj (telemetri)</h2>").append(it) }

        sb.append("<h2>Bütünlük</h2><table>")
        fun row(k: String, ok: Boolean?, text: String) =
            sb.append("<tr><td>$k</td><td class=${if (ok == false) "bad" else "ok"}>${esc(text)}</td></tr>")
        row("Kayıt SHA-256", v.hashOk, sig.optString("sha256"))
        row("İmza (${esc(sig.optString("alg"))})", v.signatureOk, if (v.signatureOk) "geçerli" else "GEÇERSİZ")
        row("İmzalayan anahtar", v.ownKey, if (v.ownKey) "bu telefonun Keystore anahtarı" else "başka anahtar")
        row("Kayıt zinciri", v.chainOk, "önceki: " + body.optString("prev_hash"))
        row("Video", v.videoOk, if (video == null) "yok (zaman damgalı kayıt)" else "${video.optString("file")} · SHA-256 ${video.optString("sha256")}" + if (v.videoOk == false) " · DEĞİŞMİŞ" else "")
        sb.append("</table>")
        if (v.notes.isNotEmpty()) sb.append("<p class=bad>${v.notes.joinToString("<br>") { esc(it) }}</p>")
        sb.append("<p class=muted>Doğrulama: <code>${esc(body.optString("id"))}.json</code> dosyasının SHA-256'sı yukarıdaki değerle aynı olmalı; imza bu değere, <code>.sig.json</code> içindeki açık anahtarla (X.509, base64) ECDSA P-256 olarak doğrulanır.</p>")
        sb.append("<details><summary>Açık anahtar ve imza</summary><pre>public_key: ${esc(sig.optString("public_key"))}\nsignature: ${esc(sig.optString("signature"))}</pre></details>")
        sb.append("<details><summary>Ham kayıt (JSON)</summary><pre>${esc(body.toString(1))}</pre></details>")
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun trajectory(cam: JSONArray?): String? {
        if (cam == null) return null
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
        for (i in 0 until cam.length()) {
            val o = cam.getJSONObject(i)
            if (o.optInt("v") != 1) continue
            xs += -o.optDouble("lat"); ys += o.optDouble("fwd")   // robot's left drawn to the left, forward up
        }
        if (xs.size < 2) return null
        val minX = min(xs.min(), -0.2); val maxX = max(xs.max(), 0.2)
        val minY = min(ys.min(), -0.2); val maxY = max(ys.max(), 0.2)
        val span = max(maxX - minX, maxY - minY) * 1.1
        val cx = (minX + maxX) / 2; val cy = (minY + maxY) / 2
        val w = 360.0
        fun px(x: Double) = (x - cx) / span * w + w / 2
        fun py(y: Double) = w / 2 - (y - cy) / span * w
        val pts = xs.indices.joinToString(" ") { "${n(px(xs[it]))},${n(py(ys[it]))}" }
        return """<svg width="360" height="360" viewBox="0 0 360 360"><polyline fill="none" stroke="#1e6f5c" stroke-width="2" points="$pts"/>
<circle cx="${n(px(xs.first()))}" cy="${n(py(ys.first()))}" r="5" fill="#1e6f5c"/><circle cx="${n(px(xs.last()))}" cy="${n(py(ys.last()))}" r="5" fill="#b3261e"/>
<text x="8" y="18" font-size="12" fill="#667">yeşil: başlangıç · kırmızı: bitiş · ölçek: kare kenarı ${n(span)} m · yukarı = başlangıçtaki ileri yön</text></svg>"""
    }

    private fun tiltChart(tel: JSONArray?): String? {
        if (tel == null || tel.length() < 2) return null
        val t = ArrayList<Double>(); val a = ArrayList<Double>(); val ch = ArrayList<Boolean>()
        for (i in 0 until tel.length()) {
            val o = tel.getJSONObject(i)
            val raw = o.optJSONObject("data") ?: continue
            val tilt = raw.optDouble("tilt")
            if (tilt.isNaN()) continue
            t += o.optDouble("t_ms") / 1000; a += tilt; ch += raw.optBoolean("charging")
        }
        if (t.size < 2) return null
        val w = 800.0; val h = 200.0
        val t0 = t.first(); val t1 = max(t.last(), t0 + 1)
        val lim = max(15.0, a.maxOf { kotlin.math.abs(it) })
        fun px(x: Double) = (x - t0) / (t1 - t0) * (w - 20) + 10
        fun py(y: Double) = h / 2 - y / lim * (h / 2 - 10)
        val pts = t.indices.joinToString(" ") { "${n(px(t[it]))},${n(py(a[it]))}" }
        val bars = StringBuilder()
        for (i in 0 until t.size - 1) if (ch[i]) {
            bars.append("<rect x=\"${n(px(t[i]))}\" y=\"0\" width=\"${n(px(t[i + 1]) - px(t[i]))}\" height=\"${n(h)}\" fill=\"#1e7d4f\" opacity=\"0.12\"/>")
        }
        return """<svg width="100%" viewBox="0 0 800 200" preserveAspectRatio="none">$bars
<line x1="0" x2="800" y1="${n(py(0.0))}" y2="${n(py(0.0))}" stroke="#ccd"/><polyline fill="none" stroke="#2457a6" stroke-width="1.5" points="$pts"/>
<text x="8" y="16" font-size="12" fill="#667">eğim (±${n(lim)}°) · yeşil alan: şarj var · ${n(t1 - t0)} s</text></svg>"""
    }
}
