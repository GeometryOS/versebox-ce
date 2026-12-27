// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArraySet
import io.a10vm.runtime.VmRegistry
import io.a10vm.runtime.VmService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/*
 * 同一窗口独占回调，多个窗口共用申请队列。只对确认时仍启用的用途发起申请，
 * 系统回调只结束等待，返回值不作为能力判断的依据。
 */
internal class PermissionDispatcher(private val owner: ComponentActivity) {
    private val decisions by lazy { owner.getSharedPreferences("host-permissions", Context.MODE_PRIVATE) }
    private var waiting: CompletableDeferred<Map<String, Boolean>>? = null
    private val runtime = owner.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        waiting?.complete(it)
    }
    private val settings = owner.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waiting?.complete(emptyMap())
    }

    suspend fun review(
        id: String, forBoot: Boolean = false, ignore: Map<Capability, HostGrant> = emptyMap(),
    ): Map<Capability, HostGrant> = withContext(Dispatchers.IO) {
        observations.withLock {
            val facts = Capability.entries.associateWith { key ->
                val permission = key.permission
                val fixed = permission != null && decisions.getBoolean(permission, false)
                val grant = HostGrant.read(owner, key, fixed)
                if (fixed && owner.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
                    decisions.edit().remove(permission).apply()
                grant
            }
            VmRegistry.get(owner).reviewPermissions(id, facts, ignore, forBoot)
        }
    }

    suspend fun request(id: String, selected: Set<Capability>) {
        val attempted = mutableSetOf<String>()
        while (true) {
            owner.lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
            val next = queue.withLock {
                val gaps = review(id)
                if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@withLock true
                val step = nextStep(selected, gaps, attempted) ?: return@withLock false
                attempted.add(step.key)
                // 页面离开时仍由原窗口收完回调，防止下一次请求误收上一次的结果
                val task = owner.lifecycleScope.async { launchStep(step) }
                try {
                    task.await()
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable) { task.join() }
                }
                true
            }
            if (!next) break
        }
        VmService.refreshPrivacy()
        revision.update { it + 1 }
    }

    private suspend fun launchStep(step: Step) {
        val completion = CompletableDeferred<Map<String, Boolean>>()
        waiting = completion
        try {
            when (step.route) {
                GrantRoute.GRANTED -> return
                GrantRoute.REQUEST -> runtime.launch(step.capability.request.toTypedArray())
                GrantRoute.LOCATION_SETTINGS -> settings.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                GrantRoute.APP_SETTINGS -> settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", owner.packageName, null)))
            }
            val result = completion.await()
            val permission = step.capability.permission ?: return
            if (result[permission] == false && !owner.shouldShowRequestPermissionRationale(permission))
                withContext(Dispatchers.IO) { decisions.edit().putBoolean(permission, true).apply() }
        } catch (failure: ActivityNotFoundException) {
            android.util.Log.w("VmPermissions", "Settings screen unavailable", failure)
        } catch (failure: SecurityException) {
            android.util.Log.w("VmPermissions", "Request refused", failure)
        } finally {
            waiting = null
        }
    }

    internal data class Step(val capability: Capability, val route: GrantRoute) {
        val key = if (route == GrantRoute.REQUEST) requireNotNull(capability.permission) else route.name
    }

    companion object {
        private val revision = MutableStateFlow(0L)
        val changes = revision.asStateFlow()
        private val queue = Mutex()
        private val observations = Mutex()

        private val subscribers = CopyOnWriteArraySet<() -> Unit>()
        private var hostWatcher: Closeable? = null

        // 运行服务、设置页和可见的返回目标共用同一份宿主监听。
        fun observeHost(context: Context, changed: () -> Unit): Closeable {
            val subscriber = { changed() }
            synchronized(subscribers) {
                if (hostWatcher == null) hostWatcher = watch(context.applicationContext)
                subscribers.add(subscriber)
            }
            return Closeable {
                synchronized(subscribers) {
                    if (subscribers.remove(subscriber) && subscribers.isEmpty()) {
                        hostWatcher?.close()
                        hostWatcher = null
                    }
                }
            }
        }

        private fun watch(app: Context): Closeable {
            fun changed() = subscribers.forEach { it() }
            val locations = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = changed()
            }
            ContextCompat.registerReceiver(app, locations, IntentFilter(LocationManager.MODE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            val ops = app.getSystemService(AppOpsManager::class.java)
            val listener = AppOpsManager.OnOpChangedListener { _, pkg ->
                if (pkg == null || pkg == app.packageName) changed()
            }
            Capability.entries.mapNotNull { it.operation }.distinct().forEach { op ->
                try {
                    ops?.startWatchingMode(op, app.packageName, listener)
                } catch (unsupported: IllegalArgumentException) {
                    android.util.Log.w("VmPermissions", "Unknown AppOp $op", unsupported)
                } catch (denied: SecurityException) {
                    android.util.Log.w("VmPermissions", "Cannot observe $op", denied)
                }
            }
            return Closeable {
                app.unregisterReceiver(locations)
                try {
                    ops?.stopWatchingMode(listener)
                } catch (denied: SecurityException) {
                    android.util.Log.w("VmPermissions", "Cannot remove AppOps listener", denied)
                }
            }
        }

        internal fun nextStep(
            selected: Set<Capability>, gaps: Map<Capability, HostGrant>, attempted: Set<String>,
        ): Step? = gaps.entries.asSequence()
            .filter { (key, grant) ->
                key in selected && !grant.allowed &&
                    (key.permission == null || key.permission !in attempted || grant.route == GrantRoute.LOCATION_SETTINGS)
            }
            .map { Step(it.key, it.value.route) }
            .filter { it.key !in attempted }
            .minByOrNull { it.route.ordinal }
    }
}
