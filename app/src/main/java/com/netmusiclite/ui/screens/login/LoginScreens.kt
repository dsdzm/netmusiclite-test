package com.netmusiclite.ui.screens.login

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netmusiclite.data.AccountEntry
import com.netmusiclite.data.NcmApi
import com.netmusiclite.data.SessionStore
import com.netmusiclite.ui.components.AppIcons
import com.netmusiclite.ui.components.AppListPage
import com.netmusiclite.ui.components.QrCodeImage
import com.netmusiclite.ui.theme.Green
import com.netmusiclite.ui.theme.TextPrimary
import com.netmusiclite.ui.theme.TextSecondary
import kotlinx.coroutines.delay

/** The existing QR login flow, shared by first launch and account switching. */
@Composable
fun LoginQrScreen(
    onLoggedIn: () -> Unit,
    heading: String = "网易云扫码登录",
    onGuestEnter: (() -> Unit)? = null,
    onPhoneLogin: (() -> Unit)? = null,
) {
    var qrContent by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("正在获取二维码…") }
    var scanned by remember { mutableStateOf(false) }
    val complete by rememberUpdatedState(onLoggedIn)

    LaunchedEffect(Unit) {
        outer@ while (true) {
            qrContent = null
            scanned = false
            val key = NcmApi.qrKey()
            if (key == null) {
                status = "网络异常，正在重试…\n${NcmApi.error() ?: "未获取到二维码"}"
                delay(2500)
                continue@outer
            }
            qrContent = "https://music.163.com/login?codekey=$key"
            status = "打开手机网易云扫一扫"
            while (true) {
                delay(1800)
                val result = NcmApi.qrPoll(key)
                when (result.code) {
                    801 -> status = "等待扫码…"
                    802 -> {
                        scanned = true
                        status = "已扫码，请在手机上确认"
                    }
                    800 -> continue@outer
                    8821 -> {
                        status = "登录受限，正在刷新二维码…"
                        delay(2500)
                        continue@outer
                    }
                    803 -> {
                        val rawCookie = result.cookie.orEmpty()
                        val cookie = NcmApi.cookieFrom(rawCookie)
                        if (cookie == null) {
                            status = "登录未成功，正在重试…"
                            delay(2500)
                            continue@outer
                        }
                        val hint = NcmApi.csrfFrom(rawCookie)
                        status = "正在读取账号信息…"
                        var profile = NcmApi.scannedProfile(cookie, hint)
                        for (retry in 1..2) {
                            if (profile != null) break
                            delay(1200)
                            profile = NcmApi.scannedProfile(cookie, hint)
                        }
                        if (profile == null) {
                            status = "账号信息获取失败，请重新扫码"
                            delay(2500)
                            continue@outer
                        }
                        SessionStore.applyAccount(
                            AccountEntry(cookie, profile.optLong("userId"), profile.optString("nickname"),
                                profile.optString("avatarUrl"), hint)
                        )
                        SessionStore.vipType = profile.optInt("vipType")
                        complete()
                        return@LaunchedEffect
                    }
                    else -> status = "连接异常，正在重试…"
                }
            }
        }
    }

    AppListPage(title = heading.replace("\n", " "), bottomPad = 40) {
        item(key = "qr") {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    QrCodeImage(qrContent.orEmpty(), 128.dp)
                    if (scanned) {
                        Box(
                            Modifier.size(128.dp).clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.72f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(AppIcons.Check, null, tint = Green, modifier = Modifier.size(44.dp))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    status, fontSize = 11.sp, color = TextSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                )
                if (onGuestEnter != null) {
                    TextButton(onClick = onGuestEnter) {
                        Text("访客模式进入", color = TextPrimary, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
