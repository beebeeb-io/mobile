import BeebeebUIKit
import DriveCore
import SwiftUI

/// The slim strip after a first sign-in (0118). A tap opens the whole screen.
struct FirstLoadStrip: View {
    let load: FirstLoad
    @Environment(Router.self) private var router

    var body: some View {
        Button { router.present(.gettingReady) } label: {
            VStack(alignment: .leading, spacing: Space.sm) {
                Text("Getting your files ready").font(.title3.weight(.bold))
                FirstLoadProgress(load: load)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .listRowInsets(EdgeInsets(top: 8, leading: 16, bottom: 8, trailing: 16))
    }
}

/// "Getting your files ready" (1107). Swiping it down leaves the strip above Files.
// TODO(missing): no call lets thumbnails use mobile data, so that button of 1107 is not there.
struct GettingReadyScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.lg) {
                Text("Getting your files ready").font(.title.weight(.bold)).accessibilityAddTraits(.isHeader)
                Text("Your file list is downloading and being decrypted on this iPhone. You can start using Beebeeb Drive before it's finished.")
                    .foregroundStyle(t.textSecondary)
                if let load = services.files.firstLoad { FirstLoadProgress(load: load) }
            }
            .padding(Space.xl)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .defaultScrollAnchor(.center, for: .alignment)
        .background(t.surface)
        .presentationDragIndicator(.visible)
        .onChange(of: services.files.firstLoad == nil) { _, done in
            if done, router.presented.last?.route == .gettingReady { router.dismiss() }
        }
    }
}

private struct FirstLoadProgress: View {
    let load: FirstLoad
    @Environment(\.theme) private var t

    var body: some View {
        VStack(alignment: .leading, spacing: Space.sm) {
            ProgressView(value: Double(min(load.done, load.total)), total: Double(max(load.total, 1))).tint(t.text)
            ViewThatFits(in: .horizontal) {
                HStack { progress; Spacer(); left }
                VStack(alignment: .leading) { progress; left }
            }
            .font(.footnote).foregroundStyle(t.textSecondary)
            LabeledContent("File list", value: "In progress")
            if load.thumbnailsWaitingForWifi {
                Divider()
                LabeledContent("Thumbnails", value: "Waiting for Wi-Fi")
            }
        }
        .accessibilityElement(children: .combine)
    }

    private var progress: some View { Text("\(load.done.formatted()) of \(load.total.formatted())").monospaced() }

    @ViewBuilder private var left: some View {
        if let seconds = load.secondsLeft {
            Text(seconds < 60 ? "less than a minute" : "about \((seconds + 30) / 60) min left")
        }
    }
}
