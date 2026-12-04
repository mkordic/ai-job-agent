package jobs.agent.mobile

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

fun MainViewController(google: GoogleSignInLauncher): UIViewController =
    ComposeUIViewController { App("http://localhost:8080", google) }
