package com.wangzan101.mika.cap.phone

import android.content.Context
import com.wangzan101.mika.cap.phone.setup.BuiltinShellManager
import com.wangzan101.mika.cap.phone.setup.BuiltinShellRecovery
import com.wangzan101.mika.cap.phone.shell.BuiltinShellConnection
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.phone.shell.SharedShell
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.settings.RecoverySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

/** Pangdu host of Mika's phone services. No dependency on MikaApp or Mika UI. */
class PhoneServices private constructor(context: Context) {
    private val app = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val quit = MutableStateFlow(false)
    @Volatile var eventAccess: AppAccessPolicy = AppAccessPolicy { AppAccessState(available = false) }
    val hub = HelperHub(app)
    val recoverySettings by lazy { RecoverySettings(RecoverySettings.prefs(app)) }
    val shellManager = BuiltinShellManager(app, hub) { recoverySettings.consent.value }
    val shellControl get() = shellManager.engine
    val recovery by lazy { BuiltinShellRecovery(app, shellManager.commandRunner, recoverySettings, shellControl) }
    val sharedShell = SharedShell { BuiltinShellConnection(hub) { shellManager.need() } }
    companion object {
        @Volatile private var instance: PhoneServices? = null
        fun of(context: Context): PhoneServices = instance ?: synchronized(this) {
            instance ?: PhoneServices(context).also { instance = it }
        }
    }
}
