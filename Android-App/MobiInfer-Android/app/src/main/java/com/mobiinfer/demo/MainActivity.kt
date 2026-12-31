package com.mobiinfer.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.viewModels

class MainActivity : ComponentActivity() {
    private val editor by viewModels<EditorState>()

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
