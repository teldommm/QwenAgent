package com.mobiinfer.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.viewModels

class MainActivity : ComponentActivity() {
    private val editor by viewModels<EditorState>()

    private var resumed = false
    private var top = android.os.Build.VERSION.SDK_INT < 29

    private fun updateMode() {
        (application as LocalAgent).models.visibility(resumed, isInMultiWindowMode || !top)
    }
    override fun onResume() {
        super.onResume()
        resumed = true
        updateMode()
    }
    override fun onPause() {
        resumed = false
        updateMode()
        super.onPause()
    }
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        top = isTopResumedActivity
        updateMode()
    }
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updateMode()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as LocalAgent
        setContent {
            AgentTheme { appearance ->
                LocalApp(app.models, app.agent, editor, appearance)
            }
        }
    }
}
