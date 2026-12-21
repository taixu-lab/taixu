package top.wkbin.taixu.runtime.browser.inject

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** [BlobDownloadCaptureInstaller.readBlobExpression] 的解析结果。 */
data class BlobReadResult(
    val ok: Boolean,
    val mimeType: String = "",
    val size: Long = 0L,
    val base64: String? = null,
    val error: String? = null,
)

/**
 * `blob:` 下载捕获注入器（[PageScriptInstaller] 实现）：
 * 网页通过 `URL.createObjectURL(blob)` 生成下载链接后往往立刻调用 `revokeObjectURL`，
 * 导致宿主无法事后读取。本注入器在 document-start 阶段包装：
 * - `URL.createObjectURL`：按 FIFO 保留最近 [maxEntries] 个 blob（默认 32）；
 * - `URL.revokeObjectURL`：延迟 [revokeDelayMs]（默认 30s）再移除引用并释放；
 * - `window.__taixuReadBlob(url, maxBytes)`：读取缓存 blob 为 Base64（默认上限 20 MiB）。
 *
 * Adapted from wangzan101/Mika (Apache-2.0, commit fa9e538).
 */
class BlobDownloadCaptureInstaller(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val revokeDelayMs: Long = DEFAULT_REVOKE_DELAY_MS,
) : PageScriptInstaller {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val docStartHandles = ConcurrentHashMap<String, ScriptHandler>()
    private val bootstrapScript: String = captureBootstrapScript(maxEntries, revokeDelayMs)

    override fun onWebViewCreated(tabId: String, view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                docStartHandles[tabId] =
                    WebViewCompat.addDocumentStartJavaScript(view, bootstrapScript, setOf("*"))
            }
        }
    }

    override fun injectFallback(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        runCatching { view.evaluateJavascript(bootstrapScript, null) }
    }

    override fun verifyInstalled(view: WebView) {
        runCatching {
            view.evaluateJavascript("!!window.__taixuBlobCaptureInstalled") { present ->
                if (present != "true") view.evaluateJavascript(bootstrapScript, null)
            }
        }
    }

    override fun onWebViewDestroyed(tabId: String, view: WebView) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            docStartHandles.remove(tabId)?.let { runCatching { it.remove() } }
        } else {
            mainHandler.post {
                docStartHandles.remove(tabId)?.let { runCatching { it.remove() } }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 32
        const val DEFAULT_REVOKE_DELAY_MS: Long = 30_000L
        const val DEFAULT_MAX_BYTES: Long = 20L * 1024L * 1024L

        private val json = Json { ignoreUnknownKeys = true }

        /** 生成幂等的 document-start 捕获脚本（纯字符串，便于 JVM 单测校验）。 */
        fun captureBootstrapScript(
            maxEntries: Int = DEFAULT_MAX_ENTRIES,
            revokeDelayMs: Long = DEFAULT_REVOKE_DELAY_MS,
        ): String {
            require(maxEntries > 0) { "maxEntries must be positive: $maxEntries" }
            require(revokeDelayMs >= 0L) { "revokeDelayMs must be non-negative: $revokeDelayMs" }
            return """
                (function() {
                  if (window.__taixuBlobCaptureInstalled) return;
                  window.__taixuBlobCaptureInstalled = true;
                  var MAX_ENTRIES = $maxEntries;
                  var REVOKE_DELAY_MS = $revokeDelayMs;
                  var store = new Map();
                  var timers = new Map();
                  var origCreate = URL.createObjectURL.bind(URL);
                  var origRevoke = URL.revokeObjectURL.bind(URL);

                  function evictIfNeeded() {
                    while (store.size > MAX_ENTRIES) {
                      var oldest = store.keys().next().value;
                      if (oldest === undefined) break;
                      store.delete(oldest);
                      var t = timers.get(oldest);
                      if (t !== undefined) { clearTimeout(t); timers.delete(oldest); }
                    }
                  }

                  URL.createObjectURL = function(obj) {
                    var url = origCreate(obj);
                    if (obj && typeof obj === 'object' && typeof obj.size === 'number') {
                      store.set(url, obj);
                      evictIfNeeded();
                    }
                    return url;
                  };

                  URL.revokeObjectURL = function(url) {
                    if (!store.has(url)) { origRevoke(url); return; }
                    if (timers.has(url)) return;
                    var timer = setTimeout(function() {
                      timers.delete(url);
                      store.delete(url);
                      try { origRevoke(url); } catch (_) {}
                    }, REVOKE_DELAY_MS);
                    timers.set(url, timer);
                  };

                  window.__taixuReadBlob = function(url, maxBytes) {
                    var limit = (typeof maxBytes === 'number' && maxBytes > 0) ? maxBytes : $DEFAULT_MAX_BYTES;
                    var blob = store.get(url);
                    if (!blob) {
                      return Promise.resolve(JSON.stringify({ ok: false, error: 'blob_not_found' }));
                    }
                    if (blob.size > limit) {
                      return Promise.resolve(JSON.stringify({
                        ok: false,
                        error: 'blob_too_large',
                        size: blob.size,
                        mimeType: blob.type || ''
                      }));
                    }
                    return new Promise(function(resolve) {
                      var reader = new FileReader();
                      reader.onload = function() {
                        var dataUrl = String(reader.result || '');
                        var comma = dataUrl.indexOf(',');
                        var b64 = comma >= 0 ? dataUrl.slice(comma + 1) : '';
                        resolve(JSON.stringify({
                          ok: true,
                          mimeType: blob.type || 'application/octet-stream',
                          size: blob.size,
                          base64: b64
                        }));
                      };
                      reader.onerror = function() {
                        resolve(JSON.stringify({ ok: false, error: 'blob_read_failed', size: blob.size }));
                      };
                      reader.readAsDataURL(blob);
                    });
                  };
                })();
            """.trimIndent()
        }

        /** 生成调用 `window.__taixuReadBlob` 的 JS 表达式（安全转义 [url]）。 */
        fun readBlobExpression(
            url: String,
            maxBytes: Long = DEFAULT_MAX_BYTES,
        ): String {
            val escapedUrl = JsonPrimitive(url).toString()
            return "(typeof window.__taixuReadBlob === 'function' ? window.__taixuReadBlob($escapedUrl, $maxBytes) : Promise.resolve(JSON.stringify({ok:false,error:'capture_not_installed'})))"
        }

        /** 解析 `window.__taixuReadBlob` 返回的 JSON 字符串（兼容 WebView evaluateJavascript 外层引号）。 */
        fun parseBlobPayload(rawJson: String): BlobReadResult {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty() || trimmed == "null") {
                return BlobReadResult(ok = false, error = "empty_payload")
            }
            val unwrapped = runCatching {
                val el = json.parseToJsonElement(trimmed)
                if (el is JsonPrimitive && el.isString) el.content else trimmed
            }.getOrDefault(trimmed)
            return runCatching {
                val obj = json.parseToJsonElement(unwrapped).jsonObject
                BlobReadResult(
                    ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true,
                    mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: "",
                    size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                    base64 = obj["base64"]?.jsonPrimitive?.contentOrNull,
                    error = obj["error"]?.jsonPrimitive?.contentOrNull,
                )
            }.getOrElse { err ->
                BlobReadResult(ok = false, error = "invalid_payload:${err.message}")
            }
        }
    }
}
