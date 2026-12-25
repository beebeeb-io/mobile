import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Storage (0712): what uses the account's space and this iPhone's, and what can be cleared without losing anything.
struct StorageView: View {
    /// The two kinds of copies that can be cleared here.
    private enum Copies: String {
        case downloads = "Downloaded files", previews = "Thumbnails and previews"
        var kinds: [CacheKind] { self == .downloads ? [.temporary] : [.thumbnails, .previews] }
    }

    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    /// What uses the space. nil until read, and when it could not be: the plan's own figure shows alone.
    @State private var slices: [UsageSlice]?
    @State private var reading = true
    @State private var uses: [CacheUse]?
    @State private var usesFailed: String?
    @State private var downloads: DownloadLimit?
    @State private var previews: PreviewUsage?
    /// The newest measurement: one that started before a clear must not put the old sizes back.
    @State private var newest = 0
    @State private var asking: Copies?
    @State private var limiting: Copies?
    @State private var clearing = false

    var body: some View {
        List {
            account
            phone
        }
        .bbList(t)
        .listSectionSpacing(.compact)
        .navigationTitle("Storage")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            _ = await read()
            reading = false
        }
        .refreshable {
            if let error = await read(), !Task.isCancelled { router.fail(error) }
        }
        .alert(asking.map { "Clear \($0.rawValue.lowercased())?" } ?? "",
               isPresented: Binding(get: { asking != nil }, set: { if !$0 { asking = nil } }), presenting: asking) { copies in
            Button("Clear", role: .destructive) { Task { await clear(copies) } }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text("This removes the copies on this iPhone. Your files in Beebeeb are not changed.")
        }
        .sheet(isPresented: Binding(get: { limiting != nil }, set: { if !$0 { limiting = nil } })) {
            if limiting == .downloads, let downloads {
                LimitCard(title: Copies.downloads.rawValue, range: downloads.range, stored: downloads.limit, fact: { _ in
                    "Using \(size(downloads.used)) now" + (services.system.freeSpace.map { ", \(size($0)) free on this iPhone" } ?? "")
                }, rule: "Files you open are kept here so they open faster. Over the limit, the oldest are removed. Available offline files don't count.") {
                    try await services.settings.setDownloadLimit($0)
                    await readPhone()
                }
            } else if limiting == .previews, let previews {
                LimitCard(title: Copies.previews.rawValue, range: previews.cacheLimitRange, stored: previews.cacheLimit,
                          fact: { fit(previews, in: $0) },
                          rule: "Over the limit, the oldest are removed from this iPhone and download again when needed. They stay in Beebeeb.") {
                    try await services.photos.setCacheLimit($0)
                    await readPhone()
                }
            }
        }
    }

    // MARK: In your Beebeeb account

    @ViewBuilder private var account: some View {
        Section {
            if let plan = services.plan {
                // No cap: unlimited, or nothing may be uploaded.
                let capped = !plan.readOnly && plan.limit > 0
                VStack(alignment: .leading, spacing: Space.md) {
                    Heading("\(size(plan.used)) used", trailing: capped ? "of \(size(plan.limit))" : nil, large: true)
                    if capped {
                        Meter(parts: slices.flatMap { $0.isEmpty ? nil : $0.enumerated().map { ($0.element.bytes, shade($0.offset)) } }
                              ?? [(plan.used, t.text)], total: plan.limit)
                    }
                    if capped, plan.used >= plan.limit {
                        Label("Storage full. Uploads are paused.", systemImage: "exclamationmark.triangle.fill")
                            .font(.subheadline).foregroundStyle(t.redText)
                    }
                    if plan.readOnly {
                        Label("Read-only. Uploads are off.", systemImage: "lock").font(.subheadline).foregroundStyle(t.accentDeep)
                    }
                }
                .padding(.vertical, Space.xs)
                .accessibilityElement(children: .combine)
            } else if reading {
                ProgressView().frame(maxWidth: .infinity)
            } else {
                Text("Could not load storage info").foregroundStyle(t.textSecondary)
            }
        } header: {
            SectionHead("In your Beebeeb account")
        } footer: {
            if let notice = services.plan?.notice { Text(notice).sectionText() }
        }
        if let slices, !slices.isEmpty {
            Section {
                ForEach(Array(slices.enumerated()), id: \.element.id) { index, slice in
                    if let route = route(slice) {
                        Button { router.push(route) } label: { row(slice, index, leads: true) }.tint(.primary)
                    } else {
                        row(slice, index, leads: false)
                    }
                }
            }
        }
        if services.plan != nil, !FirstBuild.on {
            // Buying is in the app: no address on the web here.
            Section {
                SettingsRow("Need more space?") { router.present(.paywall) }
            }
        }
    }

    private func route(_ slice: UsageSlice) -> Route? {
        switch slice.name {
        case "Trash": .trash
        case Copies.previews.rawValue: .thumbnails
        default: nil
        }
    }

    private func shade(_ index: Int) -> Color {
        let shades = [t.text, Color(.systemGray), Color(.systemGray), Color(.systemGray3), Color(.systemGray4)]
        return shades[min(index, shades.count - 1)]
    }

    private func row(_ slice: UsageSlice, _ index: Int, leads: Bool) -> some View {
        HStack(spacing: Space.md) {
            RoundedRectangle(cornerRadius: 3).fill(shade(index)).frame(width: 10, height: 10).accessibilityHidden(true)
            Heading(slice.name, trailing: size(slice.bytes), plain: true)
            Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
                .opacity(leads ? 1 : 0).accessibilityHidden(true)
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    // MARK: On this iPhone

    @ViewBuilder private var phone: some View {
        Section {
            if uses == nil, let usesFailed {
                ErrorLine(text: usesFailed)
                Button("Try again") { Task { await readPhone() } }
            } else if uses == nil {
                ProgressView().frame(maxWidth: .infinity)
            } else {
                copies(.downloads, used: downloads?.used ?? bytes(.downloads), limit: downloads?.limit)
                copies(.previews, used: bytes(.previews), limit: previews?.cacheLimit)
            }
        } header: {
            SectionHead("On this iPhone")
        }
        Section {
            SettingsRow("Available offline", value: uses.map { size($0.first { $0.kind == .offline }?.bytes ?? 0) }) {
                router.push(.availableOffline)
            }
        } footer: {
            Text("Clearing only removes copies on this iPhone. Your files stay safe in Beebeeb, and your file list is always kept.")
                .sectionText()
        }
    }

    private func bytes(_ copies: Copies) -> Int64 {
        (uses ?? []).filter { copies.kinds.contains($0.kind) }.reduce(0) { $0 + $1.bytes }
    }

    /// `limit` nil: not known, so there is nothing to change.
    private func copies(_ copies: Copies, used: Int64, limit: Int64?) -> some View {
        VStack(alignment: .leading, spacing: Space.md) {
            VStack(alignment: .leading, spacing: Space.md) {
                Heading(copies.rawValue, trailing: limit.map { "\(size(used)) of \(size($0))" } ?? size(used))
                if let limit { Meter(parts: [(used, t.text)], total: limit) }
            }
            .accessibilityElement(children: .combine)
            HStack(spacing: Space.sm) {
                Spacer(minLength: 0)
                Button("Clear") { asking = copies }
                    .disabled(clearing || bytes(copies) == 0)
                    .accessibilityLabel("Clear \(copies.rawValue.lowercased())")
                if limit != nil {
                    Button("Change limit") { limiting = copies }
                        .accessibilityLabel("Change limit for \(copies.rawValue.lowercased())")
                }
            }
            .buttonStyle(.bordered).buttonBorderShape(.capsule).tint(t.text)
        }
        .padding(.vertical, Space.xs)
    }

    // MARK: Reading

    /// Reads everything again. What shows stays when a read fails; the failure of the account's figures comes back.
    private func read() async -> Error? {
        var failed: Error?
        do { slices = try await services.settings.usage() } catch { failed = error }
        do { try await services.session.refreshPlan() } catch { failed = error }
        await readPhone()
        return failed
    }

    private func readPhone() async {
        newest += 1
        let mine = newest
        usesFailed = nil
        do {
            let measured = try await services.settings.cacheUse()
            if mine == newest { uses = measured }
        } catch {
            if mine == newest, !Task.isCancelled { usesFailed = error.words }
        }
        // A limit that cannot be read leaves its row without one.
        let limit = try? await services.settings.downloadLimit()
        if mine == newest, !Task.isCancelled { downloads = limit }
        var numbers: PreviewUsage?
        if let settings = try? await services.photos.previewSettings() {
            numbers = try? await services.photos.usage(of: settings)
        }
        if mine == newest, !Task.isCancelled { previews = numbers }
    }

    private func clear(_ copies: Copies) async {
        clearing = true
        defer { clearing = false }
        do {
            for kind in copies.kinds { try await services.settings.clear(kind) }
            router.toast("\(copies.rawValue) cleared")
        } catch {
            router.failed("Could not clear \(copies.rawValue.lowercased()).")
        }
        // Also after a failure: part of it may be gone.
        await readPhone()
    }
}

/// "All 2,431 photos fit, about 3.1 GB", for a limit of `limit` bytes.
func fit(_ usage: PreviewUsage, in limit: Int64) -> String {
    guard usage.photos > 0 else { return "No photos from this iPhone are backed up yet." }
    guard let estimate = usage.estimatedBytes, estimate > 0 else { return "\(usage.photos.formatted()) photos" }
    if estimate <= limit { return "All \(usage.photos.formatted()) photos fit, about \(size(estimate))" }
    let some = Int(Double(usage.photos) * Double(limit) / Double(estimate))
    return "About \(some.formatted()) of \(usage.photos.formatted()) photos fit"
}

/// A name with its value at the end of the line; under it when the two do not fit.
private struct Heading: View {
    @Environment(\.theme) private var t
    let title: String
    let trailing: String?
    let font: Font
    init(_ title: String, trailing: String?, large: Bool = false, plain: Bool = false) {
        self.title = title; self.trailing = trailing
        font = large ? .headline : plain ? .body : .body.weight(.semibold)
    }
    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .firstTextBaseline) { name; Spacer(); value }
            VStack(alignment: .leading, spacing: 2) { name; value }.frame(maxWidth: .infinity, alignment: .leading)
        }
    }
    private var name: some View { Text(title).font(font) }
    @ViewBuilder private var value: some View {
        if let trailing { Text(trailing).font(.subheadline).foregroundStyle(t.textSecondary) }
    }
}

/// The frame's bar: parts in greys out of a total. The rows next to it say the figures.
private struct Meter: View {
    @Environment(\.theme) private var t
    let parts: [(bytes: Int64, color: Color)]
    let total: Int64

    var body: some View {
        GeometryReader { g in
            let whole = Double(max(total, parts.reduce(0) { $0 + $1.bytes }, 1))
            HStack(spacing: 1) {
                ForEach(parts.indices, id: \.self) { i in
                    parts[i].color.frame(width: g.size.width * Double(parts[i].bytes) / whole)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(t.badge)
            .clipShape(Capsule())
        }
        .frame(height: 6)
        .accessibilityHidden(true)
    }
}

/// Change a limit (0713, 0714). Nothing changes until Save.
private struct LimitCard: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.theme) private var t
    let title: String
    let range: ClosedRange<Int64>
    let stored: Int64
    let fact: (Int64) -> String
    let rule: String
    let save: (Int64) async throws -> Void
    /// nil = not moved.
    @State private var moved: Double?
    @State private var busy = false
    @State private var error: String?

    /// Always inside the range: rounding to whole GB would reach 0 under a range that starts below it.
    private var chosen: Int64 { min(max(moved.map { Int64($0) } ?? stored, range.lowerBound), range.upperBound) }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: Space.md) {
                    Text(size(chosen)).font(.largeTitle.bold()).frame(maxWidth: .infinity)
                        .accessibilityHidden(true)
                    if range.lowerBound < range.upperBound {
                        Slider(value: Binding(get: { Double(chosen) }, set: { moved = ($0 / 1e9).rounded() * 1e9 }),
                               in: Double(range.lowerBound)...Double(range.upperBound)) {
                            Text(title)
                        }
                        .tint(t.text)
                        .accessibilityValue(size(chosen))
                        HStack {
                            Text(size(range.lowerBound))
                            Spacer()
                            Text(size(range.upperBound))
                        }
                        .font(.caption).foregroundStyle(t.textSecondary)
                    }
                    Text(fact(chosen)).font(.subheadline)
                    Text(rule).font(.footnote).foregroundStyle(t.textSecondary)
                    ErrorLine(text: error)
                }
                .padding(Space.lg)
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(busy) }
                ToolbarItem(placement: .confirmationAction) { Button("Save", action: store).disabled(busy) }
            }
        }
        .presentationDetents([.medium, .large])
        .bbSheet(t)
        // A swipe while saving would hide why it failed.
        .interactiveDismissDisabled(busy)
    }

    private func store() {
        busy = true
        error = nil
        Task {
            do {
                try await save(chosen)
                dismiss()
            } catch {
                self.error = error.words
            }
            busy = false
        }
    }
}
