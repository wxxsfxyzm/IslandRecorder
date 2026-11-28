package com.island.recorder.framework.privileged.provider

import android.app.AppOpsManager
import android.content.Context
import android.os.SystemProperties
import com.island.recorder.domain.settings.repository.AppSettingsRepository
import com.island.recorder.framework.privileged.Authorizer
import com.island.recorder.framework.privileged.DeviceCapability
import com.island.recorder.framework.privileged.RootMode
import com.island.recorder.framework.privileged.ShizukuMode
import com.island.recorder.framework.privileged.core.execution.dispatcher.runDirectPrivilegedOrNull
import com.island.recorder.framework.privileged.core.execution.runtime.PrivilegedOperations
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

class PrivilegedOperationProvider(
    private val context: Context,
    private val settingsRepository: AppSettingsRepository,
    private val capabilityProvider: DeviceCapabilityProvider,
    private val appScope: CoroutineScope
) {
    private companion object {
        private const val TAG = "PrivilegedOperation"
        private const val OPSTR_PROJECT_MEDIA = "android:project_media"
    }

    // HyperOS 4 has a separate per-app sharing monitor. Keep older systems on the legacy path.
    val usesPersistentScreenShareProtectionBypass: Boolean = try {
        SystemProperties.getInt("ro.mi.os.version.code", 0) == 4
    } catch (e: Exception) {
        Timber.tag(TAG).e(e, "Failed to read HyperOS version")
        false
    }

    fun readPersistentScreenShareProtectionBypass(): Boolean? {
        if (!usesPersistentScreenShareProtectionBypass) return null
        val authorizer = selectedAvailableAuthorizer() ?: return null
        val mode = runDirectPrivilegedOrNull(authorizer) {
            it.getMiuiMediaProjectionMode(context.packageName, context.applicationInfo.uid)
        } ?: return null
        return mode == AppOpsManager.MODE_IGNORED
    }

    fun setPersistentScreenShareProtectionBypass(bypassed: Boolean): Boolean {
        if (!usesPersistentScreenShareProtectionBypass) return false
        val authorizer = selectedAvailableAuthorizer() ?: return false
        return runDirectPrivilegedOrNull(authorizer) {
            it.setMiuiMediaProjectionMode(
                context.packageName,
                context.applicationInfo.uid,
                if (bypassed) AppOpsManager.MODE_IGNORED else AppOpsManager.MODE_ALLOWED
            )
        } ?: false
    }

    private fun selectedAvailableAuthorizer(): Authorizer? {
        val capability = capabilityProvider.current()
        return when (val selected = settingsRepository.currentPreferences.authorizer) {
            Authorizer.Shizuku -> selected.takeIf { capability.shizukuMode == ShizukuMode.Authorized }
            Authorizer.Root -> selected.takeIf { capability.rootMode != RootMode.None }
        }
    }

    private val _projectMediaAllowedFlow = MutableStateFlow(false)
    val projectMediaAllowedFlow: StateFlow<Boolean> = _projectMediaAllowedFlow.asStateFlow()

    init {
        refreshProjectMediaAllowed()
    }

    fun capability(): DeviceCapability = capabilityProvider.current()

    suspend fun refreshSelectedAuthorizerStatus(): Boolean =
        capabilityProvider.refreshAuthorizerStatus(settingsRepository.currentPreferences.authorizer)

    fun isPackageNetworkingEnabled(uid: Int): Boolean? {
        val authorizer = selectedAvailableAuthorizer() ?: return null
        return runDirectPrivilegedOrNull(authorizer) { it.isPackageNetworkingEnabled(uid) }
    }

    fun requestShizukuPermission(requestCode: Int) {
        capabilityProvider.requestShizukuPermission(requestCode)
    }

    fun setPackageNetworkingEnabled(uid: Int, enabled: Boolean): Boolean {
        val capability = capabilityProvider.current()
        val authorizer = when (settingsRepository.currentPreferences.authorizer) {
            Authorizer.Shizuku -> {
                Authorizer.Shizuku.takeIf {
                    capability.shizukuMode == ShizukuMode.Authorized
                }
            }

            Authorizer.Root -> {
                Authorizer.Root.takeIf { capability.rootMode != RootMode.None }
            }
        }
        authorizer ?: return false
        return runDirectPrivilegedOrNull(authorizer) {
            it.setPackageNetworkingEnabled(uid, enabled)
        } ?: false
    }

    fun setShowTouches(enabled: Boolean): Boolean =
        callPrivileged { it.setShowTouches(enabled) }

    fun isScreenShareProtectionEnabled(): Boolean =
        callPrivileged { it.isScreenShareProtectionEnabled() }

    fun setScreenShareProtectionEnabled(enabled: Boolean): Boolean =
        callPrivileged { it.setScreenShareProtectionEnabled(enabled) }

    fun setProjectMediaAllowed(
        packageName: String = context.packageName,
        uid: Int = context.applicationInfo.uid,
        allowed: Boolean
    ): Boolean =
        callPrivileged { it.setProjectMediaAllowed(packageName, uid, allowed) }

    fun isProjectMediaAllowed(
        packageName: String = context.packageName,
        uid: Int = context.applicationInfo.uid
    ): Boolean {
        return try {
            val appOpsManager = context.getSystemService(AppOpsManager::class.java)
            appOpsManager.checkOpNoThrow(
                OPSTR_PROJECT_MEDIA,
                uid,
                packageName
            ) == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to check PROJECT_MEDIA locally")
            false
        }
    }

    fun refreshProjectMediaAllowed(
        packageName: String = context.packageName,
        uid: Int = context.applicationInfo.uid
    ) {
        appScope.launch(Dispatchers.IO) {
            _projectMediaAllowedFlow.value = isProjectMediaAllowed(packageName, uid)
        }
    }

    fun setProjectMediaAllowedAsync(
        packageName: String = context.packageName,
        uid: Int = context.applicationInfo.uid,
        allowed: Boolean
    ) {
        appScope.launch(Dispatchers.IO) {
            val success = setProjectMediaAllowed(packageName, uid, allowed)
            if (success) {
                _projectMediaAllowedFlow.value = isProjectMediaAllowed(packageName, uid)
            }
        }
    }

    private fun activeAuthorizer(): Authorizer? {
        val capability = capabilityProvider.current()
        val preferred = settingsRepository.currentPreferences.authorizer

        if (preferred == Authorizer.Shizuku && capability.shizukuMode == ShizukuMode.Authorized) {
            return Authorizer.Shizuku
        }
        if (preferred == Authorizer.Root && capability.rootMode != RootMode.None) {
            return Authorizer.Root
        }
        if (capability.shizukuMode == ShizukuMode.Authorized) {
            return Authorizer.Shizuku
        }
        if (capability.rootMode != RootMode.None) {
            return Authorizer.Root
        }

        return null
    }

    private fun callPrivileged(
        block: (PrivilegedOperations) -> Boolean
    ): Boolean {
        val authorizer = activeAuthorizer()
        if (authorizer == null) {
            Timber.tag(TAG).w("Privileged action skipped because no authorizer is available")
            return false
        }
        Timber.tag(TAG).d("Running privileged action with authorizer=$authorizer")
        val result = runDirectPrivilegedOrNull(authorizer, action = block) ?: false
        Timber.tag(TAG).d("Privileged action completed with authorizer=$authorizer result=$result")
        return result
    }
}
