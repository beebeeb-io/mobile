import SwiftUI
import UIKit

/// "Save to Beebeeb" in the share sheet: a UIKit shell around the SwiftUI sheet in ShareView.swift.
final class ShareViewController: UIViewController {
    private var model: ShareModel?

    override func viewDidLoad() {
        super.viewDidLoad()
        // Task 1962 round 4 (Bug 6c): this extension process has its OWN `URLCache.shared` and container,
        // which a sign-out in the app cannot reach. Before the first request: a zero-capacity shared cache
        // rooted at an explicit extension directory, then an off-main clear of whatever an older build left.
        URLCache.shared = LegacyURLCacheCleanup.zeroCapacityURLCache(directoryName: "bb-no-http-cache-share")
        LegacyURLCacheCleanup.clearLegacyDefaultStoreOffMainThread()

        let model = ShareModel(context: extensionContext)
        self.model = model
        let host = UIHostingController(rootView: ShareView(model: model))
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        model?.start()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        model?.stop()
    }
}
