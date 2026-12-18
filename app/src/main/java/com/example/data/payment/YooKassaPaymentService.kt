package com.example.data.payment

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

enum class ProPlanOption(
    val days: Int,
    val priceRubles: Int,
    val title: String,
    val badge: String = ""
) {
    DAYS_30(30, 490, "30 дней"),
    DAYS_90(90, 1190, "90 дней", "−19%"),
    DAYS_365(365, 3490, "365 дней", "−41%");

    companion object {
        fun fromDays(days: Int): ProPlanOption =
            values().firstOrNull { it.days == days } ?: DAYS_30
    }
}

data class YooKassaConfig(
    val shopId: String = "",
    val secretKey: String = "",
    val isTestMode: Boolean = false,
    val priceRubles: Int = 490
)

data class PaymentInitResult(
    val success: Boolean,
    val paymentId: String = "",
    val confirmationUrl: String = "",
    val errorMessage: String? = null
)

data class PaymentVerificationResult(
    val success: Boolean,
    val paid: Boolean = false,
    val status: String = "unknown",
    val licenseKey: String = "",
    val expiresAt: Long = 0L,
    val errorMessage: String? = null
) {
    fun isReadyForActivation(nowMillis: Long = System.currentTimeMillis()): Boolean =
        success && paid &&
            licenseKey.matches(Regex("^KAPT-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}$")) &&
            expiresAt > nowMillis
}

/**
 * Future-safe payment client.
 *
 * YooKassa credentials never belong in the APK. Android talks only to the
 * Kapterka payment backend, which creates/verifies the payment and issues the
 * authoritative license.
 */
class YooKassaPaymentService(private val context: Context) {
    private val tag = "YooKassaService"
    private val prefsName = "yookassa_settings_prefs"

    companion object {
        const val DIRECT_PAYMENT_URL = "https://yookassa.ru/my/i/apiQMG65ZHIE/l"
        private const val DEFAULT_PRICE_RUBLES = 490

        internal fun isSafePaymentConfirmationUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (!trimmed.startsWith("https://")) return false
            return try {
                val parsed = URL(trimmed)
                val host = parsed.host.lowercase()
                parsed.protocol.equals("https", ignoreCase = true) && (
                    host == "yookassa.ru" || host.endsWith(".yookassa.ru") ||
                        host == "yoomoney.ru" || host.endsWith(".yoomoney.ru")
                    )
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun backendBaseUrl(): String =
        BuildConfig.PAYMENT_API_URL.trim().trimEnd('/')

    fun getConfig(): YooKassaConfig {
        val sp = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        return YooKassaConfig(
            priceRubles = sp.getInt("price_rubles", DEFAULT_PRICE_RUBLES)
        )
    }

    /**
     * Retained only for source compatibility with the old developer UI.
     * Secret material is deliberately ignored and removed instead of stored.
     */
    fun saveConfig(
        shopId: String,
        secretKey: String,
        isTestMode: Boolean,
        priceRubles: Int = DEFAULT_PRICE_RUBLES
    ) {
        @Suppress("UNUSED_VARIABLE")
        val ignoredLegacyValues = Triple(shopId, secretKey, isTestMode)
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .remove("shop_id")
            .remove("secret_key")
            .remove("is_test_mode")
            .putInt("price_rubles", priceRubles.coerceAtLeast(1))
            .apply()
    }

    suspend fun createPayment(
        fighterCallsign: String,
        fighterEmail: String,
        returnUrl: String = "${BuildConfig.PAYMENT_CALLBACK_SCHEME}://payment_success",
        fighterId: String = "",
        planDays: Int = 30
    ): PaymentInitResult = withContext(Dispatchers.IO) {
        if (backendBaseUrl().isBlank()) {
            return@withContext PaymentInitResult(
                success = false,
                errorMessage = "Сервер оплаты пока не настроен для этой тестовой сборки."
            )
        }

        val plan = ProPlanOption.fromDays(planDays)
        try {
            val response = requestBackend(
                action = "create",
                payload = JSONObject().apply {
                    put("callsign", fighterCallsign)
                    put("email", fighterEmail.trim())
                    put("fighter_id", fighterId.trim())
                    put("plan_days", plan.days)
                    put("return_url", returnUrl)
                    put("idempotence_key", UUID.randomUUID().toString())
                }
            )
            val ok = response.optBoolean("ok", false)
            val paymentId = response.optString("payment_id")
            val confirmationUrl = response.optString("confirmation_url")

            if (ok && paymentId.isNotBlank() && isSafePaymentConfirmationUrl(confirmationUrl)) {
                PaymentInitResult(
                    success = true,
                    paymentId = paymentId,
                    confirmationUrl = confirmationUrl
                )
            } else {
                PaymentInitResult(
                    success = false,
                    errorMessage = backendErrorMessage(response)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Payment backend create error", e)
            PaymentInitResult(
                success = false,
                errorMessage = "Не удалось связаться с сервером оплаты. Попробуйте позже."
            )
        }
    }

    fun openPaymentUrl(confirmationUrl: String): Boolean {
        return try {
            if (!isSafePaymentConfirmationUrl(confirmationUrl)) {
                Log.e(tag, "Blocked untrusted payment URL")
                return false
            }
            val uri = Uri.parse(confirmationUrl.trim())
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
            true
        } catch (e: Throwable) {
            Log.e(tag, "Error opening payment link", e)
            false
        }
    }

    suspend fun verifyPaymentLicense(
        paymentId: String,
        fighterId: String = ""
    ): PaymentVerificationResult = withContext(Dispatchers.IO) {
        if (paymentId.isBlank()) {
            return@withContext PaymentVerificationResult(
                success = false,
                errorMessage = "Счёт на оплату не найден."
            )
        }
        if (!paymentId.matches(Regex("^[A-Za-z0-9_-]{6,100}$"))) {
            return@withContext PaymentVerificationResult(
                success = false,
                errorMessage = "Некорректный идентификатор платежа."
            )
        }
        if (backendBaseUrl().isBlank()) {
            return@withContext PaymentVerificationResult(
                success = false,
                errorMessage = "Сервер проверки оплаты пока не настроен для этой тестовой сборки."
            )
        }

        try {
            val response = requestBackend(
                action = "check",
                payload = JSONObject().apply {
                    put("payment_id", paymentId)
                    put("fighter_id", fighterId.trim())
                }
            )
            val ok = response.optBoolean("ok", false)
            val paid = response.optBoolean("paid", false)
            val status = response.optString("status", "unknown")
            val licenseKey = response.optString("license_key")
            val expiresAt = response.optLong("expires_at", 0L)

            if (!ok) {
                return@withContext PaymentVerificationResult(
                    success = false,
                    paid = false,
                    status = status,
                    errorMessage = backendErrorMessage(response)
                )
            }

            if (paid) {
                val validKey = licenseKey.matches(Regex("^KAPT-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}$"))
                if (!validKey || expiresAt <= System.currentTimeMillis()) {
                    return@withContext PaymentVerificationResult(
                        success = false,
                        paid = true,
                        status = status,
                        errorMessage = "Сервер подтвердил платёж, но не выдал действующую лицензию."
                    )
                }
            }

            PaymentVerificationResult(
                success = true,
                paid = paid,
                status = status,
                licenseKey = licenseKey,
                expiresAt = expiresAt,
                errorMessage = if (paid) null else statusMessage(status)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Payment backend check error", e)
            PaymentVerificationResult(
                success = false,
                errorMessage = "Не удалось проверить оплату через сервер. Попробуйте позже."
            )
        }
    }

    /**
     * Compatibility wrapper for older call sites. It never grants a license;
     * authoritative license data is available only through verifyPaymentLicense().
     */
    suspend fun verifyPaymentStatus(paymentId: String): Pair<Boolean, String> {
        val result = verifyPaymentLicense(paymentId)
        return Pair(
            result.success && result.paid,
            if (result.success && result.paid) "Оплата подтверждена сервером."
            else result.errorMessage ?: statusMessage(result.status)
        )
    }

    private fun requestBackend(action: String, payload: JSONObject): JSONObject {
        val endpoint = URL(backendBaseUrl() + "?action=" + Uri.encode(action))
        val connection = (endpoint.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            connectTimeout = 12000
            // Allow the backend's 12-second upstream deadline plus registry work.
            readTimeout = 20000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }

        try {
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
            }

            val responseCode = connection.responseCode
            val stream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader ->
                    reader.readText()
                }
            }.orEmpty()

            val json = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (responseCode !in 200..299 && !json.has("ok")) {
                json.put("ok", false)
                json.put("error", "HTTP_$responseCode")
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    private fun statusMessage(status: String): String = when (status) {
        "pending" -> "Платёж ожидает оплаты."
        "waiting_for_capture" -> "Платёж авторизован, но ещё не завершён."
        "canceled" -> "Платёж отменён без активации."
        "expired" -> "Срок лицензии по этому платежу уже истёк."
        else -> "Оплата пока не подтверждена сервером."
    }

    private fun backendErrorMessage(response: JSONObject): String {
        return when (response.optString("error")) {
            "INVALID_EMAIL" -> "Укажите корректный Email для оплаты."
            "MISSING_PAYMENT_ID" -> "Не найден идентификатор платежа."
            "PAYMENT_NOT_CONFIRMED" -> "Оплата ещё не подтверждена."
            "PAYMENT_AMOUNT_MISMATCH" -> "Сумма платежа не соответствует тарифу."
            "FIGHTER_MISMATCH" -> "Платёж привязан к другому пользователю."
            "LICENSE_FIGHTER_MISMATCH" -> "Лицензия по этому платежу уже привязана к другому пользователю."
            "LICENSE_REGISTRY_UNAVAILABLE" -> "Сервер лицензий временно недоступен."
            "UPSTREAM_ERROR" -> "Сервис оплаты временно недоступен."
            else -> "Оплата не подтверждена сервером."
        }
    }
}
