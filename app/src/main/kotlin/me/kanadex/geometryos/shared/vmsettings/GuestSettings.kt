// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.shared.vmsettings

import io.a10vm.runtime.VmDevice
import android.content.Context
import io.a10vm.runtime.NativeGraphicsSession
import io.a10vm.ui.verse.VmRuntime
import me.kanadex.geometryos.network.AdbSession
import me.kanadex.geometryos.network.NetworkAdb
import me.kanadex.geometryos.recovery.RecoveryImages
import org.json.JSONObject
import me.kanadex.geometryos.display.HostDisplay
import me.kanadex.geometryos.display.VmDisplayMode
import me.kanadex.geometryos.display.VmDisplayTexts

/*
 * 统一定义客体设置的存储标识、值域和展示。全局和实例共用具体值的校验。
 * 宿主几何由调用方提供，每次解析按当前几何生成摘要。
 */
internal data class GuestSettingOption(val token: String, val title: String, val summary: String = "")

internal data class GuestSettingInput(val label: String, val encode: (String) -> String?)

/** 设置所属的分类。分类先注册再引用，全局页按它分组，页面不自己拼标题。 */
internal data class GuestSettingCategory(val key: String, val title: String, val order: Int)

internal class GuestSetting(
    val key: String,
    val title: String,
    val category: GuestSettingCategory,
    val introduction: String? = null,
    val defaultToken: String,
    val canFollowGlobal: Boolean = true,
    val policy: VmSettingPolicy = VmSettingPolicy(),
    val customInput: GuestSettingInput? = null,
    private val accepts: (String) -> Boolean,
    private val choices: (HostDisplay) -> List<GuestSettingOption>,
    private val describe: (String, HostDisplay) -> String,
) {
    init {
        require(isConcrete(defaultToken))
        require(key.isNotBlank() && title.isNotBlank())
    }

    val preferenceKey get() = GuestSettings.PREFERENCE_PREFIX + key
    val requiresRestart get() = policy.effect == SettingEffect.Restart

    fun isConcrete(token: String): Boolean = token != GuestSettings.FOLLOW && accepts(token)

    fun isSelection(token: String): Boolean = isConcrete(token) || canFollowGlobal && token == GuestSettings.FOLLOW

    fun globalToken(raw: String?): String = raw?.takeIf(::isConcrete) ?: defaultToken

    fun selectedToken(raw: String?): String = raw?.takeIf(::isSelection) ?: defaultToken

    fun resolve(raw: String?, defaults: Map<String, String>): String =
        if (canFollowGlobal && raw == GuestSettings.FOLLOW) globalToken(defaults[key]) else globalToken(raw)

    fun summary(token: String, host: HostDisplay): String = describe(globalToken(token), host)

    fun customToken(input: String): String? = customInput?.encode?.invoke(input)?.takeIf(::isConcrete)

    fun options(host: HostDisplay, defaults: Map<String, String>, isInstance: Boolean): List<GuestSettingOption> {
        val concrete = choices(host)
        if (!isInstance || !canFollowGlobal) return concrete
        return concrete + GuestSettingOption(
            GuestSettings.FOLLOW,
            GuestSettings.FOLLOW_TITLE,
            summary(globalToken(defaults[key]), host),
        )
    }
}

internal class GuestDisplayPowerPolicy {
    private var applied: Boolean? = null

    fun update(isWindowInteractive: Boolean, allowBackgroundScreenOff: Boolean, send: (Boolean) -> Unit) {
        val desired = isWindowInteractive || !allowBackgroundScreenOff
        if (desired == applied) return
        send(desired)
        applied = desired
    }
}

internal object GuestSettingCategories {
    val DISPLAY = GuestSettingCategory("display", VmDisplayTexts.GROUP, 10)
    val RUN = GuestSettingCategory("run", "运行", 20)
    val NETWORK = GuestSettingCategory("network", "网络", 40)
    val PRIVACY = GuestSettingCategory("privacy", "权限与隐私", 50)
    val all = listOf(DISPLAY, RUN, NETWORK, PRIVACY).sortedBy { it.order }.also { categories ->
        require(categories.distinctBy { it.key }.size == categories.size)
    }

    fun find(key: String): GuestSettingCategory? = all.firstOrNull { it.key == key }
}

internal object GuestSettings {
    const val FOLLOW = "follow-default"
    const val PREFERENCE_PREFIX = "vm.default."
    const val GLOBAL_TITLE = "全局默认设置"
    const val GLOBAL_ENTRY_SUMMARY = "配置虚拟机实例的默认设置"
    const val GLOBAL_INTRODUCTION = "新建虚拟机自动使用这里的默认设置，省去逐台调整。修改默认值后，选择跟随全局默认设置的实例会同步更新。"
    const val FOLLOW_TITLE = "跟随全局默认设置"
    private const val SCREEN_OFF_ENABLED = "enabled"
    private const val SCREEN_OFF_DISABLED = "disabled"

    private val displayModes = VmDisplayMode.ordered.associateBy { it.token }
    val resolution = GuestSetting(
        key = "resolution",
        title = VmDisplayTexts.TITLE,
        category = GuestSettingCategories.DISPLAY,
        defaultToken = VmDisplayMode.Default.token,
        policy = VmSettingPolicy(effect = SettingEffect.Restart),
        accepts = displayModes::containsKey,
        choices = { host -> VmDisplayMode.ordered.map { GuestSettingOption(it.token, it.title(host), it.summary(host)) } },
        describe = { token, host -> VmDisplayMode.parse(token).resolve(host).summary },
    )

    private val screenOffOptions = listOf(
        GuestSettingOption(SCREEN_OFF_ENABLED, "开启此功能"),
        GuestSettingOption(SCREEN_OFF_DISABLED, "关闭此功能"),
    )
    val backgroundScreenOff = GuestSetting(
        key = "backgroundScreenOff",
        title = "后台熄屏虚拟机",
        category = GuestSettingCategories.DISPLAY,
        introduction = "开启后，虚拟机切到后台时会自动熄屏，减少资源占用。关闭后，虚拟机在后台保持亮屏，可能增加耗电。",
        defaultToken = SCREEN_OFF_ENABLED,
        accepts = { token -> screenOffOptions.any { it.token == token } },
        choices = { screenOffOptions },
        describe = { token, _ -> screenOffOptions.first { it.token == token }.title },
    )

    val recovery = GuestSetting(
        key = "recovery",
        policy = VmSettingPolicy(effect = SettingEffect.NextBoot),
        title = "Recovery",
        category = GuestSettingCategories.RUN,
        introduction = "选择下次进入恢复模式时使用的镜像。关机后，从虚拟机管理页右上角启动 Recovery。清除和文件操作会直接修改这台虚拟机的数据，请先备份。",
        defaultToken = RecoveryImages.FIRST,
        accepts = RecoveryImages::accepts,
        choices = { listOf(GuestSettingOption(RecoveryImages.FIRST, RecoveryImages.title(RecoveryImages.FIRST))) },
        describe = { token, _ -> RecoveryImages.title(token) },
    )

    val all = listOf(resolution, backgroundScreenOff, recovery).also { settings ->
        require(settings.distinctBy { it.key }.size == settings.size)
    }
    val global = all.filter { it.canFollowGlobal }

    /** 全局页的唯一分组来源：按分类注册顺序输出，空分类不出现。 */
    val globalByCategory: List<Pair<GuestSettingCategory, List<GuestSetting>>> =
        GuestSettingCategories.all.mapNotNull { category ->
            global.filter { it.category == category }.takeIf { it.isNotEmpty() }?.let { category to it }
        }.also { groups ->
            require(groups.flatMap { it.second }.size == global.size)
        }

    private val byKey = all.associateBy { it.key }
    private val byPreferenceKey = global.associateBy { it.preferenceKey }

    fun find(key: String): GuestSetting? = byKey[key]
    fun findPreference(key: String): GuestSetting? = byPreferenceKey[key]

    fun initialSelection(setting: GuestSetting): String = if (setting.canFollowGlobal) FOLLOW else setting.defaultToken

    fun selection(device: VmDevice, setting: GuestSetting): String? =
        if (setting === resolution) device.displayMode else device.guestSettings[setting.key]
            ?: FOLLOW.takeIf { setting === recovery }

    /** 已落库的单台实例设置回填到内存列表：只替换这一条，其余元素保持原实例。 */
    fun patchDevice(devices: List<VmDevice>, updated: VmDevice): List<VmDevice> {
        val index = devices.indexOfFirst { it.id == updated.id }
        if (index < 0 || devices[index] == updated) return devices
        return devices.toMutableList().also { it[index] = updated }
    }

    fun encodeInstanceSettings(settings: Map<String, String>): String = JSONObject(settings).toString()

    fun decodeInstanceSettings(raw: String): Map<String, String> = JSONObject(raw).let { json ->
        json.keys().asSequence().associateWith { json.getString(it) }
    }

    fun shouldScreenOff(raw: String?, defaults: Map<String, String>): Boolean =
        backgroundScreenOff.resolve(raw, defaults) == SCREEN_OFF_ENABLED
}

internal enum class SettingEffect { Live, NextBoot, Restart }
internal enum class SettingAccess { Always, Running, Stopped }

internal data class VmSettingPolicy(
    val access: SettingAccess = SettingAccess.Always,
    val effect: SettingEffect = SettingEffect.Live,
) {
    fun available(runtime: VmRuntime): Boolean = when (access) {
        SettingAccess.Always -> true
        SettingAccess.Running -> runtime.running && !runtime.recovery && !runtime.busy && !runtime.stopping
        SettingAccess.Stopped -> !runtime.busy && !runtime.stopping &&
            (runtime.state == "IDLE" || runtime.state == "ERROR")
    }
}

/*
 * 单选设置与独立操作共享可用性规则。运行时只在会话就绪后接收实时项，
 * 重启项由下一次建会话读取，关机与崩溃都走同一释放入口。
 */
internal object VmSettingDispatcher {
    val transfer = VmSettingPolicy(SettingAccess.Running)
    val backup = VmSettingPolicy(SettingAccess.Stopped)
    val networkAdb = VmSettingPolicy()
    val privacy = VmSettingPolicy()
    val identity = VmSettingPolicy(effect = SettingEffect.Restart)
    const val ADB_TITLE = "网络 ADB"
    val policies = (GuestSettings.all.map { it.key to it.policy } + listOf(
        "transfer" to transfer, "backup" to backup, "networkAdb" to networkAdb,
        "privacy" to privacy, "identity" to identity,
    )).also { entries -> require(entries.distinctBy { it.first }.size == entries.size) }.toMap()

    private class LiveBinding(
        val key: String,
        val start: ((Context, NativeGraphicsSession) -> Unit)? = null,
        val stop: ((Context, NativeGraphicsSession) -> Unit)? = null,
        val update: ((NativeGraphicsSession, VmDevice, Map<String, String>) -> Unit)? = null,
    )

    private val bindings = listOf(
        LiveBinding(key = "privacy", update = { session, device, _ -> session.updatePrivacy(device.privacy) }),
        LiveBinding(
            key = "networkAdb",
            start = { context, session ->
                NetworkAdb.get(context).slot(session.device.id).attach(AdbSession(
                    session, session.device, session.rom, session.isRecovery,
                    { !session.isClosed && session.alive }, session::startNetworkAdbd,
                ))
            },
            stop = { context, session -> NetworkAdb.get(context).detach(session.device.id, session) },
        ),
        LiveBinding(
            key = GuestSettings.backgroundScreenOff.key,
            update = { session, device, defaults ->
                val raw = GuestSettings.selection(device, GuestSettings.backgroundScreenOff)
                session.updateDisplayPower(GuestSettings.shouldScreenOff(raw, defaults))
            },
        ),
    ).also { handlers ->
        require(handlers.distinctBy { it.key }.size == handlers.size)
        require(handlers.all { policies.getValue(it.key).effect == SettingEffect.Live })
    }

    private inline fun dispatch(session: NativeGraphicsSession, action: (LiveBinding) -> Unit) {
        for (binding in bindings) {
            try {
                action(binding)
            } catch (failure: Exception) {
                android.util.Log.e("VmSettings", "${session.device.id} ${binding.key}", failure)
            }
        }
    }

    fun started(context: Context, session: NativeGraphicsSession) =
        dispatch(session) { it.start?.invoke(context, session) }

    fun closing(context: Context, session: NativeGraphicsSession) =
        dispatch(session) { it.stop?.invoke(context, session) }

    fun reconcile(session: NativeGraphicsSession, device: VmDevice, defaults: Map<String, String>) {
        if (!session.isRecovery && !session.isClosed) dispatch(session) {
            it.update?.invoke(session, device, defaults)
        }
    }
}
