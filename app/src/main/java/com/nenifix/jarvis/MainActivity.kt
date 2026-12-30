package com.nenifix.jarvis

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Blue = Color(0xFF55C7FF)
private val Back = Color(0xFF050B14)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Blue, background = Back, surface = Color(0xFF0D1725))) {
                Surface(Modifier.fillMaxSize(), color = Back) {
                    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("NENIFIX", color = Blue, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                            Text("JARVIS / 0.1.0", color = Color.LightGray, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(70.dp))
                        Box(Modifier.background(Color(0xFF102B43), CircleShape).padding(34.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.background(Color(0xFF16476A), CircleShape).padding(28.dp)) { Text("J", color = Blue, fontSize = 64.sp, fontWeight = FontWeight.Light) }
                        }
                        Spacer(Modifier.height(34.dp))
                        Text("GOOD DAY.", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Light)
                        Spacer(Modifier.height(8.dp))
                        Text("JARVIS SYSTEM INITIALIZED", color = Blue, fontSize = 11.sp, letterSpacing = 2.sp)
                        Spacer(Modifier.height(48.dp))
                        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1725))) {
                            Column(Modifier.padding(18.dp)) {
                                Text("SYSTEM STATUS", color = Blue, fontSize = 11.sp, letterSpacing = 2.sp)
                                Spacer(Modifier.height(12.dp))
                                Text("Core interface online", color = Color.White)
                                Text("AI provider: Not configured", color = Color.LightGray, fontSize = 13.sp)
                                Text("Voice engine: Not configured", color = Color.LightGray, fontSize = 13.sp)
                                Text("MCP tools: Not connected", color = Color.LightGray, fontSize = 13.sp)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text("Your assistant. Your device. Your control.", color = Color.Gray, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        Text("DEVELOPED BY NENIFIX BRAND ENGINEERING", color = Color(0xFF66839A), fontSize = 9.sp, letterSpacing = 1.sp)
                    }
                }
            }
        }
    }
}