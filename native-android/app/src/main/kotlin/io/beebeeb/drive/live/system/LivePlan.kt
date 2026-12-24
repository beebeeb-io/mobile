package io.beebeeb.drive.live.system

import io.beebeeb.drive.core.PlanInfo
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import org.json.JSONObject
import uniffi.beebeeb_uniffi.AuthHttpRequest
import uniffi.beebeeb_uniffi.planAnswer
import java.time.OffsetDateTime

/** What the account may do (core reads the server's answer) and how much it uses. Kotlin form of the iPhone's LivePlan. */
internal class LivePlan(private val c: LiveContext) {
    private suspend fun read(path: String) =
        c.send(AuthHttpRequest(method = "GET", path = path, bodyJson = null, needsSession = true, confirmToken = null))

    /** The trial, where the plan was bought and what is deleted when, as the account package reads them. */
    suspend fun refreshAccountPlan() {
        val user = c.userId ?: return
        val plan = c.account.plan()
        if (c.userId == user) DriveLive.setAccountPlan(plan)
    }

    suspend fun refresh() {
        val user = c.userId ?: return
        val document = read("/api/v1/onboarding")
        val subscription = read("/api/v1/billing/subscription")
        if (subscription.status.toInt() !in 200..299) throw DriveErrors.of(subscription)
        val usage = c.core { c.client.files().storageUsage() }
        val billed = planAnswer(null, subscription.bodyJson)
        // A document that could not be read this time leaves the last answer standing, so it locks nobody out.
        val rights = when (document.status.toInt()) {
            200 -> planAnswer(document.bodyJson, subscription.bodyJson)
            404, 405 -> billed
            else -> null
        }
        val names = mapOf("none" to "No plan", "personal" to "Basic", "data_hoarder" to "Business")
        val body = runCatching { JSONObject(subscription.bodyJson) }.getOrNull()
        val renewing = body?.optString("status") in setOf("active", "trialing") && body?.opt("canceled_at") !is String
        val end = (body?.opt("current_period_end") as? String)?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }
        val cycle = when (body?.opt("billing_cycle")) {
            "monthly" -> PlanInfo.Billing.Monthly
            "yearly", "annual" -> PlanInfo.Billing.Yearly
            else -> null
        }
        if (c.userId != user) return
        val old = DriveLive.plan.value
        DriveLive.setPlan(
            PlanInfo(
                name = billed?.planName ?: names[usage.planName] ?: usage.planName.replaceFirstChar { it.uppercase() },
                used = usage.usedBytes,
                limit = usage.limitBytes,
                mayUpload = rights?.mayUpload ?: old?.mayUpload ?: true,
                readOnly = rights?.readOnly ?: old?.readOnly ?: false,
                needsPlan = rights?.needsPlan ?: old?.needsPlan ?: false,
                notice = if (rights != null) rights.reason else old?.notice,
                renews = if (renewing) end else null,
                billing = if (renewing) cycle else null,
            ),
        )
    }
}
