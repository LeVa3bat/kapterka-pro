package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.MarkEmailRead
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.UserProfile
import com.example.data.sync.SyncIdentityGenerator
import com.example.ui.components.AppLinks
import com.example.ui.components.LegalDocumentTab
import com.example.ui.components.LegalDocumentsDialog
import com.example.ui.theme.SageGreenBright
import com.example.ui.theme.SageGreenPrimary
import com.example.ui.theme.TacticalBg
import com.example.ui.theme.TacticalBorder
import com.example.ui.theme.TacticalBorderSubtle
import com.example.ui.theme.TacticalSurface
import com.example.ui.theme.TacticalSurfaceLight
import com.example.ui.theme.TacticalTextDim
import com.example.ui.theme.TacticalTextMuted
import com.example.ui.theme.TacticalTextPrimary
import com.example.ui.theme.TacticalTextSecondary

@Composable
fun AuthScreen(
    currentProfile: UserProfile?,
    onCompleteAuth: (UserProfile) -> Unit,
    onSendEmailCode: suspend (String) -> com.example.data.auth.EmailCodeResult = {
        com.example.data.auth.EmailCodeResult(false, "Подтверждение недоступно", canSkip = true)
    },
    onVerifyEmailCode: suspend (UserProfile, String) -> com.example.data.auth.EmailCodeResult = { _, _ ->
        com.example.data.auth.EmailCodeResult(false, "Подтверждение недоступно", canSkip = true)
    }
) {
    // Profile waiting for optional e-mail confirmation before sign-in completes.
    var pendingProfile by remember { mutableStateOf<UserProfile?>(null) }
    pendingProfile?.let { pending ->
        com.example.ui.components.EmailCodeDialog(
            email = pending.email,
            onSendCode = { onSendEmailCode(pending.email) },
            onVerifyCode = { code -> onVerifyEmailCode(pending, code) },
            onVerified = {
                pendingProfile = null
                onCompleteAuth(pending)
            },
            onSkip = {
                pendingProfile = null
                onCompleteAuth(pending)
            },
            onDismiss = { pendingProfile = null }
        )
    }

    val context = LocalContext.current

    var selectedTab by remember { mutableIntStateOf(0) } // 0: Новый склад, 1: Подключиться по QR/коду
    var callsign by remember { mutableStateOf(currentProfile?.callsign?.ifBlank { "" } ?: "") }
    var unitName by remember { mutableStateOf(currentProfile?.unitName?.ifBlank { "" } ?: "") }
    var unitKey by remember {
        mutableStateOf(
            if (!currentProfile?.unitKey.isNullOrBlank()) currentProfile?.unitKey!!
            else ""
        )
    }
    var email by remember { mutableStateOf(currentProfile?.email?.ifBlank { "" } ?: "") }
    var enableCloudSync by remember { mutableStateOf(true) }
    var showEmailSection by remember { mutableStateOf(!currentProfile?.email.isNullOrBlank()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var consentAgreed by remember { mutableStateOf(false) }
    var showLegalDialog by remember { mutableStateOf(false) }
    var legalDialogTab by remember { mutableStateOf(LegalDocumentTab.PRIVACY) }

    val scanQr = com.example.ui.components.rememberQrScanLauncher { invite ->
        unitKey = invite.unitKey
        selectedTab = 1
        enableCloudSync = true
        if (unitName.isBlank() && invite.unitName.isNotBlank()) unitName = invite.unitName
        errorMessage = null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TacticalBg)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Brand Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF10B981), Color(0xFF0891B2))
                            )
                        )
                        .border(1.dp, Color.White.copy(alpha = 0.40f), RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Inventory2,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "СКЛАД",
                            color = TacticalTextPrimary,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = (-0.5).sp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(com.example.ui.theme.TacticalGold)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "PRO",
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                    Text(
                        text = "Быстрый старт без пароля и Google",
                        color = TacticalTextSecondary,
                        fontSize = 12.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Prominent 14-day free trial pill
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(SageGreenPrimary.copy(alpha = 0.14f))
                    .border(1.dp, SageGreenPrimary.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "14 дней полного PRO бесплатно · без карты",
                    color = SageGreenBright,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Main 3D Glass Card
            com.example.ui.components.Card3DSurface(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                accentBorder = SageGreenPrimary.copy(alpha = 0.4f),
                elevated = true
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    // Tab Switcher: Новый склад / Подключиться
                    TabRow(
                        selectedTabIndex = selectedTab,
                        containerColor = TacticalBg,
                        contentColor = SageGreenBright,
                        indicator = { tabPositions ->
                            TabRowDefaults.SecondaryIndicator(
                                Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                                color = SageGreenPrimary
                            )
                        },
                        modifier = Modifier.clip(RoundedCornerShape(10.dp))
                    ) {
                        Tab(
                            selected = selectedTab == 0,
                            onClick = {
                                selectedTab = 0
                                errorMessage = null
                            },
                            text = { Text("Новый склад", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                        )
                        Tab(
                            selected = selectedTab == 1,
                            onClick = {
                                selectedTab = 1
                                errorMessage = null
                            },
                            text = { Text("По QR / коду", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    if (selectedTab == 0) {
                        Text(
                            text = "Начните сразу — все поля необязательны. Почту можно указать позже при оплате PRO или в настройках.",
                            color = TacticalTextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        OutlinedTextField(
                            value = callsign,
                            onValueChange = { callsign = it },
                            label = { Text("Ваше имя (необязательно)", color = TacticalTextSecondary, fontSize = 12.sp) },
                            placeholder = { Text("Например: Алексей", color = TacticalTextDim, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = TacticalSurfaceLight,
                                unfocusedContainerColor = TacticalSurfaceLight,
                                focusedBorderColor = SageGreenPrimary,
                                unfocusedBorderColor = TacticalBorder,
                                focusedTextColor = TacticalTextPrimary,
                                unfocusedTextColor = TacticalTextPrimary
                            )
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = unitName,
                            onValueChange = { unitName = it },
                            label = { Text("Название склада (необязательно)", color = TacticalTextSecondary, fontSize = 12.sp) },
                            placeholder = { Text("Например: Основной склад", color = TacticalTextDim, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = TacticalSurfaceLight,
                                unfocusedContainerColor = TacticalSurfaceLight,
                                focusedBorderColor = SageGreenPrimary,
                                unfocusedBorderColor = TacticalBorder,
                                focusedTextColor = TacticalTextPrimary,
                                unfocusedTextColor = TacticalTextPrimary
                            )
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        // Cloud Sync toggle — ON by default so users actually experience QR & cloud sync
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (enableCloudSync) SageGreenPrimary.copy(alpha = 0.10f)
                                    else TacticalSurfaceLight
                                )
                                .border(
                                    1.dp,
                                    if (enableCloudSync) SageGreenPrimary.copy(alpha = 0.40f)
                                    else TacticalBorder,
                                    RoundedCornerShape(14.dp)
                                )
                                .clickable { enableCloudSync = !enableCloudSync }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (enableCloudSync) Icons.Rounded.CloudDone else Icons.Rounded.WifiOff,
                                contentDescription = null,
                                tint = if (enableCloudSync) SageGreenBright else TacticalTextMuted,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Облачная синхронизация и QR-доступ",
                                    color = TacticalTextPrimary,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (enableCloudSync)
                                        "Создастся личный код (kapt_…) — можно подключить 2-й телефон и делать копии."
                                    else
                                        "Только локальное хранение на этом телефоне. Включить облако можно позже.",
                                    color = TacticalTextMuted,
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Switch(
                                checked = enableCloudSync,
                                onCheckedChange = { enableCloudSync = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = SageGreenPrimary
                                )
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Collapsible optional Email block
                        val rot by androidx.compose.animation.core.animateFloatAsState(
                            if (showEmailSection) 180f else 0f,
                            label = "emailFold"
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(TacticalSurfaceLight)
                                .border(1.dp, TacticalBorderSubtle, RoundedCornerShape(12.dp))
                                .clickable { showEmailSection = !showEmailSection }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MarkEmailRead,
                                contentDescription = null,
                                tint = SageGreenBright,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Указать Email сейчас (необязательно)",
                                color = TacticalTextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = TacticalTextMuted,
                                modifier = Modifier.graphicsLayer { rotationZ = rot }
                            )
                        }

                        AnimatedVisibility(
                            visible = showEmailSection,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Column(modifier = Modifier.padding(top = 8.dp)) {
                                OutlinedTextField(
                                    value = email,
                                    onValueChange = { email = it },
                                    label = { Text("Email (для восстановления и чеков)", color = TacticalTextSecondary, fontSize = 12.sp) },
                                    placeholder = { Text("name@mail.ru", color = TacticalTextDim, fontSize = 12.sp) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = TacticalSurfaceLight,
                                        unfocusedContainerColor = TacticalSurfaceLight,
                                        focusedBorderColor = SageGreenPrimary,
                                        unfocusedBorderColor = TacticalBorder,
                                        focusedTextColor = TacticalTextPrimary,
                                        unfocusedTextColor = TacticalTextPrimary
                                    )
                                )
                                Text(
                                    text = "По желанию подтвердите почту 6-значным кодом после нажатия «Начать работу».",
                                    color = TacticalTextMuted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 4.dp, start = 4.dp)
                                )
                            }
                        }
                    } else {
                        // TAB 1: Join existing warehouse via QR or code
                        Text(
                            text = "Подключите второй телефон к уже работающему складу — отсканируйте QR-код с основного устройства.",
                            color = TacticalTextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        OutlinedButton(
                            onClick = { scanQr() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SageGreenBright),
                            border = androidx.compose.foundation.BorderStroke(1.2.dp, SageGreenPrimary.copy(alpha = 0.65f))
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.QrCodeScanner,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Сканировать QR-код склада", fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = unitKey,
                            onValueChange = { unitKey = it.trim() },
                            trailingIcon = {
                                IconButton(onClick = { scanQr() }) {
                                    Icon(
                                        imageVector = Icons.Rounded.QrCodeScanner,
                                        contentDescription = "Сканировать QR-код подключения",
                                        tint = SageGreenBright
                                    )
                                }
                            },
                            label = { Text("Код общего склада (kapt_…)", color = TacticalTextSecondary, fontSize = 12.sp) },
                            placeholder = { Text("Введите код группы", color = TacticalTextDim, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = TacticalSurfaceLight,
                                unfocusedContainerColor = TacticalSurfaceLight,
                                focusedBorderColor = SageGreenPrimary,
                                unfocusedBorderColor = TacticalBorder,
                                focusedTextColor = SageGreenBright,
                                unfocusedTextColor = SageGreenBright
                            )
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = callsign,
                            onValueChange = { callsign = it },
                            label = { Text("Ваше имя (необязательно)", color = TacticalTextSecondary, fontSize = 12.sp) },
                            placeholder = { Text("Например: Алексей", color = TacticalTextDim, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = TacticalSurfaceLight,
                                unfocusedContainerColor = TacticalSurfaceLight,
                                focusedBorderColor = SageGreenPrimary,
                                unfocusedBorderColor = TacticalBorder,
                                focusedTextColor = TacticalTextPrimary,
                                unfocusedTextColor = TacticalTextPrimary
                            )
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it },
                            label = { Text("Email (для восстановления PRO, по желанию)", color = TacticalTextSecondary, fontSize = 12.sp) },
                            placeholder = { Text("name@mail.ru", color = TacticalTextDim, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = TacticalSurfaceLight,
                                unfocusedContainerColor = TacticalSurfaceLight,
                                focusedBorderColor = SageGreenPrimary,
                                unfocusedBorderColor = TacticalBorder,
                                focusedTextColor = TacticalTextPrimary,
                                unfocusedTextColor = TacticalTextPrimary
                            )
                        )
                    }

                    if (errorMessage != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = errorMessage!!,
                            color = Color(0xFFEF5350),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Mandatory compact legal consent block (RuStore & 152-ФЗ)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(TacticalSurfaceLight)
                            .border(
                                1.dp,
                                if (!consentAgreed && errorMessage != null) Color(0xFFEF5350) else TacticalBorder,
                                RoundedCornerShape(10.dp)
                            )
                            .padding(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Checkbox(
                            checked = consentAgreed,
                            onCheckedChange = {
                                consentAgreed = it
                                if (it && errorMessage?.contains("соглас", ignoreCase = true) == true) errorMessage = null
                            },
                            colors = CheckboxDefaults.colors(
                                checkedColor = SageGreenPrimary,
                                uncheckedColor = TacticalTextSecondary,
                                checkmarkColor = Color.White
                            ),
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Ознакомлен и принимаю:",
                                color = TacticalTextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Политику",
                                    color = SageGreenBright,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    textDecoration = TextDecoration.Underline,
                                    modifier = Modifier.clickable {
                                        legalDialogTab = LegalDocumentTab.PRIVACY
                                        showLegalDialog = true
                                    }
                                )
                                Text("·", color = TacticalTextMuted, fontSize = 11.sp)
                                Text(
                                    text = "Соглашение",
                                    color = SageGreenBright,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    textDecoration = TextDecoration.Underline,
                                    modifier = Modifier.clickable {
                                        legalDialogTab = LegalDocumentTab.TERMS
                                        showLegalDialog = true
                                    }
                                )
                                Text("·", color = TacticalTextMuted, fontSize = 11.sp)
                                Text(
                                    text = "152-ФЗ",
                                    color = SageGreenBright,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    textDecoration = TextDecoration.Underline,
                                    modifier = Modifier.clickable {
                                        legalDialogTab = LegalDocumentTab.CONSENT
                                        showLegalDialog = true
                                    }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Primary 3D Submit Button
                    com.example.ui.components.Volumetric3DButton(
                        text = if (selectedTab == 0) "Начать работу (14 дней PRO)" else "Подключиться к складу",
                        onClick = {
                            if (!consentAgreed) {
                                errorMessage = "Отметьте согласие с условиями, чтобы продолжить."
                                return@Volumetric3DButton
                            }
                            val cleanEmail = email.trim().lowercase()
                            if (cleanEmail.isNotEmpty() &&
                                !android.util.Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches()
                            ) {
                                errorMessage = "Проверьте формат Email (например: name@mail.ru) или оставьте поле пустым."
                                return@Volumetric3DButton
                            }

                            val cleanCallsign = callsign.trim().ifEmpty { "Пользователь" }
                            val cleanUnitName = unitName.trim().ifEmpty { "Основной склад" }
                            val enteredKey = unitKey.trim()

                            if (selectedTab == 1 && enteredKey.isBlank()) {
                                errorMessage = "Для подключения отсканируйте QR-код или введите код общего склада."
                                return@Volumetric3DButton
                            }

                            val resolvedKey = when {
                                selectedTab == 1 -> enteredKey
                                !enableCloudSync -> ""
                                enteredKey.isNotBlank() -> enteredKey
                                else -> SyncIdentityGenerator.newUnitKey()
                            }

                            errorMessage = null
                            val prof = (currentProfile ?: UserProfile()).copy(
                                callsign = cleanCallsign,
                                unitName = cleanUnitName,
                                unitKey = resolvedKey,
                                email = cleanEmail,
                                isLoggedIn = true
                            )
                            if (cleanEmail.isNotEmpty() && selectedTab == 0) {
                                // Optional verification dialog (user can verify or skip).
                                pendingProfile = prof
                            } else {
                                onCompleteAuth(prof)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("submit_auth_button"),
                        height = 54.dp,
                        cornerRadius = 16.dp
                    )

                    if (selectedTab == 0) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = {
                                if (!consentAgreed) {
                                    errorMessage = "Отметьте согласие с условиями, чтобы продолжить."
                                    return@Button
                                }
                                val cleanCallsign = callsign.trim().ifEmpty { "Пользователь" }
                                val cleanUnitName = unitName.trim().ifEmpty { "Основной склад" }
                                val cleanEmail = email.trim().lowercase()
                                if (cleanEmail.isNotEmpty() &&
                                    !android.util.Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches()
                                ) {
                                    errorMessage = "Проверьте формат Email или оставьте поле пустым."
                                    return@Button
                                }
                                errorMessage = null
                                val prof = (currentProfile ?: UserProfile()).copy(
                                    callsign = cleanCallsign,
                                    unitName = cleanUnitName,
                                    unitKey = "",
                                    email = cleanEmail,
                                    isLoggedIn = true
                                )
                                onCompleteAuth(prof)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .testTag("offline_auth_button"),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TacticalSurfaceLight,
                                contentColor = TacticalTextSecondary
                            ),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WifiOff,
                                contentDescription = "Офлайн",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Только на этом телефоне (без облака)", fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Offline-First Notice Badge
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TacticalSurface.copy(alpha = 0.85f))
                    .border(1.dp, TacticalBorderSubtle, RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = "Безопасность",
                    tint = SageGreenPrimary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Данные хранятся локально (Offline-First) и безопасно синхронизируются по вашему личному ключу при наличии сети.",
                    color = TacticalTextMuted,
                    fontSize = 11.sp,
                    lineHeight = 14.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Direct Telegram support link
            TextButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(AppLinks.SUPPORT_BOT))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            ) {
                Icon(
                    imageVector = Icons.Rounded.SupportAgent,
                    contentDescription = null,
                    tint = SageGreenBright,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Нужна помощь? Telegram @kapterka_help_bot",
                    color = SageGreenBright,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Text(
                text = "v${com.example.BuildConfig.VERSION_NAME} • сборка ${com.example.BuildConfig.VERSION_CODE}",
                color = TacticalTextDim,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        if (showLegalDialog) {
            LegalDocumentsDialog(
                initialTab = legalDialogTab,
                onDismiss = { showLegalDialog = false },
                onAccept = {
                    consentAgreed = true
                    showLegalDialog = false
                }
            )
        }
    }
}
