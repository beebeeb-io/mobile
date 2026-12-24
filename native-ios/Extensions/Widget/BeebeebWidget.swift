import ActivityKit
import SwiftUI
import WidgetKit

// What the app writes into the app group: widget-data.json (storage) and backup-status.json (the backup engine).
// Signing out removes both. The storage file is what says someone is signed in.

struct StorageData: Codable {
    var storageUsed: Int64
    var storageTotal: Int64
}

struct BackupStatusData: Codable {
    var total: Int
    var completed: Int
    var failed: Int
    var state: String
    var lastBackupAt: String?

    var fraction: Double { total > 0 ? min(1, max(0, Double(completed) / Double(total))) : 0 }
    var lastBackup: Date? {
        guard let lastBackupAt else { return nil }
        return (try? Date(lastBackupAt, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true)))
            ?? (try? Date(lastBackupAt, strategy: .iso8601))
    }
}

/// The same type as in the backup engine (NativeBackupEngine.swift); ActivityKit matches them by name and shape.
struct BeebeebBackupActivityAttributes: ActivityAttributes {
    public struct ContentState: Codable, Hashable {
        var total: Int
        var completed: Int
        var pending: Int
        var waitingToEncrypt: Int
        var encryptedPendingUpload: Int
        var uploading: Int
        var failed: Int
        var state: String
        var reason: String
        var updatedAt: Date
    }

    var startedAt: Date
}

private let amber = Color(red: 0.96, green: 0.72, blue: 0.0)
private let backupLink = URL(string: "beebeeb://settings/backups")!
private func percent(_ fraction: Double) -> String { "\(Int(fraction * 100))%" }
private func failedTitle(_ count: Int) -> String { count == 1 ? "1 item failed" : "\(count) items failed" }

// MARK: - What a widget says

/// One block of a widget: a title, what is under it, a bar, and where a tap goes.
struct Part {
    var title: String
    var caption: String
    var fraction: Double?
    var link: URL
    var inline: String
}

private func bytes(_ count: Int64) -> String { count.formatted(.byteCount(style: .file)) }

private func when(_ date: Date) -> String {
    let time = date.formatted(date: .omitted, time: .shortened)
    if Calendar.current.isDateInToday(date) { return "Today, \(time)" }
    if Calendar.current.isDateInYesterday(date) { return "Yesterday, \(time)" }
    return "\(date.formatted(.dateTime.day().month())), \(time)"
}

struct BeebeebEntry: TimelineEntry {
    let date: Date
    var storage: StorageData?
    var backup: BackupStatusData?

    static let signedOut = Part(title: "Open Beebeeb Drive", caption: "to sign in", link: URL(string: "beebeeb://")!,
                                inline: "Open Beebeeb Drive to sign in")

    var signedIn: Bool { storage != nil }
    var full: Bool { storage.map { $0.storageTotal > 0 && $0.storageUsed >= $0.storageTotal } ?? false }

    func storagePart(wide: Bool) -> Part? {
        guard let storage, storage.storageTotal > 0 else { return nil }
        let total = bytes(storage.storageTotal)
        return Part(title: bytes(storage.storageUsed), caption: wide ? "of \(total) used" : "of \(total)",
                    fraction: min(1, Double(storage.storageUsed) / Double(storage.storageTotal)),
                    link: URL(string: "beebeeb://settings/storage")!, inline: "\(bytes(storage.storageUsed)) of \(total)")
    }

    var backupPart: Part? {
        if full {
            return Part(title: "Storage full", caption: "Backups are paused",
                        link: URL(string: "beebeeb://settings/storage")!, inline: "Storage full")
        }
        guard let backup else { return nil }
        let count = "\(backup.completed) of \(backup.total)"
        func part(_ title: String, _ caption: String, bar: Bool = true) -> Part {
            Part(title: title, caption: caption, fraction: bar ? backup.fraction : nil, link: backupLink,
                 inline: bar ? "\(title) · \(percent(backup.fraction))" : title)
        }
        switch backup.state {
        case "needsAttention", "failed":
            guard backup.failed > 0 else { return part("Needs attention", "Open Beebeeb Drive to view", bar: false) }
            var failed = part(failedTitle(backup.failed), "Open Beebeeb Drive to view", bar: false)
            failed.link = URL(string: "beebeeb://settings/backups/failed")!
            return failed
        case "waitingForAppOpen", "needsAppOpen":
            var open = part("Open Beebeeb Drive", "to continue backing up", bar: false)
            open.inline = "Open Beebeeb Drive to continue"
            return open
        case "waitingForWifi": return part("Waiting", "for Wi-Fi · \(count)")
        case "paused", "pausedByUser": return part("Paused", "\(count) photos")
        case "preparing", "encrypting", "uploading", "running": return part("Backing up", "\(count) photos")
        case "complete": return part("Backed up", backup.lastBackup.map(when) ?? "\(backup.total) photos")
        case "idle" where backup.completed < backup.total: return part("Backup ready", "\(count) photos")
        default: return nil
        }
    }

    /// Storage, or the backup while it has something to say. "Backed up" stays for an hour after a run.
    var small: Part? {
        let finished = backup?.state == "complete" && !full
        let fresh = backup?.lastBackup.map { date.timeIntervalSince($0) < 3600 } ?? false
        if finished && !fresh { return storagePart(wide: false) ?? backupPart }
        return backupPart ?? storagePart(wide: false)
    }

    /// The Lock Screen: the backup percentage, or storage when nothing is running.
    var accessory: Part? {
        if backup?.state == "complete" && !full { return storagePart(wide: false) ?? backupPart }
        return backupPart ?? storagePart(wide: false)
    }
}

struct Provider: TimelineProvider {
    func placeholder(in context: Context) -> BeebeebEntry {
        BeebeebEntry(date: .now, storage: StorageData(storageUsed: 240_000_000_000, storageTotal: 1_000_000_000_000))
    }

    func getSnapshot(in context: Context, completion: @escaping (BeebeebEntry) -> Void) {
        completion(context.isPreview ? placeholder(in: context) : load())
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<BeebeebEntry>) -> Void) {
        let now = load()
        var entries = [now]
        // The moment "Backed up" gives way to storage.
        if let done = now.backup?.lastBackup?.addingTimeInterval(3600), done > now.date {
            entries.append(BeebeebEntry(date: done, storage: now.storage, backup: now.backup))
        }
        completion(Timeline(entries: entries, policy: .after(now.date.addingTimeInterval(15 * 60))))
    }

    private func load() -> BeebeebEntry {
        var entry = BeebeebEntry(date: .now)
        guard let group = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.io.beebeeb.shared") else { return entry }
        func read<T: Decodable>(_ name: String) -> T? {
            (try? Data(contentsOf: group.appendingPathComponent(name))).flatMap { try? JSONDecoder().decode(T.self, from: $0) }
        }
        entry.storage = read("widget-data.json")
        entry.backup = read("backup-status.json")
        return entry
    }
}

// MARK: - Home and Lock Screen

private struct PartView: View {
    let part: Part

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(part.title).font(.headline).lineLimit(2).minimumScaleFactor(0.7)
            if let fraction = part.fraction {
                ProgressView(value: fraction).tint(.primary).accessibilityHidden(true)
            }
            Text(part.caption).font(.caption).foregroundStyle(.secondary).lineLimit(2).minimumScaleFactor(0.7)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}

private struct Brand: View {
    var body: some View {
        HStack(spacing: 6) {
            Text(verbatim: "b")
                .font(.system(size: 14, weight: .heavy))
                .foregroundStyle(.black)
                .frame(width: 20, height: 20)
                .background(amber, in: RoundedRectangle(cornerRadius: 5, style: .continuous))
                .widgetAccentable()
            Text("Beebeeb Drive").font(.system(size: 13, weight: .semibold))
        }
        .accessibilityHidden(true)
    }
}

struct BeebeebWidgetView: View {
    let entry: BeebeebEntry
    @Environment(\.widgetFamily) private var family
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        switch family {
        case .accessoryInline:
            Text(entry.signedIn ? entry.accessory?.inline ?? "Beebeeb Drive" : BeebeebEntry.signedOut.inline)
                .widgetURL(link(entry.accessory))
                .containerBackground(.clear, for: .widget)
        case .accessoryCircular:
            circle.widgetURL(link(entry.accessory)).containerBackground(.clear, for: .widget)
        case .systemMedium:
            home { medium }.widgetURL(link(entry.small))
        default:
            home { PartView(part: (entry.signedIn ? entry.small : nil) ?? fallback) }.widgetURL(link(entry.small))
        }
    }

    private var fallback: Part {
        entry.signedIn ? Part(title: "Open Beebeeb Drive", caption: "", link: BeebeebEntry.signedOut.link, inline: "Beebeeb Drive") : BeebeebEntry.signedOut
    }

    private func link(_ part: Part?) -> URL { (entry.signedIn ? part?.link : nil) ?? BeebeebEntry.signedOut.link }

    private func home(@ViewBuilder content: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            if !typeSize.isAccessibilitySize {
                Brand()
                Spacer(minLength: 0)
            }
            content()
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .containerBackground(Color(.secondarySystemGroupedBackground), for: .widget)
    }

    @ViewBuilder private var medium: some View {
        let parts = entry.signedIn ? [entry.storagePart(wide: true), entry.backupPart].compactMap { $0 } : []
        if parts.isEmpty {
            PartView(part: fallback)
        } else {
            HStack(alignment: .top, spacing: 18) {
                ForEach(parts, id: \.title) { part in
                    Link(destination: part.link) { PartView(part: part) }
                }
            }
        }
    }

    @ViewBuilder private var circle: some View {
        if entry.signedIn, let fraction = entry.accessory?.fraction {
            Gauge(value: fraction) { Text("Beebeeb Drive") } currentValueLabel: { Text(percent(fraction)) }
                .gaugeStyle(.accessoryCircularCapacity)
                .accessibilityLabel(entry.accessory?.inline ?? "Beebeeb Drive")
        } else {
            ZStack {
                AccessoryWidgetBackground()
                Image(systemName: "lock.fill")
            }
            .accessibilityLabel(entry.signedIn ? entry.accessory?.inline ?? "Beebeeb Drive" : BeebeebEntry.signedOut.inline)
        }
    }
}

struct BeebeebStorageWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "io.beebeeb.widget.storage", provider: Provider()) { entry in
            BeebeebWidgetView(entry: entry)
        }
        .configurationDisplayName("Beebeeb Drive")
        .description("Storage and backup progress.")
        .supportedFamilies([.systemSmall, .systemMedium, .accessoryCircular, .accessoryInline])
    }
}

// MARK: - Live Activity

private extension BeebeebBackupActivityAttributes.ContentState {
    var fraction: Double { total > 0 ? min(1, max(0, Double(completed) / Double(total))) : 0 }

    var line: String {
        switch state {
        case "waitingForAppOpen", "needsAppOpen": "Open Beebeeb Drive to continue backing up"
        case "waitingForWifi": "Waiting for Wi-Fi · \(completed) of \(total)"
        case "paused", "pausedByUser": "Paused · \(completed) of \(total) photos"
        case "needsAttention" where failed > 0, "failed" where failed > 0: failedTitle(failed)
        default: "\(completed) of \(total) photos backed up"
        }
    }
}

struct BeebeebBackupActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: BeebeebBackupActivityAttributes.self) { context in
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text("Beebeeb Drive")
                    Spacer()
                    Text(percent(context.state.fraction)).monospacedDigit()
                }
                .font(.footnote.weight(.semibold))
                ProgressView(value: context.state.fraction).tint(.primary).accessibilityHidden(true)
                Text(context.state.line).font(.caption).foregroundStyle(.secondary)
            }
            .dynamicTypeSize(...DynamicTypeSize.accessibility1)
            .padding()
            .accessibilityElement(children: .combine)
            .activityBackgroundTint(Color(.secondarySystemGroupedBackground))
            .widgetURL(backupLink)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    Label {
                        Text("Backup")
                    } icon: {
                        Image(systemName: "lock.fill").foregroundStyle(amber)
                    }
                    .font(.footnote.weight(.semibold))
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Text(percent(context.state.fraction)).font(.footnote.weight(.semibold)).monospacedDigit()
                }
                DynamicIslandExpandedRegion(.bottom) {
                    VStack(alignment: .leading, spacing: 6) {
                        ProgressView(value: context.state.fraction).tint(amber).accessibilityHidden(true)
                        Text(context.state.line).font(.caption).foregroundStyle(.secondary)
                    }
                    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                }
            } compactLeading: {
                Image(systemName: "lock.fill").foregroundStyle(amber).accessibilityLabel("Beebeeb Drive backup")
            } compactTrailing: {
                Text(percent(context.state.fraction)).font(.caption.weight(.semibold)).monospacedDigit()
            } minimal: {
                Image(systemName: "lock.fill").foregroundStyle(amber).accessibilityLabel("Beebeeb Drive backup, \(percent(context.state.fraction))")
            }
            .widgetURL(backupLink)
        }
    }
}

@main
struct BeebeebWidgetBundle: WidgetBundle {
    var body: some Widget {
        BeebeebStorageWidget()
        BeebeebBackupActivityWidget()
    }
}
