import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

extension PreviewSettings {
    func with(pixels: Int) -> PreviewSettings { PreviewSettings(enabled: enabled, format: format, pixels: pixels) }
    func with(format: Format) -> PreviewSettings { PreviewSettings(enabled: enabled, format: format, pixels: pixels) }
}

/// Thumbnails and previews (0744), with the apply question (0744b).
struct ThumbnailsView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    var body: some View {
        LoadView({ try await services.photos.previewSettings() }) { PreviewsForm(saved: $0, settings: $0) }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(t.bg)
            .navigationTitle("Thumbnails and previews")
            .navigationBarTitleDisplayMode(.inline)
    }
}

private struct PreviewsForm: View {
    private enum Question {
        /// The photos to make, and the bytes the new choice and the saved one take, where known.
        case apply(PreviewSettings, photos: Int?, new: Int64?, old: Int64?)
        case rebuild, turnOff
    }
    /// The numbers are read again for another choice, after a run and after anything done here.
    private struct Read: Hashable {
        let settings: PreviewSettings
        let phase: RebuildState.Phase
        let again: Int
    }

    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State var saved: PreviewSettings
    @State var settings: PreviewSettings
    @State private var question: Question?
    @State private var busy = false
    /// `of` is the choice the estimate was made for.
    @State private var usage: (of: PreviewSettings, numbers: PreviewUsage)?
    @State private var usageError: String?
    @State private var again = 0
    /// The newest photo at the chosen size, as a sample.
    @State private var sample: (of: PreviewSettings, image: UIImage, bytes: Int, original: Int64)?
    /// Listing the library for it is not repeated for every size and format.
    @State private var newest: FileItem?
    @ScaledMetric(relativeTo: .caption) private var sampleHeight: CGFloat = 136
    @State private var comparing = false
    /// What the compare view was left on.
    @State private var compared: PreviewSettings?
    @State private var jobBusy = false

    private var run: RebuildState { services.photos.rebuildState }
    private var working: Bool { busy || run.phase == .running }

    var body: some View {
        List {
            Section {
                Toggle(isOn: Binding(get: { settings.enabled }, set: toggle)) {
                    Text("Photo previews").fontWeight(.semibold)
                    Text("Photos open instantly, without downloading the original")
                }
                .inkSwitch()
                .disabled(working)
            }
            sampleSection
            choices
            if run.phase != .idle { runSection }
            jobSection
            usesSection
            phoneSection
            Section {
                LabeledContent("Grid thumbnails", value: "WebP, 384 and 768 px")
                LabeledContent("Fallback preview, with HEIC", value: "WebP, 720p")
            } header: {
                SectionHead("Made automatically")
            } footer: {
                Text("Thumbnails are made for every photo and can't be changed. If you choose HEIC, a 720p WebP is also stored so your photos still preview on devices that can't open HEIC.").sectionText()
            }
            loadingSection
            Section {
                Button("Rebuild previews", role: .destructive) { question = .rebuild }
                    .tint(t.red)
                    .disabled(working || !saved.enabled)
            } header: {
                SectionHead("Rebuild")
            } footer: {
                Text("Clearing the cache never rebuilds anything. Previews just download again when you open a photo.").sectionText()
            }
        }
        .bbList(t)
        .task(id: Read(settings: settings, phase: run.phase, again: again)) { await readUsage() }
        .task(id: settings) { await readSample() }
        .fullScreenCover(isPresented: $comparing, onDismiss: {
            if let choice = compared { compared = nil; choose(choice) }
        }) {
            CompareView(start: settings) { compared = $0 }
        }
        .alert(title, isPresented: Binding(get: { question != nil }, set: { if !$0 { question = nil } }), presenting: question) { question in
            switch question {
            case .apply(let new, let photos, _, _):
                Button(photos.map { "Apply to \($0.formatted()) photos" } ?? "Apply") { apply(new) }.keyboardShortcut(.defaultAction)
                Button("Cancel", role: .cancel) { settings = saved }
            case .rebuild:
                Button("Rebuild", role: .destructive) { act { try await services.photos.rebuild() } }
                Button("Cancel", role: .cancel) {}
            case .turnOff:
                Button("Turn off", role: .destructive) {
                    var off = saved
                    off.enabled = false
                    settings = off
                    apply(off)
                }
                Button("Cancel", role: .cancel) {}
            }
        } message: { Text(message($0)) }
    }

    // MARK: Choosing

    @ViewBuilder private var sampleSection: some View {
        Section {
            ZStack(alignment: .topTrailing) {
                t.tile
                    .overlay {
                        if let sample {
                            Image(uiImage: sample.image).resizable().scaledToFill().allowsHitTesting(false)
                        }
                    }
                    .frame(height: sampleHeight)
                    .clipped()
                    .accessibilityHidden(true)
                    .overlay(alignment: .bottomLeading) {
                        if let sample, sample.of == settings {
                            Text("\(settings.name) · \(size(Int64(sample.bytes))), original \(size(sample.original))")
                                .font(.caption).foregroundStyle(.white)
                                .padding(.horizontal, Space.md).padding(.vertical, Space.xs)
                                .background(.black.opacity(0.6), in: Capsule())
                                .padding(Space.md)
                        }
                    }
                Button("Compare") { comparing = true }
                    .buttonStyle(.glass)
                    .padding(Space.md)
                    .disabled(working)
            }
            .listRowInsets(EdgeInsets())
        }
    }

    @ViewBuilder private var choices: some View {
        Section {
            Picker("Preview size", selection: Binding(get: { settings.pixels }, set: { choose(settings.with(pixels: $0)) })) {
                ForEach(PreviewSettings.sizes, id: \.pixels) { Text($0.name).tag($0.pixels) }
            }
            .pickerStyle(.segmented)
            .listRowInsets(EdgeInsets())
            .listRowBackground(Color.clear)
        } header: {
            SectionHead("Preview size")
        }
        .disabled(working)
        Section {
            Picker("Format", selection: Binding(get: { settings.format }, set: { choose(settings.with(format: $0)) })) {
                Text("HEIC").tag(PreviewSettings.Format.heic)
                Text("JPEG").tag(PreviewSettings.Format.jpeg)
            }
            .pickerStyle(.segmented)
            .listRowInsets(EdgeInsets())
            .listRowBackground(Color.clear)
        } header: {
            SectionHead("Format")
        } footer: {
            Text("HEIC is about half the size at the same quality. JPEG opens anywhere.").sectionText()
        }
        .disabled(working)
    }

    private func toggle(_ on: Bool) {
        if on { choose(settings.with(enabled: true)) } else if saved.enabled { question = .turnOff } else { settings.enabled = false }
    }

    /// With previews on, a new choice asks first and says what it costs; off, it is only remembered here.
    private func choose(_ new: PreviewSettings) {
        // Not while a run goes: the choice would show as made and never be asked.
        guard !working else { return }
        settings = new
        guard new.enabled, new != saved else { return }
        busy = true
        Task {
            let cost = try? await services.photos.usage(of: new)
            let before = saved.enabled ? try? await services.photos.usage(of: saved) : nil
            busy = false
            guard settings == new else { return }
            if let cost { usage = (new, cost) }
            question = .apply(new, photos: cost.flatMap { $0.photos > 0 ? $0.photos : nil },
                              new: cost?.estimatedBytes, old: before?.estimatedBytes)
        }
    }

    // MARK: Running

    private var runSection: some View {
        Section {
            ProgressCard(runTitle, value: run.total > 0 ? min(1, Double(run.done) / Double(run.total)) : nil, state: runText) {
                // Borderless: otherwise a tap anywhere on the row presses the button.
                if run.phase == .running {
                    Button("Stop") { services.photos.stopRebuild() }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("Stop making previews")
                } else if run.phase != .done, saved.enabled {
                    Button(run.phase == .partial ? "Try again" : "Make the rest") { apply(saved) }
                        .buttonStyle(.borderless)
                        .disabled(busy)
                }
            }
        }
    }

    private var runTitle: String {
        switch run.phase {
        case .running: "Making previews…"
        case .stopped: "Stopped"
        case .partial: "Some previews could not be made"
        default: "Previews made"
        }
    }

    private var runText: String {
        "\(run.done.formatted()) of \(run.total.formatted())" + (run.failed > 0 ? " · \(run.failed.formatted()) failed" : "")
    }

    /// Thumbnails made again in the background, while there is something to do.
    @ViewBuilder private var jobSection: some View {
        let job = services.settings.thumbnailJob
        if job.total > 0, job.phase != .done || job.failed > 0 {
            Section {
                ProgressCard("Improving thumbnails", value: job.phase == .done ? 1 : Double(job.done) / Double(job.total),
                             state: jobText(job)) {
                    Group {
                        switch job.phase {
                        case .waiting, .running: Button("Pause") { toggleJob(pause: true) }
                        case .paused: Button("Resume") { toggleJob(pause: false) }
                        case .failed, .done: Button("Try again") { toggleJob(pause: false) }
                        }
                    }
                    .buttonStyle(.borderless)
                    .disabled(jobBusy)
                }
            }
        }
    }

    private func jobText(_ job: ThumbnailJob) -> String {
        let phase = switch job.phase {
        case .waiting: "Waiting to start"
        case .running: "Working"
        case .paused: "Paused"
        case .failed: "Failed"
        case .done: "All done"
        }
        return "\(job.done.formatted()) of \(job.total.formatted()) · \(phase)" + (job.failed > 0 ? " · \(job.failed.formatted()) failed" : "")
    }

    private func toggleJob(pause: Bool) {
        jobBusy = true
        Task {
            defer { jobBusy = false }
            do {
                if pause { try await services.settings.pauseThumbnailJob() } else { try await services.settings.startThumbnailJob() }
            } catch {
                router.fail(error)
            }
        }
    }

    // MARK: What it takes

    @ViewBuilder private var usesSection: some View {
        let numbers = usage.flatMap { $0.of.format == settings.format && $0.of.pixels == settings.pixels ? $0.numbers : nil }
        let stored = numbers?.storedBytes
        let counts = "This counts toward your Beebeeb storage. The estimate updates as you change the size or format."
        Section {
            if let numbers {
                if numbers.photos == 0 {
                    Text("No photos from this iPhone are backed up yet.").foregroundStyle(t.textSecondary)
                } else {
                    VStack(alignment: .leading, spacing: Space.xs) {
                        Text(numbers.estimatedBytes.map { "≈ \(size($0))" } ?? "Not known yet").font(.title.bold())
                        Text("All \(numbers.photos.formatted()) photos at \(settings.name)."
                             + (numbers.estimatedBytes.map { " Average \(size($0 / Int64(numbers.photos))) per preview." } ?? ""))
                            .font(.footnote).foregroundStyle(t.textSecondary)
                    }
                    .accessibilityElement(children: .combine)
                }
            } else if let usageError {
                ErrorLine(text: usageError)
                Button("Try again") { self.usageError = nil; again += 1 }
            } else {
                ProgressView("Finding photos on this iPhone…").frame(maxWidth: .infinity)
            }
        } header: {
            SectionHead("What it uses")
        } footer: {
            if stored == nil { Text(counts).sectionText() }
        }
        if let stored {
            Section {
                LabeledContent("Previews", value: size(stored))
            } footer: {
                Text(counts).sectionText()
            }
        }
    }

    @ViewBuilder private var phoneSection: some View {
        if let numbers = usage?.numbers {
            Section {
                SettingsRow("\(size(numbers.cacheBytes)) of \(size(numbers.cacheLimit)) limit", value: "Storage") { router.push(.storage) }
            } header: {
                SectionHead("On this iPhone")
            } footer: {
                VStack(alignment: .leading, spacing: Space.xs) {
                    if let estimate = numbers.estimatedBytes, numbers.photos > 0 {
                        Text(estimate <= numbers.cacheLimit ? "All photos fit. Change the limit or clear these in Storage."
                             : "\(fit(numbers, in: numbers.cacheLimit)). Change the limit or clear these in Storage.")
                    } else {
                        Text("Change the limit or clear these in Storage.")
                    }
                    if numbers.skipped > 0 {
                        Text("\(numbers.skipped.formatted()) photos are not on this iPhone. They get a preview the first time you open them here.")
                    }
                }
                .sectionText()
            }
        }
    }

    private var loadingSection: some View {
        Section {
            Picker("Photo loading", selection: Binding(get: { services.settings.photoLoading },
                                                       set: { services.settings.photoLoading = $0 })) {
                Text("Data saver").tag(PhotoLoading.dataSaver)
                Text("Balanced").tag(PhotoLoading.balanced)
                Text("Smooth").tag(PhotoLoading.smooth)
            }
        } footer: {
            Text("Sets how much room opened photos may take on this iPhone, unless you set that limit in Storage.").sectionText()
        }
    }

    // MARK: Questions

    private var title: String {
        switch question {
        case .apply(let new, let photos, _, _): "Apply \(new.name) to \(photos.map { "\($0.formatted()) photos" } ?? "your photos")?"
        case .rebuild: "Rebuild previews"
        case .turnOff: "Turn off photo previews?"
        case nil: ""
        }
    }

    private func message(_ question: Question) -> String {
        let skipped = usage.map(\.numbers.skipped) ?? 0
        let stored = usage?.numbers.storedBytes.flatMap { $0 > 0 ? size($0) : nil }
        let skippedText = skipped > 0
            ? "\n\n\(skipped.formatted()) photos that are not on this iPhone are skipped; they get a preview the first time you open them here." : ""
        switch question {
        case .turnOff:
            let about = stored.map { ", about \($0)" } ?? ""
            return "Deletes all previews from your Beebeeb storage and this iPhone\(about). You can't undo this, but you can make them again later. Your original photos are not touched."
        case .apply(_, _, let new, let old):
            var text = ""
            // Nothing to make, or nothing stored yet, is not a size worth saying.
            if let new, new > 0 {
                text = old.flatMap { $0 > 0 ? "About \(size(new)) instead of \(size($0)). " : nil } ?? "About \(size(new)). "
            }
            text += "New previews are made on this iPhone and replace the old ones only after they've uploaded. Photos keep opening while it runs."
            if services.system.onMobileData { text += " You're on mobile data, and this uses it." }
            return text + skippedText
        case .rebuild:
            let replaces = stored.map { " Replaces about \($0) of previews. Your Beebeeb storage use stays about the same." } ?? ""
            return "Each photo gets a new \(saved.name) preview, made from the original on this iPhone. Your current previews stay until each new one is ready. Your original photos are not touched. Keep Beebeeb Drive open until it finishes. If you close it, it continues where it left off next time." + replaces + " Rebuilding takes a while and uses battery. It uses mobile data unless you are on Wi-Fi." + skippedText
        }
    }

    // MARK: Work

    private func readUsage() async {
        let choice = settings
        usageError = nil
        do {
            let numbers = try await services.photos.usage(of: choice)
            if !Task.isCancelled { usage = (choice, numbers); usageError = nil }
        } catch {
            if !Task.isCancelled { usageError = error.words }
        }
    }

    /// Without a photo, or when it cannot be read, the sample stays an empty tile.
    private func readSample() async {
        let choice = settings
        if newest == nil { newest = try? await services.photos.newestPicture() }
        guard let photo = newest,
              let data = try? await services.photos.compare(photo.id, as: choice),
              let image = UIImage(data: data.preview),
              let small = await image.byPreparingThumbnail(ofSize: CGSize(width: 1200, height: 1200 * image.size.height / max(image.size.width, 1)))
        else { return }
        // The file's own size: what `compare` gives as the original is a rendering of it.
        if !Task.isCancelled { sample = (choice, small, data.preview.count, photo.size) }
    }

    private func apply(_ new: PreviewSettings) {
        act {
            do {
                try await services.photos.apply(new)
            } catch {
                // What is stored may or may not have changed.
                if let now = try? await services.photos.previewSettings() { saved = now }
                settings = saved
                throw error
            }
            saved = new
            settings = new
            if !new.enabled { router.toast("Photo previews are off.") } else if run.phase == .idle { router.toast("Photo preview setting saved.") }
        }
    }

    private func act(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            // A message, not a line at the foot of a long list that is out of sight.
            do { try await work() } catch { router.fail(error) }
            busy = false
            again += 1
        }
    }
}

private extension PreviewSettings {
    func with(enabled: Bool) -> PreviewSettings { PreviewSettings(enabled: enabled, format: format, pixels: pixels) }
}
