package com.aurallis.core

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-featured LAN-only SMB2/SMB3 NAS Library configuration dialog:
 * - Saved NAS profiles (tap to switch/reconnect, rescan, edit, delete)
 * - Automatic LAN discovery (mDNS _smb._tcp. + fast /24 TCP:445 probe)
 * - Authentication (Guest/Anonymous or Username/Password/Domain)
 * - Share enumeration via DCE/RPC IPC$\srvsvc + manual share entry fallback
 * - Optional interactive subfolder browser inside selected share
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SmbLibraryDialog(
    uiState: PlaybackUiState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var editingId by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var portStr by remember { mutableStateOf("445") }
    var shareName by remember { mutableStateOf("") }
    var subPath by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var guest by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var editingEnabled by remember { mutableStateOf(true) }
    var showPassword by remember { mutableStateOf(false) }

    var discovering by remember { mutableStateOf(false) }
    var discoveredHosts by remember { mutableStateOf<List<DiscoveredSmbHost>>(emptyList()) }

    var loadingShares by remember { mutableStateOf(false) }
    var availableShares by remember { mutableStateOf<List<String>>(emptyList()) }

    var browsingDirs by remember { mutableStateOf(false) }
    var showDirBrowser by remember { mutableStateOf(false) }
    var browserPathSegs by remember { mutableStateOf<List<String>>(emptyList()) }
    var browserDirs by remember { mutableStateOf<List<String>>(emptyList()) }

    var statusMsg by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var testingAndSaving by remember { mutableStateOf(false) }

    fun loadIntoForm(cfg: SmbServerConfig) {
        editingId = cfg.id
        host = cfg.host
        portStr = cfg.port.toString()
        shareName = cfg.shareName
        subPath = cfg.subPath
        label = cfg.label
        guest = cfg.guest
        username = cfg.username
        password = cfg.password
        domain = cfg.domain
        editingEnabled = cfg.enabled
        availableShares = emptyList()
        showDirBrowser = false
        errorMsg = null
        statusMsg = tr("「${cfg.displayTitle}」を編集中", "Editing \"${cfg.displayTitle}\"")
    }

    fun clearForm() {
        editingId = ""
        host = ""
        portStr = "445"
        shareName = ""
        subPath = ""
        label = ""
        guest = false
        username = ""
        password = ""
        domain = ""
        editingEnabled = true
        availableShares = emptyList()
        showDirBrowser = false
        errorMsg = null
        statusMsg = null
    }

    fun buildTempConfig(): SmbServerConfig = SmbServerConfig(
        id = editingId,
        label = label.trim(),
        host = SmbSecurity.normalizeHost(host),
        port = portStr.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 445,
        shareName = shareName.trim().trim('\\', '/'),
        subPath = subPath.trim().trim('\\', '/'),
        username = username.trim(),
        password = password,
        domain = domain.trim(),
        guest = guest,
        enabled = editingEnabled
    )

    fun refreshBrowserDirs(targetSegs: List<String>) {
        val cfg = buildTempConfig()
        if (cfg.host.isBlank() || cfg.shareName.isBlank()) {
            errorMsg = tr("先にホストと共有フォルダ名を指定してください", "Enter a host and share name first")
            return
        }
        browsingDirs = true
        errorMsg = null
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    SmbClientManager.listSubdirectories(cfg, targetSegs.joinToString("\\"))
                }
            }
            browsingDirs = false
            res.onSuccess { dirs ->
                browserPathSegs = targetSegs
                browserDirs = dirs
                showDirBrowser = true
            }.onFailure { err ->
                errorMsg = tr(
                    "フォルダ一覧取得エラー: ${err.message ?: err.javaClass.simpleName}",
                    "Failed to list folders: ${err.message ?: err.javaClass.simpleName}"
                )
            }
        }
    }

    val tfColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AurallisColors.Gold,
        unfocusedBorderColor = AurallisColors.BorderControl,
        focusedTextColor = AurallisColors.TextPrimary,
        unfocusedTextColor = AurallisColors.TextPrimary,
        focusedContainerColor = AurallisColors.BgOled,
        unfocusedContainerColor = AurallisColors.BgOled,
        focusedLabelColor = AurallisColors.GoldBright,
        unfocusedLabelColor = AurallisColors.TextMuted
    )

    // Full-screen Compose modal overlay with mathematically symmetric top/bottom spacing
    // (avoids Android 15 Dialog window double-status-bar / bottom-shifted layout bugs)
    BackHandler(enabled = true) { onDismiss() }

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val symmetricVerticalPad = maxOf(topInset, bottomInset) + 20.dp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() }
            ) { onDismiss() }
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = symmetricVerticalPad),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 540.dp)
                    .heightIn(max = (maxHeight * 0.94f).coerceAtMost(720.dp))
                    .clip(RoundedCornerShape(16.dp))
                    .background(AurallisColors.BgHeader)
                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(16.dp))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) {}
                    .padding(16.dp)
            ) {
                // Dialog header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ServerIcon(color = AurallisColors.GoldBright, modifier = Modifier.size(22.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = tr("NAS / SMB 共有ライブラリ", "NAS / SMB Shared Library"),
                                color = AurallisColors.GoldBright,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = tr("SMB2 / SMB3 • 任意 IP 対応 • 8MB 先読みキャッシュ", "SMB2 / SMB3 • Any IP supported • 8 MB read-ahead cache"),
                                color = AurallisColors.TextMuted,
                                fontSize = 10.sp
                            )
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("✕", color = AurallisColors.TextSecondary, fontSize = 16.sp)
                    }
                }

                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 1. Saved SMB Servers (multiple simultaneous enabled shares supported)
                    if (uiState.smbServers.isNotEmpty()) {
                        AurallisCard(title = tr("登録済み NAS / SMB サーバー（複数同時有効可）", "Saved NAS / SMB Servers (multiple active supported)")) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                uiState.smbServers.forEach { srv ->
                                    val isEnabled = srv.enabled
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (isEnabled) AurallisColors.GoldDarkBg.copy(alpha = 0.45f) else AurallisColors.BgControl)
                                            .border(
                                                1.dp,
                                                if (isEnabled) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                                RoundedCornerShape(10.dp)
                                            )
                                            .padding(10.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                                Text(
                                                    text = srv.displayTitle,
                                                    color = if (isEnabled) AurallisColors.GoldBright else AurallisColors.TextMuted,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                val sub = buildString {
                                                    append("smb://${srv.host}")
                                                    if (srv.port != 445) append(":${srv.port}")
                                                    append("/${srv.shareName}")
                                                    if (srv.subPath.isNotBlank()) append("/${srv.subPath}")
                                                    append(if (srv.guest || srv.username.isBlank()) tr(" (ゲスト)", " (Guest)") else " (${srv.username})")
                                                }
                                                Text(
                                                    text = sub,
                                                    color = AurallisColors.TextSecondary,
                                                    fontSize = 10.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Switch(
                                                checked = isEnabled,
                                                onCheckedChange = { en ->
                                                    AudioPlaybackEngine.setSmbServerEnabled(context, srv.id, en)
                                                }
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            OutlinedButton(
                                                onClick = {
                                                    AudioPlaybackEngine.connectAndLoadSmbLibrary(context, srv.copy(enabled = true), forceRescan = true)
                                                    onDismiss()
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                modifier = Modifier.height(30.dp)
                                            ) {
                                                Text(tr("再スキャン", "Rescan"), color = AurallisColors.GoldBright, fontSize = 10.sp)
                                            }
                                            OutlinedButton(
                                                onClick = { loadIntoForm(srv) },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                modifier = Modifier.height(30.dp)
                                            ) {
                                                Text(tr("編集", "Edit"), color = AurallisColors.TextPrimary, fontSize = 10.sp)
                                            }
                                            OutlinedButton(
                                                onClick = { AudioPlaybackEngine.deleteSmbServer(srv.id) },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                modifier = Modifier.height(30.dp)
                                            ) {
                                                Text(tr("登録解除", "Remove"), color = AurallisColors.DangerRed, fontSize = 10.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2. Add / Edit Server Card
                    AurallisCard(
                        title = if (editingId.isBlank()) tr("新規 SMB サーバー追加", "Add SMB Server") else tr("SMB サーバー設定を編集", "Edit SMB Server"),
                        trailing = if (editingId.isNotBlank()) {
                            {
                                Text(
                                    text = tr("新規作成へ", "New Server"),
                                    color = AurallisColors.Gold,
                                    fontSize = 11.sp,
                                    modifier = Modifier.clickable { clearForm() }
                                )
                            }
                        } else null
                    ) {
                        // Auto-discover LAN SMB servers
                        OutlinedButton(
                            onClick = {
                                if (discovering) return@OutlinedButton
                                discovering = true
                                errorMsg = null
                                statusMsg = tr("LAN 内の SMB サーバーを検索中...", "Scanning LAN for SMB servers...")
                                discoveredHosts = emptyList()
                                scope.launch {
                                    val found = withContext(Dispatchers.IO) {
                                        SmbLanDiscovery.discoverLanServers(context) { partial ->
                                            scope.launch { discoveredHosts = partial }
                                        }
                                    }
                                    discoveredHosts = found
                                    discovering = false
                                    statusMsg = if (found.isEmpty()) {
                                        tr(
                                            "自動検出で見つかりませんでした（下の欄へ IP アドレスを直接入力できます）",
                                            "No servers found automatically (you can enter an IP address below)"
                                        )
                                    } else {
                                        tr(
                                            "${found.size} 台の LAN サーバーを検出しました（タップで入力）",
                                            "Found ${found.size} LAN server(s) (tap to fill)"
                                        )
                                    }
                                }
                            },
                            enabled = !discovering,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (discovering) tr("LAN 内を検索中...", "Scanning LAN...") else tr("LAN 内の SMB サーバーを自動検索", "Auto-Discover LAN SMB Servers"),
                                color = AurallisColors.IceBlue,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        if (discoveredHosts.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                discoveredHosts.forEach { h ->
                                    val sel = host.trim() == h.host
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(
                                                1.dp,
                                                if (sel) AurallisColors.Gold else AurallisColors.BorderControl,
                                                RoundedCornerShape(8.dp)
                                            )
                                            .clickable {
                                                host = h.host
                                                portStr = h.port.toString()
                                                if (label.isBlank() && h.name != h.host) label = h.name
                                                errorMsg = null
                                            }
                                            .padding(horizontal = 9.dp, vertical = 5.dp)
                                    ) {
                                        val txt = if (h.name != h.host) "${h.name} (${h.host})" else h.host
                                        Text(
                                            text = txt,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Host + Port row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = host,
                                onValueChange = { host = it; errorMsg = null },
                                label = { Text(tr("IP / ホスト名", "IP / Hostname"), fontSize = 11.sp) },
                                placeholder = { Text("192.168.1.10 / nas.example.com", color = AurallisColors.TextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                colors = tfColors,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = portStr,
                                onValueChange = { s -> portStr = s.filter { it.isDigit() }.take(5) },
                                label = { Text(tr("ポート", "Port"), fontSize = 11.sp) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = tfColors,
                                modifier = Modifier.width(86.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Guest / Auth toggle
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(tr("ゲスト / 匿名ログイン", "Guest / Anonymous Login"), color = AurallisColors.TextPrimary, fontSize = 12.sp)
                            Switch(checked = guest, onCheckedChange = { guest = it })
                        }

                        if (!guest) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = username,
                                    onValueChange = { username = it },
                                    label = { Text(tr("ユーザー名", "Username"), fontSize = 11.sp) },
                                    singleLine = true,
                                    colors = tfColors,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = domain,
                                    onValueChange = { domain = it },
                                    label = { Text(tr("ドメイン(任意)", "Domain (optional)"), fontSize = 11.sp) },
                                    singleLine = true,
                                    colors = tfColors,
                                    modifier = Modifier.width(120.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text(tr("パスワード", "Password"), fontSize = 11.sp) },
                                singleLine = true,
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    Text(
                                        text = if (showPassword) tr("隠す", "Hide") else tr("表示", "Show"),
                                        color = AurallisColors.Gold,
                                        fontSize = 11.sp,
                                        modifier = Modifier
                                            .clickable { showPassword = !showPassword }
                                            .padding(horizontal = 8.dp)
                                    )
                                },
                                colors = tfColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Fetch shares button
                        OutlinedButton(
                            onClick = {
                                if (loadingShares) return@OutlinedButton
                                val cleanHost = SmbSecurity.normalizeHost(host)
                                if (cleanHost.isBlank()) {
                                    errorMsg = tr("先に IP アドレスまたはホスト名を入力してください", "Enter an IP address or hostname first")
                                    return@OutlinedButton
                                }
                                loadingShares = true
                                errorMsg = null
                                statusMsg = tr("共有フォルダ一覧を取得中...", "Fetching shared folders...")
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        runCatching {
                                            SmbClientManager.listShares(
                                                host = cleanHost,
                                                port = portStr.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 445,
                                                username = username.trim(),
                                                password = password,
                                                domain = domain.trim(),
                                                guest = guest
                                            )
                                        }
                                    }
                                    loadingShares = false
                                    res.onSuccess { list ->
                                        availableShares = list
                                        statusMsg = if (list.isEmpty()) {
                                            tr(
                                                "共有が見つかりませんでした（共有フォルダ名を直接入力してください）",
                                                "No shares found (enter the share name manually)"
                                            )
                                        } else {
                                            tr(
                                                "${list.size} 件の共有フォルダを取得しました（タップで選択）",
                                                "Found ${list.size} shared folder(s) (tap to select)"
                                            )
                                        }
                                    }.onFailure { err ->
                                        errorMsg = tr(
                                            "共有一覧取得エラー: ${err.message ?: err.javaClass.simpleName}（共有フォルダ名の直接入力も可能です）",
                                            "Failed to list shares: ${err.message ?: err.javaClass.simpleName} (you can also enter the share name manually)"
                                        )
                                        statusMsg = null
                                    }
                                }
                            },
                            enabled = !loadingShares,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (loadingShares) tr("共有フォルダを取得中...", "Fetching shares...") else tr("共有フォルダ一覧を取得", "List Shared Folders"),
                                color = AurallisColors.GoldBright,
                                fontSize = 12.sp
                            )
                        }

                        if (availableShares.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                availableShares.forEach { sh ->
                                    val sel = shareName.trim().equals(sh, ignoreCase = true)
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(
                                                1.dp,
                                                if (sel) AurallisColors.Gold else AurallisColors.BorderControl,
                                                RoundedCornerShape(8.dp)
                                            )
                                            .clickable {
                                                shareName = sh
                                                subPath = ""
                                                showDirBrowser = false
                                                errorMsg = null
                                            }
                                            .padding(horizontal = 10.dp, vertical = 5.dp)
                                    ) {
                                        Text(
                                            text = sh,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Share name + Subpath + Folder browser
                        OutlinedTextField(
                            value = shareName,
                            onValueChange = { shareName = it; errorMsg = null },
                            label = { Text(tr("共有フォルダ名（必須）", "Share Name (required)"), fontSize = 11.sp) },
                            placeholder = { Text(tr("例: music", "e.g. music"), color = AurallisColors.TextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            colors = tfColors,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = subPath,
                                onValueChange = { subPath = it },
                                label = { Text(tr("サブフォルダ（任意）", "Subfolder (optional)"), fontSize = 11.sp) },
                                placeholder = { Text(tr("例: Hi-Res/FLAC", "e.g. Hi-Res/FLAC"), color = AurallisColors.TextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                colors = tfColors,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = {
                                    val initSegs = subPath.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
                                    refreshBrowserDirs(initSegs)
                                },
                                enabled = !browsingDirs,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                            ) {
                                Text(if (browsingDirs) "..." else tr("参照", "Browse"), color = AurallisColors.GoldBright, fontSize = 11.sp)
                            }
                        }

                        // Inline subfolder browser
                        if (showDirBrowser) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AurallisColors.BgOled)
                                    .border(1.dp, AurallisColors.GoldDim, RoundedCornerShape(10.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "/" + (listOf(shareName.trim()) + browserPathSegs).joinToString("/"),
                                        color = AurallisColors.GoldBright,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (browserPathSegs.isNotEmpty()) {
                                        Text(
                                            text = tr("上へ", "Up"),
                                            color = AurallisColors.IceBlue,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .clickable { refreshBrowserDirs(browserPathSegs.dropLast(1)) }
                                                .padding(horizontal = 6.dp)
                                        )
                                    }
                                    Text(
                                        text = tr("ここを選択", "Select Here"),
                                        color = AurallisColors.Emerald,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(AurallisColors.EmeraldBg)
                                            .clickable {
                                                subPath = browserPathSegs.joinToString("/")
                                                showDirBrowser = false
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                                if (browserDirs.isEmpty()) {
                                    Text(tr("（サブフォルダなし）", "(No subfolders)"), color = AurallisColors.TextMuted, fontSize = 11.sp)
                                } else {
                                    browserDirs.take(30).forEach { d ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(AurallisColors.BgCard)
                                                .clickable { refreshBrowserDirs(browserPathSegs + d) }
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            FolderIcon(color = AurallisColors.Gold, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = d,
                                                color = AurallisColors.TextPrimary,
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text("›", color = AurallisColors.GoldDim, fontSize = 14.sp)
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        OutlinedTextField(
                            value = label,
                            onValueChange = { label = it },
                            label = { Text(tr("表示名（任意）", "Display Name (optional)"), fontSize = 11.sp) },
                            placeholder = { Text(tr("例: リビング NAS", "e.g. Living Room NAS"), color = AurallisColors.TextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            colors = tfColors,
                            modifier = Modifier.fillMaxWidth()
                        )

                        statusMsg?.let { msg ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(msg, color = AurallisColors.IceBlue, fontSize = 11.sp, lineHeight = 15.sp)
                        }
                        errorMsg?.let { err ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(err, color = AurallisColors.Amber, fontSize = 11.sp, lineHeight = 15.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Primary Connect & Load button
                Button(
                    onClick = {
                        if (testingAndSaving) return@Button
                        val cfg = buildTempConfig()
                        if (cfg.host.isBlank()) {
                            errorMsg = tr("IP アドレスまたはホスト名を入力してください", "Please enter an IP address or hostname")
                            return@Button
                        }
                        if (cfg.shareName.isBlank()) {
                            errorMsg = tr("共有フォルダ名を入力または一覧から選択してください", "Please enter or select a share name")
                            return@Button
                        }
                        testingAndSaving = true
                        errorMsg = null
                        statusMsg = tr("SMB サーバー接続を確認中...", "Testing SMB server connection...")
                        scope.launch {
                            val check = withContext(Dispatchers.IO) {
                                runCatching {
                                    // Verify host reachability, authentication, and share accessibility before closing dialog
                                    SmbClientManager.listSubdirectories(cfg, cfg.subPath)
                                }
                            }
                            testingAndSaving = false
                            check.onSuccess {
                                AudioPlaybackEngine.connectAndLoadSmbLibrary(context, cfg.copy(enabled = true), forceRescan = true)
                                onDismiss()
                            }.onFailure { err ->
                                errorMsg = tr(
                                    "接続失敗: ${err.message ?: err.javaClass.simpleName}",
                                    "Connection failed: ${err.message ?: err.javaClass.simpleName}"
                                )
                                statusMsg = null
                            }
                        }
                    },
                    enabled = !testingAndSaving,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AurallisColors.Gold,
                        contentColor = AurallisColors.BgChassis
                    )
                ) {
                    Text(
                        text = if (testingAndSaving) tr("接続を確認中...", "Testing connection...") else tr("接続 ＆ ライブラリを読み込む", "Connect & Load Library"),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}
