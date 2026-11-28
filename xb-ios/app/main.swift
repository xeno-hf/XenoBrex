import UIKit
import XenoBrexKit

// XenoBrex iPad 進入點：整個畫面與邏輯在 XenoBrexKit（Kotlin Multiplatform，跟桌面版同一份）。
@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    var window: UIWindow?

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        let w = UIWindow(frame: UIScreen.main.bounds)
        w.rootViewController = IosEntryKt.MainViewController()
        w.makeKeyAndVisible()
        window = w
        return true
    }

    // 從「檔案」或分享面板用 XenoBrex 打開調校檔：先複製進 App 的資料夾再開
    func application(_ app: UIApplication, open url: URL, options: [UIApplication.OpenURLOptionsKey: Any] = [:]) -> Bool {
        return IosEntryKt.handleOpenUrl(url: url)
    }
}
