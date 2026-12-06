package com.agenticdroid

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.agenticdroid.ui.onboarding.WelcomeScreen
import com.agenticdroid.ui.theme.YarenTheme

/** This unexported window contains only the public introduction, before account or pairing data. */
class WelcomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trackYarenWindow()
        enableEdgeToEdge()
        setContent {
            YarenTheme {
                WelcomeScreen {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(SEEN, true).apply()
                    finish()
                }
            }
        }
    }

    companion object {
        private const val PREFS = "welcome"
        private const val SEEN = "completed"
        internal fun seen(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SEEN, false)
    }
}
