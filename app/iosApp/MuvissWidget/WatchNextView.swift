import SwiftUI
import UIKit
import WidgetKit
import Shared

/// The widget's colours, read from `MuvissPalette` through `IosWidgetPalette`
/// (app/shared), so this file carries no literals and cannot drift from the
/// app or from the Android widget. Each colour follows the system appearance:
/// the dynamic `UIColor` asks the trait collection WidgetKit hands it, which is
/// how a widget follows light and dark mode.
enum MuvissWidgetColors {
    static let background = role(IosWidgetPalette.shared.BACKGROUND)
    static let surface = role(IosWidgetPalette.shared.SURFACE)
    static let onSurface = role(IosWidgetPalette.shared.ON_SURFACE)
    static let onSurfaceVariant = role(IosWidgetPalette.shared.ON_SURFACE_VARIANT)
    static let primary = role(IosWidgetPalette.shared.PRIMARY)
    static let onPrimary = role(IosWidgetPalette.shared.ON_PRIMARY)

    private static func role(_ name: String) -> Color {
        Color(uiColor: UIColor { traits in
            let argb = UInt32(bitPattern: IosWidgetBridge.shared.colorArgb(
                role: name,
                dark: traits.userInterfaceStyle == .dark
            ))
            return UIColor(
                red: CGFloat((argb >> 16) & 0xFF) / 255,
                green: CGFloat((argb >> 8) & 0xFF) / 255,
                blue: CGFloat(argb & 0xFF) / 255,
                alpha: CGFloat((argb >> 24) & 0xFF) / 255
            )
        })
    }
}

struct WatchNextView: View {
    let entry: WatchNextEntry

    var body: some View {
        if entry.rows.isEmpty {
            // Nothing in progress is the Pick Session's job (EPIC 51, #700): the whole empty state opens it.
            EmptyStateView(
                title: "Nothing in progress",
                message: "Start watching something and it will show up here.",
                opensNextPick: true
            )
        } else if entry.rows.allSatisfy({ $0.episodeId == nil && !$0.catalogLoaded }) && entry.justTicked == nil {
            // The upgrade case ADR 0015 accepts: titles are in progress but
            // their catalogs have not arrived, so no episode can be named.
            // A loaded catalog with only specials left never reaches here: that
            // row has catalogLoaded set, so it is not "not arrived" (#842).
            EmptyStateView(
                title: "Open Muviss once",
                message: "Episode details are downloaded the first time you open the app."
            )
        } else {
            VStack(alignment: .leading, spacing: 8) {
                ForEach(entry.rows, id: \.mediaId) { row in
                    WatchNextRowView(row: row, justTicked: entry.justTicked)
                }
            }
        }
    }
}

/// `message` rather than `body`: a stored `body` property would collide with
/// SwiftUI's own `var body: some View`.
///
/// `opensNextPick` makes the whole state a link to the Pick Session, with a
/// visible "What's next?" that says so. The URL comes from `IosWidgetBridge`,
/// which owns the scheme, so this file names no link of its own.
private struct EmptyStateView: View {
    let title: LocalizedStringKey
    let message: LocalizedStringKey
    var opensNextPick: Bool = false

    var body: some View {
        VStack(spacing: 4) {
            Text(title)
                .font(.headline)
                .foregroundStyle(MuvissWidgetColors.onSurface)
            Text(message)
                .font(.caption)
                .multilineTextAlignment(.center)
                .foregroundStyle(MuvissWidgetColors.onSurfaceVariant)
            if opensNextPick {
                Text("What's next?")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(MuvissWidgetColors.onPrimary)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(MuvissWidgetColors.primary, in: Capsule())
                    .padding(.top, 6)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .widgetURL(opensNextPick ? URL(string: IosWidgetBridge.shared.nextPickUrl) : nil)
    }
}

private struct WatchNextRowView: View {
    let row: IosWidgetRow
    let justTicked: String?
    @Environment(\.widgetFamily) private var family

    /// Matched on the show rather than the episode: by the time the widget
    /// redraws, the ticked episode is no longer this row's next one.
    private var isJustTicked: Bool {
        guard let justTicked else { return false }
        return justTicked.hasPrefix(row.mediaId + "/")
    }

    /// Opens the title. Small shows one row, so one `widgetURL` on it is the whole tap target there. Medium and
    /// large show several rows, and WidgetKit leaves multiple `widgetURL`s in one widget undefined, so each row's
    /// title area is a `Link` instead; the tick and Undo buttons stay outside it.
    private var titleURL: URL? { URL(string: "muviss://title/\(row.mediaId)") }

    private var info: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(row.title)
                .font(.subheadline.weight(.medium))
                .lineLimit(1)
                .foregroundStyle(MuvissWidgetColors.onSurface)
            Text(subtitle)
                .font(.caption)
                .lineLimit(1)
                .foregroundStyle(MuvissWidgetColors.onSurfaceVariant)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
    }

    var body: some View {
        HStack(spacing: 8) {
            if let url = titleURL, family != .systemSmall {
                Link(destination: url) { info }
            } else {
                info
            }
            action
        }
        .padding(10)
        .background(MuvissWidgetColors.surface, in: RoundedRectangle(cornerRadius: 12))
        .widgetURL(family == .systemSmall ? titleURL : nil)
    }

    private var subtitle: String {
        if isJustTicked {
            // Names the episode the tick wrote, not the one the row now points at.
            if let ticked = justTicked, let label = IosWidgetBridge.shared.tickedLabel(episodeId: ticked) {
                return String(localized: "Marked \(label) ✓")
            }
            return String(localized: "Marked seen")
        }
        if row.specialsLeft { return String(localized: "Specials left to watch") }
        guard let label = row.episodeLabel else { return String(localized: "Open to load episodes") }
        guard let name = row.episodeName else { return label }
        return "\(label) · \(name)"
    }

    @ViewBuilder
    private var action: some View {
        if isJustTicked, let ticked = justTicked {
            Button(intent: UndoTickIntent(episodeId: ticked)) { pill("Undo") }
                .buttonStyle(.plain)
        } else if let episodeId = row.episodeId {
            Button(intent: TickEpisodeIntent(episodeId: episodeId)) { pill("Seen") }
                .buttonStyle(.plain)
        }
    }

    private func pill(_ label: LocalizedStringKey) -> some View {
        Text(label)
            .font(.caption.weight(.medium))
            .foregroundStyle(MuvissWidgetColors.onPrimary)
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(MuvissWidgetColors.primary, in: Capsule())
    }
}
