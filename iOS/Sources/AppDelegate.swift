import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        AppLog.write("launch \(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?") (iOS)")
        _ = FileBookmarks.ownContainers  // records this container
        if !AppEnvironment.isRunningTests {
            Document.removeOldExports()
            Feedback.pruneZips()
        }
        return true
    }

    /// The iPad menu bar (and the keyboard-shortcut list on iPhone): see MenuBar.
    override func buildMenu(with builder: UIMenuBuilder) {
        super.buildMenu(with: builder)
        MenuBar.build(builder) { SceneDelegate.editor }
    }

    func application(_ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession,
                     options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        UISceneConfiguration(name: "Default", sessionRole: connectingSceneSession.role)
    }
}

/// The app's one window (MAC-101: one window with tabs, as upstream; the session belongs to it).
final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var editor: EditorViewController?
    /// The window's editor, for the menu bar.
    static weak var editor: EditorViewController?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let editor = EditorViewController(sessionURL: AppEnvironment.isRunningTests ? nil : SessionStore.defaultURL)
        self.editor = editor
        Self.editor = editor
        UIMenuSystem.main.setNeedsRebuild()
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = UINavigationController(rootViewController: editor)
        window.makeKeyAndVisible()
        self.window = window
        // Files' "Open in Inkpad++" or a document dropped on the app icon.
        for context in connectionOptions.urlContexts { editor.openReceived(context.url) }
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        for context in URLContexts { editor?.openReceived(context.url) }
    }

    /// At launch and every time the app comes to the front: reports waiting to be sent are tried
    /// (MAC-117; iOS stops apps in the background).
    func sceneDidBecomeActive(_ scene: UIScene) {
        if !AppEnvironment.isRunningTests { FeedbackRetrier.shared.start() }
    }

    /// Back in front: other apps may have changed the open files meanwhile.
    func sceneWillEnterForeground(_ scene: UIScene) {
        editor?.checkActiveDocumentOnDisk()
    }

    /// A call, the app switcher, or the way to the background: the text is safe before iOS may close
    /// the app.
    func sceneWillResignActive(_ scene: UIScene) {
        editor?.keepUnsaved()
    }

    func sceneDidEnterBackground(_ scene: UIScene) {
        editor?.saveSession()
        editor?.finishRestoring()
    }
}
