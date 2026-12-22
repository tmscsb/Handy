package app.handy

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.handy.ui.HandyUi

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as HandyApp
        setContent { HandyUi(app) }
    }

    override fun onResume() {
        super.onResume()
        (application as HandyApp).snoozedUntil.value = 0
    }
}
