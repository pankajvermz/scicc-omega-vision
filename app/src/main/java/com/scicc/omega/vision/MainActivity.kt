package com.scicc.omega.vision

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.scicc.omega.vision.engine.ScanWorker
import com.scicc.omega.vision.ui.MainScreen
import com.scicc.omega.vision.ui.MainViewModel
import com.scicc.omega.vision.ui.OmegaTheme
import com.scicc.omega.vision.ui.UpdateBanner

class MainActivity : ComponentActivity() {
    private val scanViewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        // Picks up new photos every few hours, also after the phone was off or restarted.
        ScanWorker.schedulePeriodic(applicationContext)
        setContent {
            OmegaTheme {
                val vm: MainViewModel = viewModel()
                val update by vm.availableUpdate.collectAsState()
                val info = update
                Column(Modifier.fillMaxSize()) {
                    if (info != null) UpdateBanner(info, onDismiss = { vm.dismissUpdate() })
                    val bodyModifier = if (info != null) {
                        Modifier.consumeWindowInsets(WindowInsets.statusBars)
                    } else {
                        Modifier
                    }
                    Box(Modifier.weight(1f).then(bodyModifier)) {
                        MainScreen(vm)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // The app scans in the foreground while it is open.
        ScanWorker.cancel(applicationContext)
        // Continue an unfinished scan from the saved progress (no-op when one is already running).
        if (ScanWorker.hasMediaPermission(applicationContext)) scanViewModel.startScan(false)
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app: keep scanning in the background until everything is done.
        ScanWorker.enqueue(applicationContext)
    }
}
