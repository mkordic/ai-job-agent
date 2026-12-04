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
        let controller = MainViewControllerKt.MainViewController(google: google)
        google.presenter = controller
        return controller
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}
