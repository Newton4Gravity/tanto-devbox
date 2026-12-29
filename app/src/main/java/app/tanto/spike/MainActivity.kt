package app.tanto.spike

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Slice 0/1 throwaway UI: proves scaffold, signing, install-over.
// Supervisor/state land production-grade in Slice 2.
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SpikeScreen() }
    }
}

@Composable
fun SpikeScreen() {
    Column(
        Modifier.fillMaxSize().background(Color(0xFF0A0C0A)).padding(24.dp)
    ) {
        Text("TANTO SPIKE", color = Color(0xFFE8F0E8), fontSize = 28.sp)
        Text("status: scaffold ok", color = Color(0xFF9DB09D), fontSize = 16.sp)
        Text("package: app.tanto.spike", color = Color(0xFF9DB09D), fontSize = 14.sp)
    }
}
