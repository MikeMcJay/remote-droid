package com.mikemcjay.remotedroid

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mikemcjay.remotedroid.data.ConnectionMode
import com.mikemcjay.remotedroid.data.PipelineStatus
import com.mikemcjay.remotedroid.service.RemoteDroidRuntime
import com.mikemcjay.remotedroid.service.StreamingForegroundService
import com.mikemcjay.remotedroid.ui.AndroidAutoPlayerActivity
import com.mikemcjay.remotedroid.ui.DashboardScreen
import com.mikemcjay.remotedroid.ui.SettingsScreen
import com.mikemcjay.remotedroid.ui.SetupGuideScreen
import com.mikemcjay.remotedroid.ui.theme.DarkNavBarBackground
import com.mikemcjay.remotedroid.ui.theme.NavBarBackground
import com.mikemcjay.remotedroid.ui.theme.RemoteDroidTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemoteDroidRuntime.init(this)
        setContent {
            val config by RemoteDroidRuntime.config.collectAsState()
            LaunchedEffect(config.appDarkMode) {
                val barStyle = if (config.appDarkMode) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            RemoteDroidTheme(darkTheme = config.appDarkMode) {
                RemoteDroidApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteDroidApp() {
    val context = LocalContext.current
    val config by RemoteDroidRuntime.config.collectAsState()
    val state by RemoteDroidRuntime.connectionState.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }

    val vpnLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            StreamingForegroundService.start(context)
            if (config.connectionMode.usesLocalDisplay) {
                context.startActivity(Intent(context, AndroidAutoPlayerActivity::class.java))
            }
        } else {
            // Fall back to direct hotspot server without VPN if user declines VPN prompt
            RemoteDroidRuntime.updateConfig { it.copy(enableLocalVpn = false) }
            StreamingForegroundService.start(context)
            if (config.connectionMode.usesLocalDisplay) {
                context.startActivity(Intent(context, AndroidAutoPlayerActivity::class.java))
            }
        }
    }

    val startPipelineWithPermissions: () -> Unit = {
        val needsVpn = config.enableLocalVpn && config.connectionMode.usesLocalServer
        if (needsVpn) {
            val vpnIntent = VpnService.prepare(context)
            if (vpnIntent != null) {
                vpnLauncher.launch(vpnIntent)
            } else {
                StreamingForegroundService.start(context)
            }
        } else {
            StreamingForegroundService.start(context)
            if (config.connectionMode.usesLocalDisplay) {
                context.startActivity(Intent(context, AndroidAutoPlayerActivity::class.java))
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startPipelineWithPermissions()
    }

    val onStartClicked: () -> Unit = {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (!config.connectionMode.isReceiver &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startPipelineWithPermissions()
        }
    }

    val isRunning = state.serviceStatus == PipelineStatus.RUNNING ||
        state.serviceStatus == PipelineStatus.STARTING

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.app_logo),
                            contentDescription = "RemoteDroid Logo",
                            modifier = Modifier.size(28.dp)
                        )
                        Text("Remote Droid")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            RemoteDroidRuntime.updateConfig { it.copy(appDarkMode = !it.appDarkMode) }
                        }
                    ) {
                        Icon(
                            imageVector = if (config.appDarkMode) Icons.Default.LightMode else Icons.Default.DarkMode,
                            contentDescription = if (config.appDarkMode) "Switch to Light Mode" else "Switch to Dark Mode"
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(
                containerColor = if (config.appDarkMode) DarkNavBarBackground else NavBarBackground
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Dashboard, contentDescription = "Dashboard") },
                    label = { Text("Dashboard") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                    label = { Text("Settings") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.AutoMirrored.Filled.HelpOutline, contentDescription = "Guide") },
                    label = { Text("Setup Guide") }
                )
            }
        }
    ) { innerPadding ->
        when (selectedTab) {
            0 -> DashboardScreen(
                config = config,
                state = state,
                onSelectSourceMode = { mode ->
                    RemoteDroidRuntime.updateConfig { it.copy(sourceMode = mode) }
                },
                onSelectConnectionMode = { mode ->
                    RemoteDroidRuntime.updateConfig { it.copy(connectionMode = mode) }
                },
                onStartClick = onStartClicked,
                onStopClick = { StreamingForegroundService.stop(context) },
                modifier = Modifier.padding(innerPadding)
            )
            1 -> SettingsScreen(
                config = config,
                lockedWhileRunning = isRunning,
                onUpdateConfig = { transform -> RemoteDroidRuntime.updateConfig(transform) },
                onSetParked = { parked -> RemoteDroidRuntime.setParkedState(parked) },
                modifier = Modifier.padding(innerPadding)
            )
            else -> SetupGuideScreen(modifier = Modifier.padding(innerPadding))
        }
    }
}
