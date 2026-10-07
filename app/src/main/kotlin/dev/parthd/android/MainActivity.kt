package dev.parthd.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.ui.theme.FactoryTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            FactoryTheme {
                HomeScreen()
            }
        }
    }
}
