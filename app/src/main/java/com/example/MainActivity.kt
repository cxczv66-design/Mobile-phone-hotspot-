package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.ui.RelayLinkScreen
import com.example.ui.RelayLinkViewModel
import com.example.ui.theme.RelayLinkTheme

class MainActivity : ComponentActivity() {

    private val viewModel: RelayLinkViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RelayLinkTheme {
                RelayLinkScreen(viewModel = viewModel)
            }
        }
    }
}
