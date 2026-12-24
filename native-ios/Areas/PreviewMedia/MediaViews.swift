import AVFoundation
import AVKit
import DriveCore
import DriveKit
import ImageIO
import SwiftUI
import UniformTypeIdentifiers
import WebKit

/// The service's content, ready to draw.
enum Media {
    case image(UIImage), svg(WebPage), player(AVPlayer), pdf, other

    /// `original`: the file itself after a smaller picture, so more of its pixels are kept.
    @MainActor init(_ content: PreviewContent, kind: FileKind, original: Bool = false) async {
        let most = original ? 8192 : 4096
        switch content {
        case .image(let data) where kind == .svg: self = .svg(svgPage(data))
        case .text(let text) where kind == .svg: self = .svg(svgPage(Data(text.text.utf8)))
        case .file(let url) where kind == .svg:
            if let data = try? Data(contentsOf: url) { self = .svg(svgPage(data)) } else { self = .other }
        case .image(let data):
            self = await Task.detached(operation: { picture(CGImageSourceCreateWithData(data as CFData, nil), most: most) }).value.map(Media.image) ?? .other
        case .stream(let asset): self = .player(AVPlayer(playerItem: AVPlayerItem(asset: asset)))
        case .file(let url) where url.pathExtension.lowercased() == "pdf": self = .pdf
        case .file(let url):
            // What came back decides, not only the name: a playable file goes to the player, a picture to ZoomImage.
            // A video or audio name whose bytes do not play stays on the "can't play on iPhone" page.
            let playable = (try? await AVURLAsset(url: url).load(.isPlayable)) == true
            if playable {
                self = .player(AVPlayer(url: url))
            } else if let image = await Task.detached(operation: { picture(CGImageSourceCreateWithURL(url as CFURL, nil), most: most) }).value {
                self = .image(image)
            } else {
                self = .other
            }
        default: self = .other
        }
    }
}

/// HEIC, RAW and the rest through ImageIO, never larger than `most` pixels; a GIF keeps moving.
private func picture(_ source: CGImageSource?, most: Int) -> UIImage? {
    guard let source else { return nil }
    let gif = CGImageSourceGetType(source) as String? == UTType.gif.identifier
    let count = gif ? CGImageSourceGetCount(source) : 1
    let options = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                   kCGImageSourceThumbnailMaxPixelSize: count > 1 ? 720 : most] as CFDictionary
    let first = gif ? 0 : CGImageSourceGetPrimaryImageIndex(source)
    // At most about 150 frames in memory; a longer GIF skips frames and keeps its length.
    let frames = stride(from: first, to: first + count, by: max(1, count / 150)).compactMap {
        CGImageSourceCreateThumbnailAtIndex(source, $0, options).map { UIImage(cgImage: $0) }
    }
    guard count > 1 else { return frames.first }
    let duration = (0..<count).reduce(0.0) { sum, i in
        let properties = CGImageSourceCopyPropertiesAtIndex(source, i, nil) as? [CFString: Any]
        let frame = properties?[kCGImagePropertyGIFDictionary] as? [CFString: Any]
        return sum + (frame?[kCGImagePropertyGIFDelayTime] as? Double ?? 0.1)
    }
    return UIImage.animatedImage(with: frames, duration: duration)
}

/// An SVG as a plain picture: no script, nothing loaded from outside, nothing kept.
@MainActor private func svgPage(_ data: Data) -> WebPage {
    var configuration = WebPage.Configuration()
    configuration.websiteDataStore = .nonPersistent()
    configuration.defaultNavigationPreferences.allowsContentJavaScript = false
    let page = WebPage(configuration: configuration)
    page.load(html: """
        <meta name="viewport" content="width=device-width">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'">
        <body style="margin:0;height:100vh;background:#fff">
        <img style="width:100%;height:100%;object-fit:contain" src="data:image/svg+xml;base64,\(data.base64EncodedString())">
        """)
    return page
}

/// Pinch and double tap to zoom. SwiftUI has no zoomable picture.
struct ZoomImage: UIViewRepresentable {
    let image: UIImage
    let tap: () -> Void
    /// Pulled down while not zoomed.
    let close: () -> Void

    final class Coordinator: NSObject, UIScrollViewDelegate {
        let picture = UIImageView()
        var tap: () -> Void = {}
        var close: () -> Void = {}
        func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
            if scrollView.zoomScale <= 1 && scrollView.contentOffset.y < -90 { close() }
        }
        func viewForZooming(in scrollView: UIScrollView) -> UIView? { picture }
        @objc func single() { tap() }
        @objc func double(_ gesture: UITapGestureRecognizer) {
            guard let scroll = gesture.view as? UIScrollView else { return }
            if scroll.zoomScale > 1 { return scroll.setZoomScale(1, animated: true) }
            let point = gesture.location(in: picture)
            let size = CGSize(width: scroll.bounds.width / 3, height: scroll.bounds.height / 3)
            scroll.zoom(to: CGRect(origin: CGPoint(x: point.x - size.width / 2, y: point.y - size.height / 2), size: size), animated: true)
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> UIScrollView {
        let scroll = UIScrollView(), picture = context.coordinator.picture
        scroll.delegate = context.coordinator
        scroll.maximumZoomScale = 8
        scroll.alwaysBounceVertical = true
        scroll.contentInsetAdjustmentBehavior = .never
        scroll.showsVerticalScrollIndicator = false
        scroll.showsHorizontalScrollIndicator = false
        picture.contentMode = .scaleAspectFit
        picture.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(picture)
        let content = scroll.contentLayoutGuide, frame = scroll.frameLayoutGuide
        NSLayoutConstraint.activate([
            picture.leadingAnchor.constraint(equalTo: content.leadingAnchor), picture.trailingAnchor.constraint(equalTo: content.trailingAnchor),
            picture.topAnchor.constraint(equalTo: content.topAnchor), picture.bottomAnchor.constraint(equalTo: content.bottomAnchor),
            picture.widthAnchor.constraint(equalTo: frame.widthAnchor), picture.heightAnchor.constraint(equalTo: frame.heightAnchor),
        ])
        let double = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.double(_:)))
        double.numberOfTapsRequired = 2
        let single = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.single))
        single.require(toFail: double)
        scroll.addGestureRecognizer(double)
        scroll.addGestureRecognizer(single)
        return scroll
    }

    func updateUIView(_ scroll: UIScrollView, context: Context) {
        context.coordinator.tap = tap
        context.coordinator.close = close
        if context.coordinator.picture.image !== image { context.coordinator.picture.image = image }
    }
}

/// Apple's player with its own controls. A tap still reaches us, so the bars hide with them.
struct PlayerView: UIViewControllerRepresentable {
    let player: AVPlayer
    let tap: () -> Void

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var tap: () -> Void = {}
        @objc func tapped() { tap() }
        func gestureRecognizer(_ gesture: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool { true }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        controller.player = player
        // Audio and video in the background need a mode the app does not declare.
        controller.allowsPictureInPicturePlayback = false
        let gesture = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.tapped))
        gesture.delegate = context.coordinator
        gesture.cancelsTouchesInView = false
        controller.view.addGestureRecognizer(gesture)
        return controller
    }

    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {
        context.coordinator.tap = tap
        if controller.player !== player { controller.player = player }
    }
}
