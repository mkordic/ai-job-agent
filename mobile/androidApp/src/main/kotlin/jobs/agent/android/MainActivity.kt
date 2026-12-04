package jobs.agent.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import jobs.agent.mobile.App

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val google = AndroidGoogleSignIn(this)
        setContent { App("http://localhost:8080", google) }
    }
}
