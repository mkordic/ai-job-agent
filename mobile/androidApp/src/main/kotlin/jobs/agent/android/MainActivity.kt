package jobs.agent.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import jobs.agent.mobile.App

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val google = AndroidGoogleSignIn(this)
        val api = getString(R.string.api_base_url)
        setContent { App(api, google) }
    }
}
