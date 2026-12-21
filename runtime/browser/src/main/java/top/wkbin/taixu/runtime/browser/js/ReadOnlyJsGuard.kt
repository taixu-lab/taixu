package top.wkbin.taixu.runtime.browser.js

import top.wkbin.taixu.core.browser.SelectorPolicy

/**
 * 只读页面脚本的侧信道与外带防护。
 *
 * Adapted from wangzan101/Mika (Apache-2.0, commit fa9e538).
 * - [validateSelectorOrThrow]：Kotlin 侧复用 [SelectorPolicy.selectsByValue] 拦截按 `value` 属性探测与 `url(` 记号；
 * - [wrapReadOnlyScript]：在注入的 JS 沙箱包装层中：
 *   1. 屏蔽网络外带接口（`fetch`、`XMLHttpRequest`、`WebSocket`、`EventSource`、`navigator.sendBeacon`）；
 *   2. 注入 `window.__taixuSafeValue(el)`，对密码框及 `cc-*` 自动填充输入脱敏返回 `"***"`；
 *   3. 临时包装 `document.querySelector` / `querySelectorAll` 与 `Element.prototype.querySelector` / `querySelectorAll`，
 *      复用 [SelectorPolicy.JS] 拦截按 `value` 选择，并在 `finally` 中恢复原函数以免污染页面。
 */
object ReadOnlyJsGuard {
    /** 若 [selector] 试图按 `value` 属性匹配或包含 `url(`，抛出 [SecurityException]。 */
    fun validateSelectorOrThrow(selector: String) {
        if (SelectorPolicy.selectsByValue(selector)) {
            throw SecurityException(
                "Blocked CSS selector (value attribute or url() is disallowed in read-only scripts): $selector",
            )
        }
    }

    /** 将只读脚本 [userScript] 包进侧信道防护与网络外带屏蔽 IIFE 中。 */
    fun wrapReadOnlyScript(userScript: String): String = buildString {
        append("(function(fetch, XMLHttpRequest, WebSocket, EventSource){\n")
        append("  'use strict';\n")
        append(SelectorPolicy.JS)
        append('\n')
        append(SAFE_VALUE_HELPER)
        append('\n')
        append("  const _taixuBlocked = () => { throw new Error('Network API is blocked in read-only script'); };\n")
        append("  const _taixuCheckSel = (sel) => {\n")
        append("    const s = String(sel);\n")
        append("    if (selectsByValue(s)) throw new Error('Blocked selector in read-only script: ' + s);\n")
        append("    return s;\n")
        append("  };\n")
        append("  const _taixuOrigDocQS = document.querySelector;\n")
        append("  const _taixuOrigDocQSA = document.querySelectorAll;\n")
        append("  const _taixuOrigElQS = Element.prototype.querySelector;\n")
        append("  const _taixuOrigElQSA = Element.prototype.querySelectorAll;\n")
        append("  const _taixuNav = (typeof navigator !== 'undefined') ? navigator : null;\n")
        append("  const _taixuHasOwnBeacon = _taixuNav ? Object.prototype.hasOwnProperty.call(_taixuNav, 'sendBeacon') : false;\n")
        append("  const _taixuOrigBeacon = _taixuNav ? _taixuNav.sendBeacon : undefined;\n")
        append("  const _taixuRestore = () => {\n")
        append("    document.querySelector = _taixuOrigDocQS;\n")
        append("    document.querySelectorAll = _taixuOrigDocQSA;\n")
        append("    Element.prototype.querySelector = _taixuOrigElQS;\n")
        append("    Element.prototype.querySelectorAll = _taixuOrigElQSA;\n")
        append("    if (_taixuNav) {\n")
        append("      try {\n")
        append("        if (_taixuHasOwnBeacon) _taixuNav.sendBeacon = _taixuOrigBeacon;\n")
        append("        else delete _taixuNav.sendBeacon;\n")
        append("      } catch (_) {}\n")
        append("    }\n")
        append("  };\n")
        append("  document.querySelector = function(sel) { return _taixuOrigDocQS.call(this, _taixuCheckSel(sel)); };\n")
        append("  document.querySelectorAll = function(sel) { return _taixuOrigDocQSA.call(this, _taixuCheckSel(sel)); };\n")
        append("  Element.prototype.querySelector = function(sel) { return _taixuOrigElQS.call(this, _taixuCheckSel(sel)); };\n")
        append("  Element.prototype.querySelectorAll = function(sel) { return _taixuOrigElQSA.call(this, _taixuCheckSel(sel)); };\n")
        append("  if (_taixuNav) { try { _taixuNav.sendBeacon = _taixuBlocked; } catch (_) {} }\n")
        append("  try {\n")
        append("    return (function(fetch, XMLHttpRequest, WebSocket, EventSource){\n")
        append(userScript)
        append("\n    })(_taixuBlocked, _taixuBlocked, _taixuBlocked, _taixuBlocked);\n")
        append("  } finally {\n")
        append("    _taixuRestore();\n")
        append("  }\n")
        append("})(undefined, undefined, undefined, undefined);")
    }

    /** `window.__taixuSafeValue(el)` 辅助函数：密码框与 `cc-*` 自动填充输入统一返回 `"***"`。 */
    internal const val SAFE_VALUE_HELPER: String = """
  const __taixuIsSensitiveInput = (el) => {
    if (!el) return false;
    const type = String(el.type || '').toLowerCase();
    if (type === 'password') return true;
    const ac = String(el.autocomplete || (el.getAttribute && el.getAttribute('autocomplete')) || '').toLowerCase();
    if (!ac) return false;
    return ac.split(/\s+/).some((tok) => tok.startsWith('cc-'));
  };
  const __taixuSafeValue = (el) => {
    if (!el) return '';
    if (__taixuIsSensitiveInput(el)) return '***';
    return el.value == null ? '' : String(el.value);
  };
  if (typeof window !== 'undefined') window.__taixuSafeValue = __taixuSafeValue;
"""
}
