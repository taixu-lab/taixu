package top.wkbin.taixu.runtime.browser.js

import kotlinx.serialization.json.JsonPrimitive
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

    /**
     * 将只读脚本 [userScript] 序列化为 JSON 字符串后经 `new Function(...)` 执行，
     * 防止闭合 IIFE 逃逸及访问外层闭包中的恢复函数/原始引用，同时在全局与原型链
     * 层临时封堵网络外带 API 并在 `finally` 中恢复。
     */
    fun wrapReadOnlyScript(userScript: String): String {
        val escapedSource = JsonPrimitive(userScript).toString()
        return buildString {
            append("(function(){\n")
            append("  'use strict';\n")
            append("  const _call = Function.prototype.call;\n")
            append("  const _regTest = RegExp.prototype.test;\n")
            append("  const _defineProp = Object.defineProperty;\n")
            append("  const _getOwnDesc = Object.getOwnPropertyDescriptor;\n")
            append(SelectorPolicy.JS)
            append('\n')
            append(SAFE_VALUE_HELPER)
            append('\n')
            append("  const _blocked = () => { throw new Error('Network API is blocked in read-only script'); };\n")
            append("  const _checkSel = (sel) => {\n")
            append("    const s = String(sel);\n")
            append("    if (selectsByValue(s)) throw new Error('Blocked selector in read-only script: ' + s);\n")
            append("    return s;\n")
            append("  };\n")
            append("  const _g = (typeof globalThis !== 'undefined') ? globalThis : window;\n")
            append("  const _saved = [];\n")
            append("  const _patch = (obj, key, replacement) => {\n")
            append("    if (!obj) return;\n")
            append("    const desc = _getOwnDesc(obj, key);\n")
            append("    _saved.push([obj, key, desc]);\n")
            append("    try { _defineProp(obj, key, { value: replacement, writable: true, configurable: true, enumerable: desc ? desc.enumerable : false }); } catch (_) {\n")
            append("      try { obj[key] = replacement; } catch (__) {}\n")
            append("    }\n")
            append("  };\n")
            append("  const _restore = () => {\n")
            append("    for (let i = _saved.length - 1; i >= 0; i--) {\n")
            append("      const [obj, key, desc] = _saved[i];\n")
            append("      try {\n")
            append("        if (desc) _defineProp(obj, key, desc);\n")
            append("        else delete obj[key];\n")
            append("      } catch (_) {}\n")
            append("    }\n")
            append("  };\n")
            append("  const _docProto = (typeof Document !== 'undefined' && Document.prototype) ? Document.prototype : null;\n")
            append("  const _elProto = (typeof Element !== 'undefined' && Element.prototype) ? Element.prototype : null;\n")
            append("  const _navProto = (typeof Navigator !== 'undefined' && Navigator.prototype) ? Navigator.prototype : null;\n")
            append("  const _origDocQS = (_docProto && _docProto.querySelector) || document.querySelector;\n")
            append("  const _origDocQSA = (_docProto && _docProto.querySelectorAll) || document.querySelectorAll;\n")
            append("  const _origElQS = _elProto ? _elProto.querySelector : null;\n")
            append("  const _origElQSA = _elProto ? _elProto.querySelectorAll : null;\n")
            append("  _patch(_g, 'fetch', _blocked);\n")
            append("  _patch(_g, 'XMLHttpRequest', _blocked);\n")
            append("  _patch(_g, 'WebSocket', _blocked);\n")
            append("  _patch(_g, 'EventSource', _blocked);\n")
            append("  if (_navProto) _patch(_navProto, 'sendBeacon', _blocked);\n")
            append("  if (typeof navigator !== 'undefined') _patch(navigator, 'sendBeacon', _blocked);\n")
            append("  if (_docProto) {\n")
            append("    _patch(_docProto, 'querySelector', function(sel) { return _call.call(_origDocQS, this, _checkSel(sel)); });\n")
            append("    _patch(_docProto, 'querySelectorAll', function(sel) { return _call.call(_origDocQSA, this, _checkSel(sel)); });\n")
            append("  }\n")
            append("  _patch(document, 'querySelector', function(sel) { return _call.call(_origDocQS, this, _checkSel(sel)); });\n")
            append("  _patch(document, 'querySelectorAll', function(sel) { return _call.call(_origDocQSA, this, _checkSel(sel)); });\n")
            append("  if (_elProto && _origElQS) _patch(_elProto, 'querySelector', function(sel) { return _call.call(_origElQS, this, _checkSel(sel)); });\n")
            append("  if (_elProto && _origElQSA) _patch(_elProto, 'querySelectorAll', function(sel) { return _call.call(_origElQSA, this, _checkSel(sel)); });\n")
            append("  const _origRegTest = _regTest;\n")
            append("  try {\n")
            append("    if (RegExp.prototype.test !== _origRegTest) _patch(RegExp.prototype, 'test', _origRegTest);\n")
            append("    const _fn = new Function(").append(escapedSource).append(");\n")
            append("    return _fn();\n")
            append("  } finally {\n")
            append("    _restore();\n")
            append("  }\n")
            append("})();")
        }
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
