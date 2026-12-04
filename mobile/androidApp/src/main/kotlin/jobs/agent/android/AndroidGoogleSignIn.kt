package jobs.agent.android

import androidx.activity.ComponentActivity
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import jobs.agent.mobile.GoogleSignInLauncher
import jobs.agent.mobile.GoogleTokenReceiver
import kotlinx.coroutines.launch

internal class AndroidGoogleSignIn(private val activity: ComponentActivity) : GoogleSignInLauncher {
    private val manager = CredentialManager.create(activity)
    private val serverId = activity.getString(R.string.google_server_client_id)
    override val configured: Boolean get() = serverId.isNotBlank()

    override fun launch(receiver: GoogleTokenReceiver) {
        activity.lifecycleScope.launch {
            try {
                val option = GetSignInWithGoogleOption.Builder(serverId).build()
                val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
                val credential = manager.getCredential(activity, request).credential
                if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    receiver.signedIn(GoogleIdTokenCredential.createFrom(credential.data).idToken)
                } else {
                    receiver.failed()
                }
            } catch (_: GetCredentialCancellationException) {
                receiver.dismissed()
            } catch (_: GetCredentialException) {
                receiver.failed()
            } catch (_: GoogleIdTokenParsingException) {
                receiver.failed()
            }
        }
    }

    override fun signOut() {
        activity.lifecycleScope.launch {
            try {
                manager.clearCredentialState(ClearCredentialStateRequest())
            } catch (_: ClearCredentialException) {
                // The app session has already been removed. The next explicit sign-in opens the account chooser.
            }
        }
    }
}
