package com.pttstock.danmaku.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pttstock.danmaku.data.AppPreferences
import com.pttstock.danmaku.overlay.DanmakuConfig
import com.pttstock.danmaku.overlay.DanmakuRepository
import com.pttstock.danmaku.overlay.OverlayMode
import com.pttstock.danmaku.overlay.ScrollDirection
import com.pttstock.danmaku.ptt.ArticleTarget
import com.pttstock.danmaku.ptt.ConnectionState
import com.pttstock.danmaku.ptt.ImageUrlExtractor
import com.pttstock.danmaku.ptt.PttSourceMode
import com.pttstock.danmaku.ptt.PttWebArticleSummary
import com.pttstock.danmaku.ptt.PttWebClient
import com.pttstock.danmaku.ptt.PttWebHtmlParser
import com.pttstock.danmaku.ptt.PushTag
import kotlinx.coroutines.launch
import android.os.Build
import kotlin.math.roundToInt

@Composable
fun MainScreen(
    prefs: AppPreferences,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    sharedArticle: Pair<String, String>?,
    onConsumeSharedArticle: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onOpenAppInfoSettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onStartService: (sourceMode: PttSourceMode, username: String, password: String, target: ArticleTarget) -> Unit,
    onStopService: () -> Unit,
    onSendTestDanmaku: () -> Unit
) {
    val status by DanmakuRepository.status.collectAsState()
    val recentPushes by DanmakuRepository.recentPushes.collectAsState()
    val isDanmakuActive by DanmakuRepository.isDanmakuActive.collectAsState()
    val config by DanmakuRepository.config.collectAsState()

    val uiScope = rememberCoroutineScope()
    val browserClient = remember { PttWebClient {} }
    DisposableEffect(Unit) {
        onDispose { browserClient.destroy() }
    }

    var username by remember { mutableStateOf(prefs.loadUsername()) }
    var password by remember { mutableStateOf(prefs.loadPassword()) }
    var passwordVisible by remember { mutableStateOf(false) }
    var rememberCreds by remember { mutableStateOf(prefs.rememberCredentials) }

    var favoriteBoards by remember { mutableStateOf(prefs.loadFavoriteBoards()) }
    var editingBoards by remember { mutableStateOf(false) }

    var boardName by remember { mutableStateOf(prefs.lastBoard) }
    var keyword by remember { mutableStateOf(prefs.lastKeyword) }
    var selectedArticleUrl by remember { mutableStateOf(prefs.lastArticleUrl) }
    var selectedArticleTitle by remember { mutableStateOf(prefs.lastArticleTitle) }

    var articleList by remember { mutableStateOf<List<PttWebArticleSummary>>(emptyList()) }
    var prevPageUrl by remember { mutableStateOf<String?>(null) }
    var isLoadingArticles by remember { mutableStateOf(false) }
    var articleLoadError by remember { mutableStateOf<String?>(null) }
    var showArticlePicker by remember { mutableStateOf(false) }
    var articleLoadToken by remember { mutableStateOf(0) }

    var validationError by remember { mutableStateOf<String?>(null) }
    var showTerminalPreview by remember { mutableStateOf(false) }

    // Auto-expand BBS terminal screen preview whenever WebSocket hits an error or stuck state
    LaunchedEffect(status.state, status.screenPreview) {
        if (status.screenPreview.isNotBlank() && status.state == ConnectionState.ERROR) {
            showTerminalPreview = true
        }
    }

    fun applyConfig(updated: DanmakuConfig) {
        DanmakuRepository.updateConfig(updated)
        prefs.saveDanmakuConfig(updated)
    }

    fun loadArticles(pageUrl: String? = null, useKeyword: Boolean = true) {
        val safeBoard = PttWebHtmlParser.normalizeBoardName(boardName)
        if (safeBoard.isBlank()) {
            articleLoadError = "請先輸入看板名稱"
            return
        }
        isLoadingArticles = true
        articleLoadError = null
        showArticlePicker = true
        articleLoadToken += 1
        val token = articleLoadToken
        uiScope.launch {
            val result = browserClient.fetchBoardArticles(
                board = safeBoard,
                keyword = if (pageUrl == null && useKeyword) keyword.trim() else "",
                pageUrl = pageUrl
            )
            if (token != articleLoadToken) return@launch // a newer request superseded this one
            isLoadingArticles = false
            result.onSuccess { (items, prevUrl) ->
                articleList = items
                prevPageUrl = prevUrl
                if (items.isEmpty()) {
                    articleLoadError = "找不到符合的文章，可清除關鍵字改看看板最新文章"
                }
            }.onFailure { err ->
                articleLoadError = "載入失敗：${err.message ?: "網路錯誤"}"
            }
        }
    }

    LaunchedEffect(sharedArticle) {
        val shared = sharedArticle ?: return@LaunchedEffect
        boardName = shared.first
        selectedArticleUrl = shared.second
        selectedArticleTitle = "已從分享帶入文章（${shared.first}）"
        prefs.lastBoard = shared.first
        prefs.lastArticleUrl = shared.second
        prefs.lastArticleTitle = selectedArticleTitle
        if (config.sourceMode != PttSourceMode.WEB_NO_LOGIN) {
            applyConfig(config.copy(sourceMode = PttSourceMode.WEB_NO_LOGIN))
        }
        onConsumeSharedArticle()
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // === Header ===
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "PTT 推文彈幕",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "免登入 / WebSocket 雙模式 · 三種懸浮樣式 · Fold 6 適配",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusBadge(state = status.state)
            }

            // === Status & Quick Controls Card ===
            Card(
                colors = CardDefaults.cardColors(containerColor = SlateSurface),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = status.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (status.state == ConnectionState.ERROR) StockRed else MaterialTheme.colorScheme.onSurface
                    )
                    if (status.articleLabel.isNotBlank()) {
                        Text(
                            text = "[${status.board}] ${status.articleLabel} · 已收 ${status.totalPushesSeen} 推",
                            style = MaterialTheme.typography.bodySmall,
                            color = AccentCyan,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                validationError = null
                                if (isDanmakuActive) {
                                    onStopService()
                                    return@Button
                                }
                                if (!hasOverlayPermission) {
                                    onRequestOverlayPermission()
                                    return@Button
                                }
                                val safeBoard = PttWebHtmlParser.normalizeBoardName(boardName)
                                if (safeBoard.isBlank()) {
                                    validationError = "請輸入有效的看板名稱"
                                    return@Button
                                }
                                if (config.sourceMode == PttSourceMode.WEBSOCKET_LOGIN &&
                                    (username.isBlank() || password.isBlank())
                                ) {
                                    validationError = "WebSocket 登入模式請輸入 PTT 帳號與密碼"
                                    return@Button
                                }
                                if (config.sourceMode == PttSourceMode.WEBSOCKET_LOGIN) {
                                    prefs.rememberCredentials = rememberCreds
                                    prefs.saveCredentials(username.trim(), password)
                                }
                                prefs.lastBoard = safeBoard
                                prefs.lastKeyword = keyword.trim()
                                prefs.lastArticleUrl = selectedArticleUrl.trim()
                                prefs.lastArticleTitle = selectedArticleTitle.trim()

                                val directFromKeyword = PttWebHtmlParser.parsePttArticleUrl(keyword)
                                val target = if (directFromKeyword != null && config.sourceMode == PttSourceMode.WEB_NO_LOGIN) {
                                    ArticleTarget(
                                        board = directFromKeyword.first,
                                        keyword = "",
                                        articleUrl = directFromKeyword.second,
                                        articleTitle = "指定文章"
                                    )
                                } else {
                                    ArticleTarget(
                                        board = safeBoard,
                                        keyword = keyword.trim(),
                                        articleUrl = if (config.sourceMode == PttSourceMode.WEB_NO_LOGIN) selectedArticleUrl.trim() else "",
                                        articleTitle = if (config.sourceMode == PttSourceMode.WEB_NO_LOGIN) selectedArticleTitle.trim() else ""
                                    )
                                }
                                onStartService(config.sourceMode, username.trim(), password, target)
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isDanmakuActive) StockRed else AccentCyan
                            )
                        ) {
                            Icon(
                                imageVector = if (isDanmakuActive) Icons.Default.Stop else Icons.Default.PlayArrow,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isDanmakuActive) "停止彈幕" else "開始懸浮彈幕",
                                fontWeight = FontWeight.Bold
                            )
                        }

                        OutlinedButton(onClick = onSendTestDanmaku) {
                            Text("測試預覽")
                        }
                    }

                    validationError?.let { err ->
                        Text(
                            text = err,
                            color = StockRed,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // === Permission Card ===
            if (!hasOverlayPermission || !hasNotificationPermission) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2B1C10)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Warning, contentDescription = null, tint = StockAmber)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "需要開啟權限才能顯示懸浮彈幕",
                                style = MaterialTheme.typography.titleSmall,
                                color = StockAmber,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        if (!hasOverlayPermission) {
                            Text(
                                text = "若側載 APK 在「重疊顯示於其他應用程式上方」顯示「受限制的設定」，請先點一次嘗試開啟，再進「應用程式資訊」→ 右上角「⋮」→「解除受限制的設定」。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = onRequestOverlayPermission) {
                                    Text("開啟懸浮權限")
                                }
                                OutlinedButton(onClick = onOpenAppInfoSettings) {
                                    Text("應用程式資訊")
                                }
                            }
                        }
                        if (!hasNotificationPermission) {
                            OutlinedButton(onClick = onRequestNotificationPermission) {
                                Text("允許通知權限（通知列快捷開關）")
                            }
                        }
                    }
                }
            }

            // === PTT Source Mode Selector ===
            Card(
                colors = CardDefaults.cardColors(containerColor = SlateSurface),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "PTT 連線模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = config.sourceMode == PttSourceMode.WEB_NO_LOGIN,
                            onClick = { applyConfig(config.copy(sourceMode = PttSourceMode.WEB_NO_LOGIN)) },
                            label = { Text("網頁免登入（推薦）") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = config.sourceMode == PttSourceMode.WEBSOCKET_LOGIN,
                            onClick = { applyConfig(config.copy(sourceMode = PttSourceMode.WEBSOCKET_LOGIN)) },
                            label = { Text("WebSocket（1秒即時）") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = if (config.sourceMode == PttSourceMode.WEB_NO_LOGIN) {
                            "免帳密直連 ptt.cc 網頁實況串流（自動帶 over18=1），但受限於 PTT 網頁伺服器端緩衝，實測仍會有約 10～25 秒延遲。追求極致即時請用 WebSocket 模式。"
                        } else {
                            "直連官方 wss://ws.ptt.cc/bbs，推文約 1 秒內同步（看球賽／盤中首選）。PTT 允許同帳號同時最多 3 組連線，不開啟剔除就不會踢掉其他裝置。帳密僅以 Keystore 硬體加密儲存於本機。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // === Credentials Card (only when WebSocket Login selected) ===
            AnimatedVisibility(visible = config.sourceMode == PttSourceMode.WEBSOCKET_LOGIN) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateSurface),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "PTT 帳號登入設定",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = { Text("PTT 帳號") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("PTT 密碼") },
                            singleLine = true,
                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(
                                        imageVector = if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = "顯示或隱藏密碼"
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("記住帳密（加密儲存）", style = MaterialTheme.typography.bodySmall)
                            Switch(
                                checked = rememberCreds,
                                onCheckedChange = {
                                    rememberCreds = it
                                    prefs.rememberCredentials = it
                                    if (!it) prefs.clearCredentials()
                                }
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("重複登入時剔除其他連線", style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "關閉時會保留其他 PTT 連線（上限 3 組）；達上限再開",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = config.kickDuplicateLogin,
                                onCheckedChange = { applyConfig(config.copy(kickDuplicateLogin = it)) }
                            )
                        }
                    }
                }
            }

            // === Board & Article Selection Card ===
            Card(
                colors = CardDefaults.cardColors(containerColor = SlateSurface),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "看板與文章",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        TextButton(onClick = { editingBoards = !editingBoards }) {
                            Text(if (editingBoards) "完成編輯" else "編輯常用板")
                        }
                    }

                    // Customizable board shortcut chips
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        favoriteBoards.forEach { fav ->
                            FilterChip(
                                selected = boardName.equals(fav, ignoreCase = true),
                                onClick = {
                                    if (editingBoards) {
                                        if (favoriteBoards.size > 1) {
                                            val updated = favoriteBoards.filterNot { it == fav }
                                            favoriteBoards = updated
                                            prefs.saveFavoriteBoards(updated)
                                        }
                                    } else {
                                        boardName = fav
                                        selectedArticleUrl = ""
                                        selectedArticleTitle = ""
                                        articleList = emptyList()
                                    }
                                },
                                label = { Text(fav) },
                                trailingIcon = if (editingBoards && favoriteBoards.size > 1) {
                                    {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = "移除看板",
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                } else null
                            )
                        }
                    }

                    // Board name + add shortcut button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = boardName,
                            onValueChange = {
                                boardName = it
                                selectedArticleUrl = ""
                                selectedArticleTitle = ""
                            },
                            label = { Text("看板名稱（任意板）") },
                            placeholder = { Text("例如 Baseball, Gossiping") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = {
                                val normalized = PttWebHtmlParser.normalizeBoardName(boardName)
                                if (normalized.isNotBlank() && favoriteBoards.none { it.equals(normalized, ignoreCase = true) }) {
                                    val updated = favoriteBoards + normalized
                                    favoriteBoards = updated
                                    prefs.saveFavoriteBoards(updated)
                                }
                            }
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("加入")
                        }
                    }

                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        label = { Text("標題關鍵字（留空抓最新文章，也可貼文章網址）") },
                        placeholder = { Text("例如 LIVE, 盤中閒聊, LAD") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (config.sourceMode == PttSourceMode.WEB_NO_LOGIN) {
                        // Quick keyword suggestions
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf("LIVE", "盤中閒聊", "盤後閒聊", "新聞", "爆卦", "討論").forEach { kw ->
                                AssistChip(
                                    onClick = {
                                        keyword = kw
                                        selectedArticleUrl = ""
                                        selectedArticleTitle = ""
                                    },
                                    label = { Text(kw, fontSize = 12.sp) }
                                )
                            }
                        }

                        if (selectedArticleUrl.isNotBlank()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(SlateSurfaceAlt)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "已鎖定文章",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = StockGreen,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = selectedArticleTitle.ifBlank { selectedArticleUrl },
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                TextButton(onClick = {
                                    selectedArticleUrl = ""
                                    selectedArticleTitle = ""
                                }) {
                                    Text("清除")
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { loadArticles(pageUrl = null, useKeyword = false) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("瀏覽最新文章")
                            }
                            OutlinedButton(
                                onClick = { loadArticles(pageUrl = null, useKeyword = true) },
                                modifier = Modifier.weight(1f),
                                enabled = keyword.isNotBlank()
                            ) {
                                Text("搜尋關鍵字")
                            }
                        }

                        AnimatedVisibility(visible = showArticlePicker) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(SlateBg)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "點選要追蹤的文章（置底優先）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    IconButton(
                                        onClick = { showArticlePicker = false },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "關閉文章列表", modifier = Modifier.size(16.dp))
                                    }
                                }

                                if (isLoadingArticles) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                        Text("讀取文章列表中…", style = MaterialTheme.typography.bodySmall)
                                    }
                                } else {
                                    articleLoadError?.let { err ->
                                        Text(
                                            text = err,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = StockAmber,
                                            modifier = Modifier.padding(6.dp)
                                        )
                                    }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 280.dp)
                                            .verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        articleList.forEach { item ->
                                            val isSelected = selectedArticleUrl == item.url
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(
                                                        if (isSelected) AccentCyan.copy(alpha = 0.22f)
                                                        else SlateSurface
                                                    )
                                                    .clickable {
                                                        selectedArticleUrl = item.url
                                                        selectedArticleTitle = item.title
                                                        showArticlePicker = false
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                val badgeText = item.pushCount.ifBlank { " " }
                                                val badgeColor = when {
                                                    badgeText == "爆" -> StockRed
                                                    badgeText.startsWith("X") -> Color(0xFF94A3B8)
                                                    badgeText.toIntOrNull() != null -> StockAmber
                                                    else -> StockGreen
                                                }
                                                Text(
                                                    text = badgeText,
                                                    color = badgeColor,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 12.sp,
                                                    modifier = Modifier.width(28.dp)
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = if (item.isPinned) "[置底] ${item.title}" else item.title,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = if (item.isPinned) StockAmber else MaterialTheme.colorScheme.onSurface,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = "${item.author} · ${item.date}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    prevPageUrl?.let { prev ->
                                        TextButton(
                                            onClick = { loadArticles(pageUrl = prev, useKeyword = false) },
                                            modifier = Modifier.align(Alignment.End)
                                        ) {
                                            Text("載入上一頁")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // === Overlay Display Mode & Appearance Card ===
            Card(
                colors = CardDefaults.cardColors(containerColor = SlateSurface),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "懸浮顯示模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = config.overlayMode == OverlayMode.SCROLL_DANMAKU,
                            onClick = { applyConfig(config.copy(overlayMode = OverlayMode.SCROLL_DANMAKU)) },
                            label = { Text("滾動彈幕", fontSize = 12.sp) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = config.overlayMode == OverlayMode.RIGHT_SIDEBAR,
                            onClick = { applyConfig(config.copy(overlayMode = OverlayMode.RIGHT_SIDEBAR)) },
                            label = { Text("右側聊天室", fontSize = 12.sp) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = config.overlayMode == OverlayMode.BOTTOM_BAR,
                            onClick = { applyConfig(config.copy(overlayMode = OverlayMode.BOTTOM_BAR)) },
                            label = { Text("底部推文", fontSize = 12.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Mode-specific settings
                    when (config.overlayMode) {
                        OverlayMode.SCROLL_DANMAKU -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChip(
                                    selected = config.scrollDirection == ScrollDirection.RIGHT_TO_LEFT,
                                    onClick = { applyConfig(config.copy(scrollDirection = ScrollDirection.RIGHT_TO_LEFT)) },
                                    label = { Text("右 → 左（B站/巴哈）") },
                                    modifier = Modifier.weight(1f)
                                )
                                FilterChip(
                                    selected = config.scrollDirection == ScrollDirection.LEFT_TO_RIGHT,
                                    onClick = { applyConfig(config.copy(scrollDirection = ScrollDirection.LEFT_TO_RIGHT)) },
                                    label = { Text("左 → 右") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            SliderSetting(
                                label = "滾動速度（越短越快）",
                                valueText = "${"%.1f".format(config.scrollDurationSec)} 秒",
                                value = config.scrollDurationSec,
                                valueRange = 3f..16f,
                                onValueChange = { applyConfig(config.copy(scrollDurationSec = it)) }
                            )
                            SliderSetting(
                                label = "彈幕涵蓋高度",
                                valueText = "${(config.areaFraction * 100).toInt()}%",
                                value = config.areaFraction,
                                valueRange = 0.15f..1.0f,
                                onValueChange = { applyConfig(config.copy(areaFraction = it)) }
                            )
                            SliderSetting(
                                label = "頂部距離（避開狀態列）",
                                valueText = "${config.topOffsetDp.toInt()} dp",
                                value = config.topOffsetDp,
                                valueRange = 0f..160f,
                                onValueChange = { applyConfig(config.copy(topOffsetDp = it)) }
                            )
                        }

                        OverlayMode.RIGHT_SIDEBAR -> {
                            SliderSetting(
                                label = "推文自動消失時間",
                                valueText = "${config.messageLifetimeSec.toInt()} 秒",
                                value = config.messageLifetimeSec,
                                valueRange = 3f..60f,
                                onValueChange = { applyConfig(config.copy(messageLifetimeSec = it)) }
                            )
                            SliderSetting(
                                label = "右側欄寬度",
                                valueText = "${(config.sidebarWidthFraction * 100).toInt()}%",
                                value = config.sidebarWidthFraction,
                                valueRange = 0.20f..0.55f,
                                onValueChange = { applyConfig(config.copy(sidebarWidthFraction = it)) }
                            )
                            SliderSetting(
                                label = "背景底色濃度",
                                valueText = "${(config.backgroundAlpha * 100).toInt()}%",
                                value = config.backgroundAlpha,
                                valueRange = 0f..0.85f,
                                onValueChange = { applyConfig(config.copy(backgroundAlpha = it)) }
                            )
                            SliderSetting(
                                label = "最多同時顯示則數",
                                valueText = "${config.maxVisibleMessages} 則",
                                value = config.maxVisibleMessages.toFloat(),
                                valueRange = 3f..15f,
                                onValueChange = { applyConfig(config.copy(maxVisibleMessages = it.roundToInt())) }
                            )
                            SliderSetting(
                                label = "頂部距離",
                                valueText = "${config.topOffsetDp.toInt()} dp",
                                value = config.topOffsetDp,
                                valueRange = 0f..160f,
                                onValueChange = { applyConfig(config.copy(topOffsetDp = it)) }
                            )
                            SliderSetting(
                                label = "底部距離",
                                valueText = "${config.bottomOffsetDp.toInt()} dp",
                                value = config.bottomOffsetDp,
                                valueRange = 0f..160f,
                                onValueChange = { applyConfig(config.copy(bottomOffsetDp = it)) }
                            )
                        }

                        OverlayMode.BOTTOM_BAR -> {
                            Text(
                                text = "小技巧：Fold 6 展開看 16:9 球賽時，上下會有黑邊，調低底部距離就能放在黑邊區完全不擋畫面！",
                                style = MaterialTheme.typography.bodySmall,
                                color = AccentCyan
                            )
                            SliderSetting(
                                label = "推文自動消失時間",
                                valueText = "${config.messageLifetimeSec.toInt()} 秒",
                                value = config.messageLifetimeSec,
                                valueRange = 3f..60f,
                                onValueChange = { applyConfig(config.copy(messageLifetimeSec = it)) }
                            )
                            SliderSetting(
                                label = "底部區域最大高度",
                                valueText = "${(config.bottomAreaFraction * 100).toInt()}%",
                                value = config.bottomAreaFraction,
                                valueRange = 0.10f..0.45f,
                                onValueChange = { applyConfig(config.copy(bottomAreaFraction = it)) }
                            )
                            SliderSetting(
                                label = "背景底色濃度",
                                valueText = "${(config.backgroundAlpha * 100).toInt()}%",
                                value = config.backgroundAlpha,
                                valueRange = 0f..0.85f,
                                onValueChange = { applyConfig(config.copy(backgroundAlpha = it)) }
                            )
                            SliderSetting(
                                label = "最多顯示則數",
                                valueText = "${config.bottomMaxMessages} 則",
                                value = config.bottomMaxMessages.toFloat(),
                                valueRange = 1f..6f,
                                onValueChange = { applyConfig(config.copy(bottomMaxMessages = it.roundToInt())) }
                            )
                            SliderSetting(
                                label = "底部距離",
                                valueText = "${config.bottomOffsetDp.toInt()} dp",
                                value = config.bottomOffsetDp,
                                valueRange = 0f..160f,
                                onValueChange = { applyConfig(config.copy(bottomOffsetDp = it)) }
                            )
                        }
                    }

                    HorizontalDivider(color = SlateSurfaceAlt)

                    // Shared controls
                    SliderSetting(
                        label = "字體大小",
                        valueText = "${config.textSizeSp.toInt()} sp",
                        value = config.textSizeSp,
                        valueRange = 12f..28f,
                        onValueChange = { applyConfig(config.copy(textSizeSp = it)) }
                    )
                    SliderSetting(
                        label = "文字透明度",
                        valueText = "${(config.opacity * 100).toInt()}%",
                        value = config.opacity,
                        valueRange = 0.25f..1.0f,
                        onValueChange = { applyConfig(config.copy(opacity = it)) }
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Text(
                            text = "Android 12 以上為了讓觸控能穿透彈幕（仍可按影片暫停 / 快轉），系統限制懸浮層最高 80% 不透明。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    SliderSetting(
                        label = "推文刷新間隔（WebSocket 可設 1 秒真即時）",
                        valueText = "${"%.1f".format(config.refreshIntervalSec)} 秒",
                        value = config.refreshIntervalSec,
                        valueRange = 1.0f..10f,
                        onValueChange = { applyConfig(config.copy(refreshIntervalSec = it)) }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("顯示推文者 ID", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "關閉可節省空間，只看推文內容",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.showAuthor,
                            onCheckedChange = { applyConfig(config.copy(showAuthor = it)) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("顯示推文圖片縮圖", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "支援 imgur / meee / X 圖片與直連 HTTPS 圖檔",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.showImages,
                            onCheckedChange = { applyConfig(config.copy(showImages = it)) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("啟動時先顯示最新幾則推文", style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = config.showLatestOnStart,
                            onCheckedChange = { applyConfig(config.copy(showLatestOnStart = it)) }
                        )
                    }
                }
            }

            // === Recent Pushes Log Card ===
            if (recentPushes.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateSurface),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "最近收到的推文（${recentPushes.size}）",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        recentPushes.take(15).forEach { push ->
                            val tagColor = when (push.tag) {
                                PushTag.PUSH -> StockGreen
                                PushTag.BOO -> StockRed
                                PushTag.ARROW -> StockAmber
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top
                            ) {
                                Text(
                                    text = push.tag.symbol,
                                    color = tagColor,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    modifier = Modifier.width(22.dp)
                                )
                                val contentDisplay = if (config.showAuthor && push.author.isNotBlank()) {
                                    "${push.author}: ${push.content}"
                                } else {
                                    push.content
                                }
                                val hasImg = ImageUrlExtractor.extract(push.content) != null
                                Text(
                                    text = if (hasImg) "$contentDisplay [圖]" else contentDisplay,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                if (push.timestamp.isNotBlank()) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = push.timestamp.takeLast(5),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // === Collapsible BBS Terminal Debug Preview (WebSocket mode) ===
            if (status.screenPreview.isNotBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateSurface),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "BBS 終端機畫面預覽（除錯用）",
                                style = MaterialTheme.typography.titleSmall
                            )
                            IconButton(onClick = { showTerminalPreview = !showTerminalPreview }) {
                                Icon(
                                    imageVector = if (showTerminalPreview) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = "展開或收合終端機預覽"
                                )
                            }
                        }
                        AnimatedVisibility(visible = showTerminalPreview) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black)
                                    .horizontalScroll(rememberScrollState())
                                    .padding(10.dp)
                            ) {
                                Text(
                                    text = status.screenPreview,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    color = Color(0xFFD1FAE5)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StatusBadge(state: ConnectionState) {
    val (label, color) = when (state) {
        ConnectionState.MONITORING -> "即時監控中" to StockGreen
        ConnectionState.CONNECTING,
        ConnectionState.LOGGING_IN,
        ConnectionState.ENTERING_BOARD,
        ConnectionState.OPENING_ARTICLE,
        ConnectionState.RECONNECTING -> "連線中" to StockAmber
        ConnectionState.ERROR -> "錯誤" to StockRed
        ConnectionState.IDLE -> "待命中" to Color(0xFF94A3B8)
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = color,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun SliderSetting(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, style = MaterialTheme.typography.bodySmall)
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = AccentCyan,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange
        )
    }
}
