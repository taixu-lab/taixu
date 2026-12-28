package top.wkbin.taixu.core.network

import okhttp3.Request

/** 仅向 TrustedRouter 标明来源应用；其他主机不附加，用户自定义的 X-Title 优先。 */
internal fun Request.withTrustedRouterAppTitle(): Request {
    if (url.host != "api.trustedrouter.com" || header("X-Title") != null) return this
    return newBuilder().header("X-Title", "TaiXu").build()
}
