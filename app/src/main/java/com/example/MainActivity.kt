package com.example

import android.app.PictureInPictureParams
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.example.presentation.PrivateLinkViewModel
import com.example.presentation.ui.PrivateLinkRoot

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: PrivateLinkViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as PrivateLinkApp
        viewModel = ViewModelProvider(
            this,
            PrivateLinkViewModel.Factory(app.container)
        )[PrivateLinkViewModel::class.java]

        setContent {
            PrivateLinkRoot(
                viewModel = viewModel,
                onRequestPip = { enterCallPipMode() }
            )
        }
    }

    override fun onStart() {
        super.onStart()
        if (::viewModel.isInitialized) {
            viewModel.onAppForegroundChanged(true)
        }
    }

    override fun onStop() {
        if (::viewModel.isInitialized && !isChangingConfigurations) {
            viewModel.onAppForegroundChanged(false)
        }
        super.onStop()
    }

    private fun enterCallPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(9, 16))
                .build()
            runCatching { enterPictureInPictureMode(params) }
        }
    }
}
