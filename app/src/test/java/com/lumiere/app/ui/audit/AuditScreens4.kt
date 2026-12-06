package com.lumiere.app.ui.audit

import androidx.compose.runtime.remember
import com.lumiere.app.data.AuthState
import com.lumiere.app.data.CodeDelivery
import com.lumiere.app.ui.auth.LoginScreen
import com.lumiere.app.ui.browse.AddChatsViewModel
import com.lumiere.app.ui.browse.AddChatsScreen
import com.lumiere.app.ui.connect.ProxyScreen
import com.lumiere.app.ui.onboarding.NotificationsStepScreen
import com.lumiere.app.ui.onboarding.StepOf
import com.lumiere.app.ui.onboarding.SupportStepScreen

/** First run: sign in, the notification and support steps, Add chats, the proxy page. */
internal fun auditScreens4(): List<AuditScreen> = buildList {
    fun login(name: String, state: AuthState, error: String? = null) =
        add(AuditScreen(name) { LoginScreen(state = state, onSubmitPassword = {}, submitError = error) })
    login("login-phone", AuthState.Phone())
    login("login-phone-wrong", AuthState.Phone(wrong = true), error = "That number is not valid.")
    login("login-code", AuthState.Code(phoneNumber = "+39 000 000 0000", delivery = CodeDelivery.Sms, length = 5, timeout = 45, canResend = true))
    login("login-code-wrong", AuthState.Code(phoneNumber = "+39 000 000 0000", wrong = true, delivery = CodeDelivery.TelegramApp, length = 5), error = "Wrong code")
    login("login-qr", AuthState.Qr("tg://login?token=AAAAAAAAAAAAAAAA"))
    login("login-password", AuthState.Password(hint = "your first pet", recoveryEmail = "a***@example.com"))

    add(AuditScreen("step-notifications") { NotificationsStepScreen(settingsRoute = false, onAllow = {}, onOpenSettings = {}, onSkip = {}, position = StepOf(1, 2)) })
    add(AuditScreen("step-notifications-settings") { NotificationsStepScreen(settingsRoute = true, onAllow = {}, onOpenSettings = {}, onSkip = {}, position = StepOf(1, 2)) })
    add(AuditScreen("step-support") { SupportStepScreen(onOpenPage = {}, onSkip = {}, position = StepOf(2, 2)) })

    add(AuditScreen("add-chats") {
        val model = remember { AddChatsViewModel(write = {}) }
        AddChatsScreen(chats = bigChatsForAudit, listComplete = true, starred = setOf(1L), model = model, onClose = {})
    })
    add(AuditScreen("proxy") { ProxyScreen(onClose = {}) })
}

internal val bigChatsForAudit = listOf(
    com.lumiere.app.data.ChatSummary(1, "Harbour Lights fans", null, 0, com.lumiere.app.data.ChatKind.Group, unreadCount = 12, isPinned = true),
    com.lumiere.app.data.ChatSummary(2, "Weekend Club", null, 0, com.lumiere.app.data.ChatKind.Channel),
    com.lumiere.app.data.ChatSummary(3, "Harbour photos and a very long channel name that should not fit on one line", null, 0, com.lumiere.app.data.ChatKind.Channel, isMuted = true),
    com.lumiere.app.data.ChatSummary(4, "Asha Rao", null, 0, com.lumiere.app.data.ChatKind.Direct),
    com.lumiere.app.data.ChatSummary(5, "Saved Messages", null, 0, com.lumiere.app.data.ChatKind.Saved),
    com.lumiere.app.data.ChatSummary(6, "Mountain railway", null, 0, com.lumiere.app.data.ChatKind.Group),
)
