import SwiftUI
import GoogleSignIn
import JobAgentKit

@main
struct JobAgentApp: App {
    var body: some Scene {
        WindowGroup {
            SharedScreen().ignoresSafeArea()
                .onOpenURL { url in _ = GIDSignIn.sharedInstance.handle(url) }
        }
    }
}

private struct SharedScreen: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        let google = IOSGoogleSignIn()
        // Filled from JOB_AGENT_API_SCHEME and JOB_AGENT_API_HOST in the build settings.
        let api = Bundle.main.object(forInfoDictionaryKey: "JobAgentAPIURL") as? String ?? "http://localhost:8080"
        let controller = MainViewControllerKt.MainViewController(google: google, baseUrl: api)
        google.presenter = controller
        return controller
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}
