package jobs.agent.mobile

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Native SDKs deliver one result on the main thread. Tokens never enter URLs or saved UI state. */
interface GoogleSignInLauncher {
    val configured: Boolean
    fun launch(receiver: GoogleTokenReceiver)
    fun signOut()
}

interface GoogleTokenReceiver {
    fun signedIn(idToken: String)
    fun dismissed()
    fun failed()
}

internal suspend fun GoogleSignInLauncher.requestToken(): String? = suspendCancellableCoroutine { pending ->
    launch(object : GoogleTokenReceiver {
        override fun signedIn(idToken: String) {
            if (pending.isActive) pending.resume(idToken)
        }
        override fun dismissed() {
            if (pending.isActive) pending.resume(null)
        }
        override fun failed() {
            if (pending.isActive) pending.resumeWithException(IllegalStateException("Google sign-in failed"))
        }
    })
}
