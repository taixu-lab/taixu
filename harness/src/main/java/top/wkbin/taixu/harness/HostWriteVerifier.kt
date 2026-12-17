package top.wkbin.taixu.harness

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import top.wkbin.taixu.core.common.shell.ShellQuote
import top.wkbin.taixu.runtime.bridge.StateVerification
import top.wkbin.taixu.runtime.privilege.PrivilegeManager

/**
 * Harness 侧宿主状态写入的「写前读 + 写后回读」校验器：
 * 覆盖 `settings_put` 与 `package_disable/package_enable/app_freeze/app_unfreeze`，
 * 未能回读确认时返回 `STATE_CHANGE_UNCONFIRMED`，防止 ROM/系统权限静默吞掉写操作。
 */
internal object HostWriteVerifier {
    private val VERIFIED_PACKAGE_ACTIONS = setOf(
        "package_disable",
        "package_enable",
        "app_freeze",
        "app_unfreeze",
    )

    fun isVerifiedAction(action: String): Boolean =
        action == "settings_put" || action in VERIFIED_PACKAGE_ACTIONS

    suspend fun readBefore(
        action: String,
        args: JsonObject,
        manager: PrivilegeManager,
    ): String? {
        if (!isVerifiedAction(action)) return null
        val info = manager.getPrivilegeInfo()
        if (!info.modeActive) return null
        return when (action) {
            "settings_put" -> readSetting(args, manager)
            in VERIFIED_PACKAGE_ACTIONS -> readPackageEnabledState(args, manager)
            else -> null
        }
    }

    suspend fun verifyAfter(
        action: String,
        args: JsonObject,
        manager: PrivilegeManager,
        before: String?,
        rawOutput: String,
    ): Pair<Boolean, String> {
        if (!isVerifiedAction(action)) return true to rawOutput
        val info = manager.getPrivilegeInfo()
        if (!info.modeActive) return true to rawOutput
        val report = when (action) {
            "settings_put" -> {
                val ns = args["namespace"]?.jsonPrimitive?.content?.trim()?.lowercase().orEmpty()
                val key = args["key"]?.jsonPrimitive?.content?.trim().orEmpty()
                val expected = JsonArgs.requireString(args, "value")
                StateVerification.pollReadback(
                    target = "settings.$ns.$key",
                    before = before,
                    expected = expected,
                ) { readSetting(args, manager) }
            }
            in VERIFIED_PACKAGE_ACTIONS -> {
                val pkg = args["package"]?.jsonPrimitive?.content?.trim().orEmpty()
                val expected = if (action == "package_disable" || action == "app_freeze") "disabled" else "enabled"
                StateVerification.pollReadback(
                    target = "package.$pkg.state",
                    before = before,
                    expected = expected,
                ) { readPackageEnabledState(args, manager) }
            }
            else -> return true to rawOutput
        }
        val combined = buildString {
            appendLine(report.formatForAgent())
            if (rawOutput.isNotBlank()) append(rawOutput.trim())
        }.trim()
        return report.verified to combined
    }

    private suspend fun readSetting(args: JsonObject, manager: PrivilegeManager): String? {
        val ns = args["namespace"]?.jsonPrimitive?.content?.trim()?.lowercase().orEmpty()
        val key = args["key"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (ns.isEmpty() || key.isEmpty()) return null
        val res = manager.executeShellCommand("/system/bin/settings get $ns ${ShellQuote.of(key)}")
        return if (res.success) res.stdout else null
    }

    private suspend fun readPackageEnabledState(args: JsonObject, manager: PrivilegeManager): String? {
        val pkg = args["package"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val user = JsonArgs.optionalLong(args, "user", 0L, 0L, 999L)
        val res = manager.executeShellCommand("/system/bin/pm list packages -d --user $user ${ShellQuote.of(pkg)}")
        if (!res.success) return null
        return if (res.stdout.lineSequence().any { it.trim() == "package:$pkg" }) "disabled" else "enabled"
    }
}
