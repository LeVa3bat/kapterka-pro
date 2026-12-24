package com.example.ui.components

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.example.data.license.FighterLicenseStatus
import kotlinx.coroutines.delay

private const val REMINDER_PREFS = "kapterka_reminders"
private const val KEY_LAST_DAY = "trial_last_day_shown"
private const val KEY_EXPIRED = "trial_expired_shown"
private const val KEY_PRO_EXPIRING_FOR = "pro_expiring_for"
private const val KEY_PRO_EXPIRED_FOR = "pro_expired_for"

/**
 * One-time in-app reminders:
 * - paid PRO expiring within 3 days (keyed by expiry date so renewals remind again)
 * - paid PRO expired (distinct copy reassuring all data is saved)
 * - 14-day demo last day / expired
 */
@Composable
fun TrialReminderDialog(
    licenseStatus: FighterLicenseStatus,
    isProActive: Boolean,
    onOpenPayment: () -> Unit
) {
    val context = LocalContext.current
    var kind by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(
        licenseStatus.isProActive,
        licenseStatus.daysRemaining,
        licenseStatus.expiresAtDateFormatted,
        licenseStatus.hasExpiredProLicense,
        licenseStatus.lastExpiredAtMillis,
        licenseStatus.isDemoActive,
        licenseStatus.demoDaysLeft,
        isProActive
    ) {
        delay(1500)
        val prefs = context.getSharedPreferences(REMINDER_PREFS, Context.MODE_PRIVATE)
        val activePro = isProActive || licenseStatus.isProActive

        if (activePro) {
            val daysLeft = licenseStatus.daysRemaining
            val expiryMarker = licenseStatus.expiresAtDateFormatted.hashCode().toLong()
            if (daysLeft in 1..3 && expiryMarker != 0L && prefs.getLong(KEY_PRO_EXPIRING_FOR, 0L) != expiryMarker) {
                prefs.edit().putLong(KEY_PRO_EXPIRING_FOR, expiryMarker).apply()
                kind = "pro_expiring"
            }
            return@LaunchedEffect
        }

        if (licenseStatus.hasExpiredProLicense) {
            val expiredMarker = licenseStatus.lastExpiredAtMillis
            if (expiredMarker > 0L && prefs.getLong(KEY_PRO_EXPIRED_FOR, 0L) != expiredMarker) {
                prefs.edit().putLong(KEY_PRO_EXPIRED_FOR, expiredMarker).apply()
                kind = "pro_expired"
            }
            return@LaunchedEffect
        }

        val expired = !licenseStatus.isDemoActive
        val lastDay = licenseStatus.isDemoActive && licenseStatus.demoDaysLeft <= 1
        when {
            expired && !prefs.getBoolean(KEY_EXPIRED, false) -> {
                prefs.edit().putBoolean(KEY_EXPIRED, true).putBoolean(KEY_LAST_DAY, true).apply()
                kind = "expired"
            }
            lastDay && !prefs.getBoolean(KEY_LAST_DAY, false) -> {
                prefs.edit().putBoolean(KEY_LAST_DAY, true).apply()
                kind = "last_day"
            }
        }
    }

    val current = kind ?: return
    val (title, text, action) = when (current) {
        "pro_expiring" -> Triple(
            "Лицензия PRO заканчивается",
            "Осталось ${licenseStatus.daysRemaining} дн. При продлении оплаченные дни суммируются, а данные остаются на месте. Тарифы от 290 ₽ без автосписаний.",
            "Продлить PRO"
        )
        "pro_expired" -> Triple(
            "Срок лицензии PRO истёк",
            "Все ваши склады, остатки и история сохранены на телефоне. Базовый режим работает бесплатно (1 склад, до 15 позиций). Продлите PRO от 290 ₽, чтобы вернуть облако и Excel.",
            "Продлить PRO"
        )
        "expired" -> Triple(
            "14-дневный демо-период завершён",
            "Остатки и история сохранены. Бесплатно доступны 1 основной склад и до 15 активных позиций без облачной синхронизации. Для безлимита, отчётов Excel и второго телефона нужен PRO (от 290 ₽).",
            "Активировать PRO"
        )
        else -> Triple(
            "Демо-период заканчивается",
            "Осталось меньше суток из 14 бесплатных дней. После окончания включится бесплатный базовый режим (1 склад, до 15 позиций) без облака и Excel. Оформите PRO от 290 ₽ заранее.",
            "Выбрать тариф PRO"
        )
    }
    AlertDialog(
        onDismissRequest = { kind = null },
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = { kind = null; onOpenPayment() }) { Text(action) } },
        dismissButton = { TextButton(onClick = { kind = null }) { Text("Позже") } }
    )
}
