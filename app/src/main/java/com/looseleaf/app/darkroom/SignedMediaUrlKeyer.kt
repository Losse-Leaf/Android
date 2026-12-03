package com.looseleaf.app.darkroom

import coil.key.Keyer
import coil.request.Options
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 签名 URL 缓存键归一化器 (SignedMediaUrlKeyer)
 *
 * 后端对 R2/HMAC `/media` 资源按 15-30 分钟有效期重新签发临时查询参数（如 `sig`/`exp`/`token`/`X-Amz-*`）。
 * 去掉易逝签名参数后保留 path 与非鉴权参数（如 `key`/`w`/`h`），保证 URL 刷新后仍命中内存/磁盘缓存并支持离线看图。
 */
class SignedMediaUrlKeyer : Keyer<String> {

    override fun key(data: String, options: Options): String? = normalizeMediaCacheKey(data)

    companion object {
        private val TRANSIENT_EXACT_NAMES = setOf(
            "sig",
            "sign",
            "signature",
            "exp",
            "expires",
            "expire",
            "token",
            "auth"
        )

        internal fun isTransientAuthParam(rawName: String): Boolean {
            val lower = rawName.trim().lowercase()
            return lower in TRANSIENT_EXACT_NAMES || lower.startsWith("x-amz-")
        }

        internal fun normalizeMediaCacheKey(data: String): String? {
            if (!data.startsWith("http://", ignoreCase = true) && !data.startsWith("https://", ignoreCase = true)) {
                return null
            }
            val parsed = data.toHttpUrlOrNull() ?: return null
            val keptParams = mutableListOf<Pair<String, String?>>()
            var strippedAny = false
            for (i in 0 until parsed.querySize) {
                val name = parsed.queryParameterName(i)
                if (isTransientAuthParam(name)) {
                    strippedAny = true
                } else {
                    keptParams += name to parsed.queryParameterValue(i)
                }
            }
            if (!strippedAny) return data

            val cleanBuilder = parsed.newBuilder().query(null)
            keptParams
                .sortedWith(compareBy({ it.first }, { it.second.orEmpty() }))
                .forEach { (k, v) -> cleanBuilder.addQueryParameter(k, v) }
            return cleanBuilder.build().toString()
        }
    }
}
