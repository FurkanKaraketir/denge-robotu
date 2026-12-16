package com.dengerobotu.app.report

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

/**
 * Test records that cannot be changed afterwards without it showing (spec 5.2, C4-4):
 *  - each record body is written once, byte for byte, to app-private storage (records/<id>.json);
 *  - its SHA-256 is signed with an EC key that lives in the Android Keystore and cannot be exported;
 *  - each body carries the previous record's hash (prev_hash), so records/chain.txt is a hash chain:
 *    removing, reordering or editing any record breaks the chain from there on;
 *  - the body holds the video's SHA-256, so a cut or replaced video is detected too.
 */
class ReportStore(private val context: Context) {
    val dir = File(context.filesDir, "records").apply { mkdirs() }
    private val chainFile = File(dir, "chain.txt")

    data class Summary(
        val id: String, val taskCode: String, val taskTitle: String,
        val startedAt: String, val pass: Boolean, val durationS: Double,
    )

    data class Verification(
        val hashOk: Boolean,          // body matches the hash in the signature file and the chain
        val signatureOk: Boolean,     // signature valid for that hash
        val ownKey: Boolean,          // signed by this phone's keystore key
        val chainOk: Boolean,         // prev_hash = the previous record's hash
        val videoOk: Boolean?,        // null = no video in the record
        val notes: List<String>,
    ) {
        val ok: Boolean get() = hashOk && signatureOk && ownKey && chainOk && videoOk != false
    }

    fun videoDir(): File =
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, "video").apply { mkdirs() }

    fun videoFile(id: String) = File(videoDir(), "$id.mp4")

    private fun chain(): List<Pair<String, String>> =
        if (!chainFile.exists()) emptyList()
        else chainFile.readLines().mapNotNull { l -> l.trim().split(" ").takeIf { it.size == 2 }?.let { it[0] to it[1] } }

    /** Seal and store a record body. Adds prev_hash; returns the body's hash. */
    @Synchronized
    fun save(id: String, body: JSONObject, summary: Summary): String {
        body.put("prev_hash", chain().lastOrNull()?.second ?: GENESIS)
        val bytes = body.toString(1).toByteArray(Charsets.UTF_8)
        val hash = sha256Hex(bytes)
        val key = keyPair()
        val sig = Signature.getInstance(SIG_ALG).run { initSign(key.first); update(bytes); sign() }
        val bodyFile = File(dir, "$id.json")
        bodyFile.writeBytes(bytes)
        val sigJson = JSONObject()
            .put("id", id)
            .put("sha256", hash)
            .put("alg", SIG_ALG)
            .put("signature", b64(sig))
            .put("public_key", b64(key.second.encoded))
            .put("task_code", summary.taskCode)
            .put("task_title", summary.taskTitle)
            .put("started_at", summary.startedAt)
            .put("verdict", if (summary.pass) "PASS" else "FAIL")
            .put("duration_s", summary.durationS)
        File(dir, "$id.sig.json").writeText(sigJson.toString(1))
        chainFile.appendText("$id $hash\n")
        bodyFile.setReadOnly()
        File(dir, "$id.sig.json").setReadOnly()
        return hash
    }

    fun list(): List<Summary> = chain().asReversed().mapNotNull { (id, _) ->
        runCatching {
            val s = JSONObject(File(dir, "$id.sig.json").readText())
            Summary(id, s.optString("task_code"), s.optString("task_title"), s.optString("started_at"),
                s.optString("verdict") == "PASS", s.optDouble("duration_s"))
        }.getOrNull()
    }

    fun body(id: String): JSONObject? = runCatching { JSONObject(File(dir, "$id.json").readText()) }.getOrNull()
    fun sig(id: String): JSONObject? = runCatching { JSONObject(File(dir, "$id.sig.json").readText()) }.getOrNull()

    fun verify(id: String): Verification {
        val notes = ArrayList<String>()
        val bodyFile = File(dir, "$id.json")
        val sig = sig(id)
        if (!bodyFile.exists() || sig == null) return Verification(false, false, false, false, null, listOf("Kayıt dosyası eksik"))
        val bytes = bodyFile.readBytes()
        val hash = sha256Hex(bytes)
        val ch = chain()
        val idx = ch.indexOfFirst { it.first == id }
        val hashOk = hash == sig.optString("sha256") && idx >= 0 && ch[idx].second == hash
        if (!hashOk) notes += "Kayıt içeriği değiştirilmiş (SHA-256 uyuşmuyor)"
        val pub = runCatching { publicKey(sig.optString("public_key")) }.getOrNull()
        val sigOk = pub != null && runCatching {
            Signature.getInstance(SIG_ALG).run {
                initVerify(pub); update(bytes); verify(Base64.decode(sig.optString("signature"), Base64.NO_WRAP))
            }
        }.getOrDefault(false)
        if (!sigOk) notes += "İmza geçersiz"
        val ownKey = runCatching { b64(keyPair().second.encoded) == sig.optString("public_key") }.getOrDefault(false)
        if (!ownKey) notes += "Bu telefonun anahtarıyla imzalanmamış"
        val body = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
        val prevExpected = if (idx > 0) ch[idx - 1].second else GENESIS
        val chainOk = idx >= 0 && body?.optString("prev_hash") == prevExpected
        if (!chainOk) notes += "Kayıt zinciri kopuk (önceki kayıt silinmiş veya değiştirilmiş)"
        val video = body?.optJSONObject("video")
        val videoOk = if (video == null) null else {
            val f = videoFile(id)
            f.exists() && sha256Hex(f) == video.optString("sha256")
        }
        if (videoOk == false) notes += "Video değiştirilmiş veya silinmiş"
        return Verification(hashOk, sigOk, ownKey, chainOk, videoOk, notes)
    }

    /** Files to share: an HTML report, the sealed JSON + signature and the video. */
    fun exportUris(id: String): ArrayList<Uri> {
        val out = File(context.cacheDir, "export").apply { mkdirs() }
        val body = body(id) ?: return arrayListOf()
        val sig = sig(id) ?: return arrayListOf()
        val html = File(out, "$id.html")
        html.writeText(ReportHtml.build(body, sig, verify(id)))
        val json = File(out, "$id.json").also { File(dir, "$id.json").copyTo(it, overwrite = true) }
        val sigF = File(out, "$id.sig.json").also { File(dir, "$id.sig.json").copyTo(it, overwrite = true) }
        val auth = "${context.packageName}.files"
        val uris = arrayListOf(
            FileProvider.getUriForFile(context, auth, html),
            FileProvider.getUriForFile(context, auth, json),
            FileProvider.getUriForFile(context, auth, sigF),
        )
        val v = videoFile(id)
        if (v.exists()) uris += FileProvider.getUriForFile(context, auth, v)
        return uris
    }

    fun videoUri(id: String): Uri? = videoFile(id).takeIf { it.exists() }
        ?.let { FileProvider.getUriForFile(context, "${context.packageName}.files", it) }

    private fun keyPair(): Pair<PrivateKey, PublicKey> {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let { return it.privateKey to it.certificate.publicKey }
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        kpg.initialize(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .build()
        )
        val kp = kpg.generateKeyPair()
        return kp.private to kp.public
    }

    companion object {
        const val GENESIS = "GENESIS"
        private const val KEY_ALIAS = "denge_robotu_report"
        private const val SIG_ALG = "SHA256withECDSA"

        fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
        private fun publicKey(b64: String): PublicKey =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(b64, Base64.NO_WRAP)))

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { ins ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = ins.read(buf); if (n <= 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
