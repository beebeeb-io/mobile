import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import StoreKit
import SwiftUI

public enum PurchaseScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        route == .paywall ? AnyView(PurchaseView()) : nil
    }
}

/// `.paywall`: the plans for an account that has none, else the current plan (0708). A plan billed on the web or bought
/// in another Beebeeb app is never sold a second time, and nothing here leads to a price or a purchase on the web.
private struct PurchaseView: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.purchaseAccess) private var purchase
    @State private var reload = 0
    @State private var opened = false

    var body: some View {
        Group {
            if let purchase {
                LoadView({ try await read(purchase) }) { loaded in
                    if loaded.sell {
                        PlansView(store: purchase.store) { router.dismiss() }
                            .toolbar(.hidden, for: .navigationBar)
                            .navigationBarBackButtonHidden(true)
                    } else {
                        CurrentPlanView(billing: loaded.billing, store: purchase.store) { reload += 1 }
                    }
                }
                .id(reload)
                .onAppear {
                    // Once: a reload keeps what the last purchase said.
                    if !opened { opened = true; purchase.store.opened() }
                }
            } else {
                StatePage(symbol: "exclamationmark.triangle", title: "Plans can't be loaded right now", text: "")
            }
        }
        // Out here, so the loading and failed states have the title and a way out too.
        .navigationTitle("Plan")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { close }
        .toolbar(.hidden, for: .tabBar)
    }

    /// `sell`: the paywall stands alone, without a current plan.
    private func read(_ purchase: PurchaseAccess) async throws -> (billing: Billing, sell: Bool) {
        let answer = try await purchase.billing()
        // Prices only when nobody bills the account; an answer this build does not know is never taken as that.
        guard ["none", "web", "apple", "google_play"].contains(answer.source) else {
            throw DriveError(kind: .other, text: "Your plan could not be checked. Try again.")
        }
        var billing = Billing(source: answer.source, productID: answer.productID, plan: answer.held)
        if let plan = answer.held {
            do {
                billing.blocked = try await purchase.store.blocking(plan)
                billing.canSwitch = billing.blocked == nil && !FirstBuild.on
            } catch {
                // Not known whether this Apple Account pays for it: the plan is shown, and no change is offered.
            }
        }
        // Decided once: a purchase flips `needsPlan` while the paywall still shows "Plan active".
        return (billing, answer.source == "none" && !FirstBuild.on && services.plan?.needsPlan != false)
    }

    /// A back button is there when the screen was pushed; the sheet's own root needs a way out.
    @ToolbarContentBuilder private var close: some ToolbarContent {
        if let top = router.presented.last, top.route == .paywall, top.path.isEmpty {
            ToolbarItem(placement: .cancellationAction) { Button(role: .close) { router.dismiss() } }
        }
    }
}

private struct Billing {
    let source: String
    let productID: String?
    let plan: HeldPlan?
    /// Why the plan cannot be changed on this iPhone (`StoreClient.blocking`).
    var blocked: HeldPlan?
    /// This Apple Account pays for it. On another one a "change" would be a second subscription.
    var canSwitch = false
}

/// The current plan (0708), with what may be done about it here.
private struct CurrentPlanView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var phase
    let billing: Billing
    @ObservedObject var store: StoreClient
    let reload: () -> Void
    /// The plans, over a trial nobody bills.
    @State private var choosing = false
    @State private var manage = false
    /// The app was in the background: the plan may be changed, paid or ended on Apple's page.
    @State private var away = false

    private var paymentFailed: Bool { billing.plan?.paymentFailed == true }

    var body: some View {
        List {
            if let plan = services.plan {
                Section {
                    VStack(spacing: 2) {
                        Text(plan.limit > 0 ? plan.limit.formatted(.byteCount(style: .file)) : plan.name)
                            .font(.largeTitle.bold())
                        Text("\(plan.used.formatted(.byteCount(style: .file))) used")
                            .font(.subheadline).foregroundStyle(t.textSecondary)
                    }
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .accessibilityElement(children: .combine)
                    .listRowBackground(Color.clear)
                }
                .listSectionSpacing(.compact)
                // Nobody bills it, so nothing renews: a trial without a card only ends on that date.
                if billing.source != "none", !paymentFailed, plan.renews != nil || plan.billing != nil {
                    Section {
                        if let renews = plan.renews {
                            LabeledContent("Renews", value: renews.dayText)
                        }
                        if let period = plan.billing {
                            LabeledContent("Billing", value: period == .yearly ? "Yearly" : "Monthly")
                        }
                    }
                }
            }
            if paymentFailed, let name = billing.plan?.name {
                Section { LabeledContent(name.isEmpty ? "Plan" : name, value: "Not active") }
            }
            Section {
                switch billing.source {
                case "apple":
                    // Apple's page lists the subscriptions of every app, its sheet only those of this one.
                    Button("Manage subscription") {
                        if let url = billing.blocked?.manageURL { openURL(url) } else { manage = true }
                    }
                    ForEach(switches, id: \.id) { other in
                        Button { Task { await store.purchase(productID: other.id) } } label: {
                            LabeledContent("Switch to \(other.name)", value: other.price)
                        }
                        .disabled(store.buying != nil || store.restoring || (store.outcome == .pending && !store.askedEarlier))
                    }
                case "none":
                    if !FirstBuild.on { Button("Change plan") { choosing = true } }
                default:
                    // Apple charges for a plan of this app too, next to the one on the web.
                    if store.chargedTwice { Button("Manage subscription") { manage = true } }
                }
                if store.undelivered {
                    Button("Restore Purchases") { Task { await store.restore() } }.disabled(store.buying != nil || store.restoring)
                }
            } footer: {
                VStack(alignment: .leading, spacing: Space.sm) {
                    if let notice = services.plan?.notice { Text(notice) }
                    if FirstBuild.on, billing.source == "none" { Text("This test version doesn't sell plans.") }
                    if billing.source == "web" {
                        Text("Managed on the web. Sign in on the web to change it.")
                    } else if billing.source == "apple" {
                        Text(billing.blocked?.note ?? "Managed by Apple. Change or cancel it in your App Store subscriptions.")
                    } else if billing.source == "google_play" {
                        Text("Managed by Google Play. Change or cancel it in your Google Play subscriptions on an Android device.")
                    }
                    if store.outcome == .pending { Text("Waiting for approval.") }
                    ErrorLine(text: store.outcome == .otherAccount
                        ? "Your Apple Account already has a subscription for a Beebeeb plan that was bought while signed in to another Beebeeb account. Sign in with that account, or change the subscription in your Apple Account."
                        : store.message)
                }
            }
            .tint(.primary)
        }
        .task { try? await services.session.refreshPlan() }
        .task {
            // What Apple took and the server has not: a paid purchase, an approval, a plan next to the one on the web.
            await store.deliverUnfinished()
            guard billing.source == "apple" else { return }
            // The prices of the other plans.
            if billing.canSwitch, store.load != .ready || store.undelivered { await store.load() }
        }
        .manageSubscriptionsSheet(isPresented: $manage)
        .onChange(of: manage) { _, open in if !open { reload() } }
        // Over a trial the open plans show both themselves, and closing them reads the page again.
        .onChange(of: store.delivered) { if !choosing { reload() } }
        // Bought elsewhere since this page opened.
        .onChange(of: store.held) { _, held in if !choosing, held != nil, held != billing.blocked { reload() } }
        .onChange(of: phase) { _, now in
            if now == .background { away = true }
            if now == .active, away, !choosing { away = false; reload() }
        }
        .sheet(isPresented: $choosing, onDismiss: reload) {
            PlansView(store: store) { choosing = false }
        }
    }

    /// The other plans of the same period, inside the subscription this Apple Account pays for, as in Pass.
    private var switches: [(id: String, name: String, price: String)] {
        guard billing.canSwitch, let period = store.offers.plans.flatMap(\.periods).first(where: { $0.productID == billing.productID })?.period
        else { return [] }
        return store.offers.plans.filter { plan in !plan.periods.contains { $0.productID == billing.productID } }
            .sorted { $0.sortOrder < $1.sortOrder }
            .compactMap { plan in
                guard let other = plan.periods.first(where: { $0.period == period }), let price = other.displayPrice else { return nil }
                return (other.productID, plan.name, "\(price) \(period == "yearly" ? "per year" : "per month")")
            }
    }
}

/// The package's `PaywallView`, as Pass shows it.
private struct PlansView: View {
    let store: StoreClient
    /// Close and Done are the same button in the package's view.
    let close: () -> Void
    @State private var askSignOut = false
    @Environment(\.scenePhase) private var phase
    /// The app was in the background: the App Store may have another Apple Account since.
    @State private var away = false

    var body: some View {
        AccountKitThemed {
            PaywallView(store: store, onClose: close, onSignInElsewhere: { askSignOut = true })
        }
        // A purchase or an approval that came while no plans were open goes to the server now.
        .task { store.held = nil; await store.load(); await store.deliverUnfinished() }
        // Back from Apple's page: the payment may be fixed, or the plan ended.
        .onChange(of: phase) { _, now in
            if now == .background { away = true }
            guard now == .active else { return }
            let other = away && store.outcome == .otherAccount
            away = false
            if other { store.clearOutcome() }
            if other || store.held != nil { Task { await store.load() } }
        }
        .signOutQuestion($askSignOut)
    }
}
