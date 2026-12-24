package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.license.FighterLicenseStatus
import com.example.data.model.UserProfile
import com.example.ui.theme.TacticalDemoBanner
import com.example.ui.theme.TacticalDemoBannerBorder
import com.example.ui.theme.TacticalDemoBannerText
import com.example.ui.theme.TacticalGold
import com.example.ui.theme.TacticalGoldDark
import com.example.ui.theme.TacticalGoldText
import com.example.ui.theme.TacticalProBanner
import com.example.ui.theme.TacticalProBannerBorder
import com.example.ui.theme.TacticalProBannerText
import com.example.ui.theme.TacticalRed
import com.example.ui.theme.TacticalRedDark
import com.example.ui.theme.TacticalRedText

@Composable
fun DemoBanner(
    profile: UserProfile?,
    onBannerClick: () -> Unit,
    modifier: Modifier = Modifier,
    licenseStatus: FighterLicenseStatus? = null
) {
    val isPro = profile?.isProActive == true || licenseStatus?.isProActive == true

    // Licence status lives in the header pill; the banner is shown only when
    // the user needs to act (demo, expired, or PRO about to run out).
    val proDays = licenseStatus?.daysRemaining?.takeIf { it > 0 } ?: (profile?.proDaysLeft ?: 0)
    if (isPro && proDays > 5) return

    if (isPro) {
        // PRO EXPIRING SOON BANNER
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 5.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(TacticalProBanner)
                .border(1.dp, glassRimBrush(TacticalProBannerBorder), RoundedCornerShape(18.dp))
                .clickable { onBannerClick() }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("pro_active_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "PRO",
                    tint = TacticalProBannerText,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = "PRO заканчивается через $proDays дн.",
                        color = TacticalProBannerText,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.2.sp
                    )
                    Text(
                        text = "Продлите от 290 ₽ — оплаченные дни суммируются",
                        color = TacticalProBannerText.copy(alpha = 0.88f),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Normal
                    )
                }
            }

            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = "Продлить",
                tint = TacticalProBannerText,
                modifier = Modifier.size(18.dp)
            )
        }
    } else if (licenseStatus?.hasExpiredProLicense == true) {
        // EXPIRED PAID PRO BANNER (distinct from demo expiration!)
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 5.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(TacticalGoldDark)
                .border(1.dp, glassRimBrush(TacticalGold), RoundedCornerShape(18.dp))
                .clickable { onBannerClick() }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("pro_expired_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.WarningAmber,
                    contentDescription = "PRO истекла",
                    tint = TacticalGoldText,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Срок лицензии PRO истёк",
                        color = TacticalGoldText,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Данные на месте • продлите PRO от 290 ₽ для облака и Excel",
                        color = TacticalGoldText.copy(alpha = 0.88f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Normal
                    )
                }
            }

            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = "Продлить",
                tint = TacticalGoldText,
                modifier = Modifier.size(18.dp)
            )
        }
    } else {
        // DEMO MODE BANNER (14 DAYS OR FREE BASIC MODE)
        val daysLeft = licenseStatus?.demoDaysLeft ?: (profile?.demoDaysLeft ?: 0)
        val isExpired = daysLeft <= 0

        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 5.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(if (isExpired) TacticalRedDark else TacticalDemoBanner)
                .border(
                    1.dp,
                    glassRimBrush(if (isExpired) TacticalRed else TacticalDemoBannerBorder),
                    RoundedCornerShape(18.dp)
                )
                .clickable { onBannerClick() }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("demo_mode_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (isExpired) Icons.Default.Lock else Icons.Default.AccessTime,
                    contentDescription = "Демо-режим",
                    tint = if (isExpired) TacticalRedText else TacticalGold,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = if (isExpired) "Базовый режим (бесплатно)" else "Полный доступ (демо) • осталось $daysLeft дн.",
                        color = if (isExpired) TacticalRedText else TacticalDemoBannerText,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isExpired) {
                            "1 склад, до 15 позиций • откройте PRO от 290 ₽"
                        } else {
                            "Безлимит складов, Excel и облако открыты"
                        },
                        color = if (isExpired) TacticalRedText.copy(alpha = 0.85f) else TacticalDemoBannerText.copy(alpha = 0.88f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Normal
                    )
                }
            }

            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = if (isExpired) "Активировать" else "Продлить",
                tint = if (isExpired) TacticalRedText else TacticalGold,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
