import GoogleSignIn
import JobAgentKit
import UIKit

final class IOSGoogleSignIn: NSObject, GoogleSignInLauncher {
    weak var presenter: UIViewController?

    var configured: Bool {
        let info = Bundle.main.infoDictionary
        guard let client = info?["GIDClientID"] as? String, !client.isEmpty,
              let server = info?["GIDServerClientID"] as? String, !server.isEmpty,
              let types = info?["CFBundleURLTypes"] as? [[String: Any]] else { return false }
        let callback = client.components(separatedBy: ".").reversed().joined(separator: ".")
        return types.contains { ($0["CFBundleURLSchemes"] as? [String])?.contains(callback) == true }
    }

    func launch(receiver: GoogleTokenReceiver) {
        guard configured, let presenter else {
            receiver.failed()
            return
        }
        GIDSignIn.sharedInstance.signIn(withPresenting: presenter) { result, error in
            if let error = error as NSError?,
               error.domain == kGIDSignInErrorDomain, error.code == GIDSignInError.canceled.rawValue {
                receiver.dismissed()
            } else if let token = result?.user.idToken?.tokenString, !token.isEmpty {
                receiver.signedIn(idToken: token)
            } else {
                receiver.failed()
            }
        }
    }

    func signOut() {
        GIDSignIn.sharedInstance.signOut()
    }
}
