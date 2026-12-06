package com.agenticdroid

import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agenticdroid.ui.YarenHomeScreen
import com.agenticdroid.ui.theme.YarenTheme
import java.text.Collator

/** The HOME surface stays usable without an account or network. Only the assistant panel owns dictation. */
class YarenHomeActivity : ComponentActivity() {
    private val roles by lazy { getSystemService(RoleManager::class.java) }
    private val launcher by lazy { getSystemService(LauncherApps::class.java) }
    private var defaultHome by mutableStateOf(false)
    private var homePress by mutableIntStateOf(0)
    private var inventoryRevision by mutableIntStateOf(0)
    private var notice by mutableStateOf<String?>(null)
    private val chooseRole = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        defaultHome = roles.isRoleHeld(RoleManager.ROLE_HOME)
    }

    private val changes = object : LauncherApps.Callback() {
        override fun onPackageAdded(name: String, user: UserHandle) = changed(user)
        override fun onPackageRemoved(name: String, user: UserHandle) = changed(user)
        override fun onPackageChanged(name: String, user: UserHandle) = changed(user)
        override fun onPackagesAvailable(names: Array<out String>, user: UserHandle, replacing: Boolean) = changed(user)
        override fun onPackagesUnavailable(names: Array<out String>, user: UserHandle, replacing: Boolean) = changed(user)
        private fun changed(user: UserHandle) {
            if (user == Process.myUserHandle()) inventoryRevision++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            YarenTheme(assistantSurface = true) {
                YarenHomeScreen(
                    defaultHome = defaultHome, homePress = homePress, inventoryRevision = inventoryRevision,
                    notice = notice, loadApps = ::launchableApps, openApp = ::openApp,
                    talk = { openPanel(AssistantEntry.VOICE_BUTTON) },
                    write = { openPanel(AssistantEntry.KEYBOARD) },
                    openYaren = { launch(Intent(this, MainActivity::class.java)) },
                    openSettings = { launch(Intent(Settings.ACTION_SETTINGS)) },
                    changeHome = ::chooseHome,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        launcher.registerCallback(changes)
    }

    override fun onResume() {
        super.onResume()
        defaultHome = roles.isRoleHeld(RoleManager.ROLE_HOME)
        inventoryRevision++
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notice = null
        homePress++
    }

    override fun onStop() {
        launcher.unregisterCallback(changes)
        super.onStop()
    }

    private fun chooseHome() {
        notice = null
        if (!roles.isRoleAvailable(RoleManager.ROLE_HOME) || roles.isRoleHeld(RoleManager.ROLE_HOME)) {
            launch(Intent(Settings.ACTION_HOME_SETTINGS))
        } else {
            try {
                chooseRole.launch(roles.createRequestRoleIntent(RoleManager.ROLE_HOME))
            } catch (_: ActivityNotFoundException) {
                launch(Intent(Settings.ACTION_HOME_SETTINGS))
            }
        }
    }

    private fun openPanel(entry: AssistantEntry) {
        notice = null
        startActivity(AssistantActivity.commandIntent(this, entry))
    }

    private fun launch(intent: Intent) {
        notice = null
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            notice = "Bu ekran cihazda açılamıyor."
        }
    }

    private fun launchableApps(): List<HomeApp> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val byLabel = Collator.getInstance(resources.configuration.locales[0])
        return packageManager.queryIntentActivities(query, PackageManager.ResolveInfoFlags.of(0))
            .map { result ->
                val info = result.activityInfo
                HomeApp(ComponentName(info.packageName, info.name), result.loadLabel(packageManager).toString())
            }
            .distinctBy { it.component }
            .sortedWith(compareBy<HomeApp, String>(byLabel) { it.label }.thenBy { it.component.flattenToString() })
    }

    private fun openApp(app: HomeApp) {
        notice = null
        try {
            launcher.startMainActivity(app.component, Process.myUserHandle(), null, null)
            return
        } catch (_: ActivityNotFoundException) {
            // The activity may have disappeared since the drawer opened.
        } catch (_: SecurityException) {
            // Android may suspend an app or restrict its entry point while the drawer is open.
        }
        notice = "Uygulama şu anda açılamıyor."
        inventoryRevision++
    }
}

internal data class HomeApp(val component: ComponentName, val label: String)
