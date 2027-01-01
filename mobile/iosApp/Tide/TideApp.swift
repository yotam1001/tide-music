import SwiftUI
import TideShared

@main
struct TideApp: App {
    var body: some Scene {
        WindowGroup {
            // Compose handles the safe areas and the keyboard itself.
            SharedScreens().ignoresSafeArea(.all)
        }
    }
}

private struct SharedScreens: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}
