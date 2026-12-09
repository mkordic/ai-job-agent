package jobs.agent.mobile

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/** [baseUrl] comes from the app's Info.plist (JobAgentAPIURL), which the Xcode build settings fill in. */
fun MainViewController(google: GoogleSignInLauncher, baseUrl: String): UIViewController =
    ComposeUIViewController { App(baseUrl, google) }
