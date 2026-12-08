package vn.scamshield

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun MessageMonitorScreen(c: Context, openSocialSettings: () -> Unit, back: () -> Unit) {
    var channel by remember { mutableStateOf("sms") }
    var identifier by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    var autoContextEnabled by remember { mutableStateOf(ConversationAiMonitor.isEnabled(c)) }
    var askAutoContextConsent by remember { mutableStateOf(false) }
    var importTargetId by remember { mutableStateOf("") }
    var socialAppPackage by remember { mutableStateOf("") }
    var appExpanded by remember { mutableStateOf(false) }
    var askNotificationAccess by remember { mutableStateOf(false) }
    var journalTarget by remember { mutableStateOf<MonitoredTarget?>(null) }
    var aiAnalysisLoading by remember { mutableStateOf(false) }
    var aiAnalysisMessage by remember { mutableStateOf("") }
    var pendingAppConsent by remember { mutableStateOf("") }
    var pendingVirusTotalConsent by remember { mutableStateOf("") }

    var showAppPicker by remember { mutableStateOf(false) }
    var appPickerQuery by remember { mutableStateOf("") }
    var appCatalogRefresh by remember { mutableIntStateOf(0) }

    val allLaunchableApps = remember(c, appCatalogRefresh) {
        ChatAppCatalog.installedLaunchableApps(c)
    }
    val installedSocialApps = remember(c, appCatalogRefresh) {
        val byPackage = allLaunchableApps.associateBy { it.packageName }
        val discovered = ChatAppCatalog.discoverMessagingApps(c, allLaunchableApps)
            .map { it.packageName to it.label }
        val configured = AppChatMonitor.configuredPackages(c).mapNotNull { pkg ->
            byPackage[pkg]?.let { it.packageName to it.label }
        }
        (discovered + configured).distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }
    val appPickerChoices = remember(allLaunchableApps, installedSocialApps, appPickerQuery) {
        val alreadyListed = installedSocialApps.map { it.first }.toSet()
        allLaunchableApps.filter { app ->
            app.packageName !in alreadyListed &&
                (appPickerQuery.isBlank() ||
                    app.label.contains(appPickerQuery, ignoreCase = true) ||
                    app.packageName.contains(appPickerQuery, ignoreCase = true))
        }.take(120)
    }
    LaunchedEffect(installedSocialApps) {
        if (socialAppPackage.isBlank() || installedSocialApps.none { it.first == socialAppPackage }) {
            socialAppPackage = installedSocialApps.firstOrNull()?.first.orEmpty()
        }
    }

    val targets = remember(refresh) { MonitorStore.targets(c) }
    val accessibilityServiceEnabled = remember(refresh) { ChatAccessibilityService.isServiceEnabled(c) }
    val appChatMonitoringEnabled = remember(refresh) { AppChatMonitor.enabledPackages(c).isNotEmpty() }
    // Chỉ lấy COUNT và ba tin gần nhất của mỗi mục; không tải toàn bộ bảng 10.000 tin mỗi lần refresh.
    val targetMessageCounts = remember(refresh, targets) {
        targets.associate { it.id to MonitorStore.messageCount(c, it.id) }
    }
    val notificationPermissionGranted = Build.VERSION.SDK_INT < 33 ||
        c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val journalMessages = remember(journalTarget?.id, refresh) {
        journalTarget?.let { MonitorStore.messages(c, it.id).takeLast(500) }.orEmpty()
    }
    val journalAnalysis = remember(journalTarget?.id, refresh) {
        journalTarget?.let { MonitorStore.latestConversationAnalysis(c, it.id) }
    }
    val journalConversationKey = remember(journalTarget?.id, refresh) {
        journalTarget?.let { MonitorStore.latestConversationKey(c, it.id) }
    }
    val journalAiPending = remember(journalTarget?.id, refresh, journalConversationKey) {
        journalTarget?.let { target ->
            journalConversationKey?.let { key -> ConversationAiMonitor.isPending(c, target.id, key) }
        } ?: false
    }
    val journalAiPendingError = remember(journalTarget?.id, refresh, journalConversationKey) {
        journalTarget?.let { target ->
            journalConversationKey?.let { key -> ConversationAiMonitor.pendingError(c, target.id, key) }
        }.orEmpty()
    }
    val journalLatestTimestamp = remember(journalTarget?.id, refresh) {
        journalTarget?.let { MonitorStore.latestConversationKey(c, it.id) }?.let { key ->
            journalTarget?.let { target ->
                MonitorStore.recentMessages(c, target.id, key, 1).lastOrNull()?.timestamp
            }
        } ?: 0L
    }
    val smsPermission = remember(c, refresh) {
        c.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
    }
    val receiveSmsPermission = remember(c, refresh) {
        c.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
    }

    val receivePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        message = if (granted) "Đã cấp quyền nhận SMS mới từ số đang theo dõi."
            else "Bạn chưa cấp quyền nhận SMS mới; lịch sử cũ vẫn có thể nhập riêng nếu có READ_SMS."
        refresh++
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        message = if (granted) {
            "Đã cấp quyền hiển thị cảnh báo của ScamShield."
        } else {
            "Chưa được cấp quyền hiển thị thông báo; ScamShield không thể hiện cảnh báo trên thanh thông báo."
        }
        refresh++
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(5000)
            refresh++
        }
    }

    val importPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val targetId = importTargetId
        if (granted && targetId.isNotBlank()) {
            try {
                val count = MonitorStore.importSmsHistory(c, targetId)
                message = "Đã nhập $count SMS lịch sử mới vào bộ theo dõi trên máy."
            } catch (e: Exception) {
                message = "Không thể nhập lịch sử SMS: ${e.message ?: "lỗi quyền truy cập"}"
            }
            refresh++
        } else if (!granted) {
            message = "Bạn chưa cấp quyền đọc lịch sử SMS. ScamShield không thể nhập dữ liệu cũ."
        }
    }

    Page("Theo dõi tin nhắn", back) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFFEFF6FF)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, Color(0xFFD6E6FA), RoundedCornerShape(18.dp))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Bảo vệ chat tự động theo ứng dụng", color = C.Text, fontWeight = FontWeight.Bold)
                Text("ScamShield tự phát hiện ứng dụng nhắn tin/mạng xã hội đã cài. Bạn chọn từng ứng dụng để bật; chỉ văn bản đang hiển thị trong ứng dụng đã chọn mới được kiểm tra. Không chụp màn hình.", color = C.Sub, fontSize = 11.sp)
                installedSocialApps.forEach { (pkg, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, modifier = Modifier.weight(1f), color = C.Text)
                        Switch(
                            checked = AppChatMonitor.isEnabled(c, pkg),
                            onCheckedChange = { enabled ->
                                if (!enabled) AppChatMonitor.setEnabled(c, pkg, false)
                                else pendingAppConsent = pkg
                            }
                        )
                    }
                }
                OutlinedButton(
                    onClick = { appPickerQuery = ""; appCatalogRefresh++; showAppPicker = true },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Không thấy ứng dụng? Chọn thêm từ điện thoại") }
                Text(
                    "Danh sách gợi ý có thể gồm cả mạng xã hội. Một số ứng dụng không cung cấp nội dung chat cho Trợ năng, nên ScamShield chỉ đọc được văn bản mà Android cho phép hiển thị.",
                    color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                )
                Divider(color = C.Stroke)
                Text("Tự động kiểm tra link bằng VirusTotal", color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(
                    "Chỉ kiểm tra URL nhìn thấy trong chat của ứng dụng đã bật. ScamShield chỉ gửi URL đã trích xuất, không gửi đoạn chat, người gửi hoặc ảnh.",
                    color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp
                )
                installedSocialApps.forEach { (pkg, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Quét link trong " + label, color = C.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            Text(
                                if (AppChatMonitor.isEnabled(c, pkg)) "Bật độc lập với phân tích nội dung chat" else "Cần bật giám sát chat trước",
                                color = C.Sub, fontSize = 10.sp
                            )
                        }
                        Switch(
                            checked = AppChatMonitor.isVirusTotalLinkScanEnabled(c, pkg),
                            enabled = AppChatMonitor.isEnabled(c, pkg),
                            onCheckedChange = { enabled ->
                                if (!enabled) {
                                    AppChatMonitor.setVirusTotalLinkScanEnabled(c, pkg, false)
                                    refresh++
                                } else {
                                    pendingVirusTotalConsent = pkg
                                }
                            }
                        )
                    }
                }
                if (!accessibilityServiceEnabled) {
                    OutlinedButton(onClick = { c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                        Text("Mở cài đặt Trợ năng Android")
                    }
                }
            }
        }
        if (showAppPicker) {
            AlertDialog(
                onDismissRequest = { showAppPicker = false },
                title = { Text("Chọn ứng dụng đã cài") },
                text = {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 440.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = appPickerQuery,
                            onValueChange = { appPickerQuery = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Tìm theo tên ứng dụng") }
                        )
                        if (appPickerChoices.isEmpty()) {
                            Text(
                                "Không còn ứng dụng phù hợp trong danh sách. Các ứng dụng đã được thêm sẽ xuất hiện ở phần trên.",
                                color = C.Sub,
                                fontSize = 12.sp
                            )
                        } else {
                            LazyColumn(
                                Modifier.fillMaxWidth().heightIn(max = 340.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                itemsIndexed(appPickerChoices) { _, app ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(app.label, color = C.Text, fontSize = 13.sp)
                                            Text(app.packageName, color = C.Sub, fontSize = 9.sp)
                                        }
                                        TextButton(onClick = {
                                            AppChatMonitor.addToCatalog(c, app.packageName)
                                            appCatalogRefresh++
                                            showAppPicker = false
                                            appPickerQuery = ""
                                            refresh++
                                            message = "Đã thêm " + app.label + ". Bật công tắc để cho phép ScamShield giám sát ứng dụng này."
                                        }) { Text("Thêm") }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showAppPicker = false }) { Text("Đóng") }
                }
            )
        }

        if (pendingAppConsent.isNotBlank()) {
            val pkg = pendingAppConsent
            val label = AppChatMonitor.appLabel(c, pkg) ?: "ứng dụng nhắn tin"
            AlertDialog(
                onDismissRequest = { pendingAppConsent = "" },
                title = { Text("Bật phân tích chat trong " + label + "?") },
                text = { Text("ScamShield sẽ đọc văn bản không phải ô nhập đang hiển thị khi ứng dụng ở trước màn hình. Không quét ứng dụng khác. Bạn có thể tắt bất cứ lúc nào.", color = C.Sub) },
                confirmButton = {
                    TextButton(onClick = {
                        AppChatMonitor.setExplainedConsent(c, pkg, true)
                        AppChatMonitor.setEnabled(c, pkg, true)
                        pendingAppConsent = ""
                        if (!ChatAccessibilityService.isServiceEnabled(c)) c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }) { Text("Đồng ý và bật") }
                },
                dismissButton = { TextButton(onClick = { pendingAppConsent = "" }) { Text("Để sau") } }
            )
        }
        if (pendingVirusTotalConsent.isNotBlank()) {
            val pkg = pendingVirusTotalConsent
            val label = AppChatMonitor.appLabel(c, pkg) ?: "ứng dụng nhắn tin"
            AlertDialog(
                onDismissRequest = { pendingVirusTotalConsent = "" },
                title = { Text("Bật kiểm tra link bằng VirusTotal trong " + label + "?") },
                text = {
                    Text(
                        "ScamShield chỉ trích xuất URL đang hiển thị và gửi riêng URL đó qua máy chủ ScamShield tới VirusTotal; không gửi đoạn chat, tên người gửi hay ảnh. " +
                            "VirusTotal có thể lưu và chia sẻ URL được gửi/tra cứu trong tập dữ liệu cộng đồng. Vì vậy ScamShield bỏ qua link có query, fragment hoặc đường dẫn giống mã mời, mã xác thực, đặt lại mật khẩu. " +
                            "Kết quả không phát hiện không bảo đảm link an toàn. Bạn có thể tắt tính năng bất cứ lúc nào.",
                        color = C.Sub
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        AppChatMonitor.setVirusTotalLinkScanEnabled(c, pkg, true)
                        pendingVirusTotalConsent = ""
                        refresh++
                        message = "Đã bật kiểm tra URL trong " + label + ". Chỉ URL được gửi tới máy chủ để tra cứu."
                    }) { Text("Đồng ý và bật") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingVirusTotalConsent = "" }) { Text("Để sau") }
                }
            )
        }
        if (Build.VERSION.SDK_INT >= 33 && !notificationPermissionGranted) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF4DD)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Chưa cấp quyền hiển thị cảnh báo", color = C.Text, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(
                        "Android đang chặn ScamShield gửi thông báo cảnh báo. Quyền Truy cập thông báo để đọc tin nhắn và quyền Hiển thị thông báo là hai quyền riêng biệt.",
                        color = C.Sub, fontSize = 11.sp, lineHeight = 16.sp
                    )
                    Button(
                        onClick = { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Cấp quyền hiển thị cảnh báo") }
                }
            }
        }
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, C.Stroke, RoundedCornerShape(20.dp))
        ) {
            Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Chọn nguồn cần theo dõi", color = C.Text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = channel == "sms", onClick = { channel = "sms" }, label = { Text("SMS") },
                        leadingIcon = { Icon(Icons.Rounded.Sms, null) })
                    FilterChip(selected = channel == "social", onClick = {
                        channel = "social"
                        if (!SocialListener.enabled(c)) askNotificationAccess = true
                    }, label = { Text("Mạng xã hội") },
                        leadingIcon = { Icon(Icons.Rounded.Forum, null) })
                }
                if (channel == "social") {
                    Text("Chọn ứng dụng", color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    ExposedDropdownMenuBox(expanded = appExpanded, onExpandedChange = { appExpanded = it }) {
                        OutlinedTextField(
                            value = installedSocialApps.firstOrNull { it.first == socialAppPackage }?.second
                                ?: if (installedSocialApps.isEmpty()) "Không tìm thấy ứng dụng hỗ trợ" else "Chọn ứng dụng",
                            onValueChange = {},
                            readOnly = true,
                            modifier = Modifier.fillMaxWidth().menuAnchor(),
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = appExpanded) },
                            enabled = installedSocialApps.isNotEmpty(),
                            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                        )
                        ExposedDropdownMenu(expanded = appExpanded, onDismissRequest = { appExpanded = false }) {
                            installedSocialApps.forEach { (pkg, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = {
                                    socialAppPackage = pkg
                                    appExpanded = false
                                })
                            }
                        }
                    }
                    Text(
                        "Chọn đúng ứng dụng nhận tin nhắn: thông báo từ Zalo phải theo dõi bằng Zalo, không phải Facebook. Tên người gửi hoặc tên nhóm cũng phải khớp chính xác.",
                        color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp
                    )
                }
                OutlinedTextField(
                    value = identifier, onValueChange = { identifier = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (channel == "sms") "Số điện thoại người gửi" else "Tên người gửi hiển thị trong thông báo") },
                    placeholder = { Text(if (channel == "sms") "Ví dụ: 09xxxxxxxx" else "Ví dụ: Nguyen Van A") }
                )
                if (channel == "social") {
                    Text(
                        "Nhập chính xác tên người gửi hoặc tiêu đề nhóm/cuộc trò chuyện đang hiện trên thông báo. Android không cho ScamShield xem danh sách tài khoản đăng nhập hay toàn bộ lịch sử chat riêng.",
                        color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp
                    )
                }
                Button(
                    onClick = {
                        val ok = MonitorStore.addTarget(c, channel, identifier, if (channel == "social") socialAppPackage else "")
                        ChatAccessibilityService.refreshPackageFilter(c)
                        message = if (ok) "Đã thêm đối tượng theo dõi. Dữ liệu mới sẽ được lưu cục bộ trên máy."
                            else "Không thêm được: hãy kiểm tra nội dung hoặc đối tượng đã tồn tại."
                        identifier = ""
                        refresh++
                    },
                    enabled = identifier.trim().isNotEmpty() &&
                        (channel != "social" || socialAppPackage.isNotBlank()),
                    modifier = Modifier.fillMaxWidth()
                ) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(7.dp)); Text("Thêm đối tượng theo dõi") }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFFEFF6FF)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, Color(0xFFD6E6FA), RoundedCornerShape(18.dp))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("Quyền truy cập và giới hạn", color = C.Text, fontWeight = FontWeight.Bold)
                Text("• SMS: nhập lịch sử tin nhắn đến của số bạn đã thêm, sau khi cấp quyền đọc SMS. Bộ theo dõi giữ tối đa 10.000 tin nhắn gần nhất trên thiết bị.",
                    color = C.Sub, fontSize = 12.sp, lineHeight = 17.sp)
                Text("• Mạng xã hội: chỉ đọc nội dung được hiển thị trong thông báo mới sau khi bạn tự bật quyền Truy cập thông báo. Android không cho ScamShield xem danh sách tài khoản đăng nhập hoặc toàn bộ lịch sử chat cũ trong Zalo/Messenger.",
                    color = C.Sub, fontSize = 12.sp, lineHeight = 17.sp)
                Text("• Bạn chọn ứng dụng và nhập chính xác tên người gửi hoặc tiêu đề nhóm/cuộc trò chuyện. Chỉ tin khớp ứng dụng và tên đã chọn mới được lưu vào hồ sơ theo dõi.",
                    color = C.Sub, fontSize = 12.sp, lineHeight = 17.sp)
                Text("• Mỗi tin nhắn mới trong hồ sơ theo dõi được ScamShield tự đánh giá ngay trên thiết bị và lưu kết quả vào nhật ký. Cảnh báo cũng tự động xuất hiện khi phát hiện dấu hiệu. Nếu bật phân tích ngữ cảnh tự động, tối đa 12 tin gần nhất của đúng cuộc trò chuyện có thể được gửi tới máy chủ để AI hiểu thêm ngữ cảnh.",
                    color = C.Sub, fontSize = 12.sp, lineHeight = 17.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("ScamShield tự động hiểu ngữ cảnh", color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text("Tự động phân tích ngữ cảnh mới cho các cuộc chat đang theo dõi; có thể tắt bất cứ lúc nào.", color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                    Switch(
                        checked = autoContextEnabled,
                        onCheckedChange = { enabled ->
                            if (!enabled) {
                                ConversationAiMonitor.setEnabled(c, false)
                                autoContextEnabled = false
                                message = "Đã tắt ScamShield tự động hiểu ngữ cảnh."
                            } else if (Store.str(c, "token").isBlank()) {
                                message = "Bạn cần đăng nhập ScamShield trước khi bật phân tích ngữ cảnh tự động."
                            } else {
                                askAutoContextConsent = true
                            }
                        }
                    )
                }
                if (targets.any { it.channel == "sms" } && !receiveSmsPermission) {
                    OutlinedButton(
                        onClick = { receivePermission.launch(Manifest.permission.RECEIVE_SMS) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Sms, null); Spacer(Modifier.width(7.dp))
                        Text("Cho phép nhận SMS mới từ số đã chọn")
                    }
                } else if (targets.any { it.channel == "sms" }) {
                    Text("Đã cấp quyền nhận SMS mới trên thiết bị.", color = C.Mint, fontSize = 11.sp)
                }
                if (!SocialListener.enabled(c)) {
                    OutlinedButton(onClick = openSocialSettings, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.NotificationsActive, null); Spacer(Modifier.width(7.dp))
                        Text("Cấp quyền truy cập thông báo")
                    }
                }
            }
        }

        if (channel == "social" || targets.any { it.channel == "social" }) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFFEFF6FF)),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, Color(0xFFD6E6FA), RoundedCornerShape(18.dp))
            ) {
                Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Trạng thái theo dõi chat", color = C.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "Quyền đọc thông báo: " + if (SocialListener.enabled(c)) "ĐÃ BẬT" else "CHƯA BẬT",
                        color = if (SocialListener.enabled(c)) C.Mint else C.Warn,
                        fontSize = 11.sp, fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Đọc chat đang mở: " + when {
                            !appChatMonitoringEnabled -> "ĐANG TẮT"
                            !accessibilityServiceEnabled -> "CHƯA BẬT DỊCH VỤ TRỢ NĂNG"
                            else -> "ĐÃ BẬT"
                        },
                        color = if (appChatMonitoringEnabled && accessibilityServiceEnabled) C.Mint else C.Warn,
                        fontSize = 11.sp, fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "AI tự động phân tích: " + when {
                            Store.str(c, "token").isBlank() -> "CẦN ĐĂNG NHẬP"
                            !autoContextEnabled -> "ĐANG TẮT"
                            else -> "ĐÃ BẬT"
                        },
                        color = if (Store.str(c, "token").isNotBlank() && autoContextEnabled) C.Mint else C.Warn,
                        fontSize = 11.sp, fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Hiển thị cảnh báo: " + if (notificationPermissionGranted) "ĐÃ CẤP QUYỀN" else "CHƯA CẤP QUYỀN",
                        color = if (notificationPermissionGranted) C.Mint else C.Warn,
                        fontSize = 11.sp, fontWeight = FontWeight.SemiBold
                    )
                    if (!SocialListener.enabled(c)) {
                        Text(
                            "Hãy cấp quyền Truy cập thông báo để nhận tin mới khi Android tạo thông báo cho cuộc chat.",
                            color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                        )
                    }
                    if (!appChatMonitoringEnabled || !accessibilityServiceEnabled) {
                        Text(
                            "Khi bạn đang mở Zalo/Messenger để nhắn trực tiếp, thông báo có thể không xuất hiện. Hãy bật “Đọc chat đang mở” và kích hoạt ScamShield trong Trợ năng Android.",
                            color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                        )
                    }
                    if (Store.str(c, "token").isBlank() || !autoContextEnabled) {
                        Text(
                            "Muốn AI phân tích ngữ cảnh tự động: đăng nhập ScamShield rồi bật “ScamShield tự động hiểu ngữ cảnh”.",
                            color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                        )
                    }
                }
            }
        }

        Text("Đối tượng đang theo dõi", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
        if (targets.isEmpty()) Text("Chưa có số điện thoại hoặc tài khoản nào.", color = C.Dim, fontSize = 13.sp)
        targets.forEach { target ->
            val targetMessageCount = targetMessageCounts[target.id] ?: 0
            Card(
                onClick = { journalTarget = target; aiAnalysisMessage = "" },
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(17.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, C.Stroke, RoundedCornerShape(17.dp))
            ) {
                Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (target.channel == "sms") Icons.Rounded.Sms else Icons.Rounded.Forum,
                            null, tint = C.Blue)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(target.identifier, color = C.Text, fontWeight = FontWeight.Bold)
                            Text(
                                if (target.channel == "sms") "SMS"
                                else "Ứng dụng: " + (AppChatMonitor.appLabel(c, target.appPackage) ?: "Mạng xã hội"),
                                color = C.Sub, fontSize = 11.sp
                            )
                        }
                        Text("$targetMessageCount tin", color = C.Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (target.channel == "social" && targetMessageCount == 0) {
                        Text(
                            "Chưa nhận được tin nhắn khớp. Kiểm tra lại ứng dụng đã chọn, tên người gửi/nhóm và quyền Truy cập thông báo.",
                            color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp
                        )
                    }
                    if (target.channel == "sms") {
                        OutlinedButton(
                            onClick = {
                                importTargetId = target.id
                                if (c.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
                                    try {
                                        val count = MonitorStore.importSmsHistory(c, target.id)
                                        message = "Đã nhập $count SMS lịch sử mới."
                                    } catch (e: Exception) { message = "Không nhập được SMS: ${e.message}" }
                                    refresh++
                                } else importPermission.launch(Manifest.permission.READ_SMS)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.History, null); Spacer(Modifier.width(7.dp))
                            Text(if (smsPermission) "Nhập lịch sử SMS cũ" else "Cấp quyền và nhập lịch sử SMS")
                        }
                    }
                    OutlinedButton(onClick = {
                        MonitorStore.removeTarget(c, target.id)
                        ChatAccessibilityService.refreshPackageFilter(c)
                        journalTarget = null
                        message = "Đã xóa đối tượng và dữ liệu tin nhắn liên quan khỏi bộ theo dõi."
                        refresh++
                    }) {
                        Icon(Icons.Rounded.Delete, null)
                        Spacer(Modifier.width(7.dp))
                        Text("Xóa đối tượng")
                    }
                    Text(
                        "Chạm vào thẻ này để xem nhật ký tin nhắn và kết quả đánh giá từng tin.",
                        color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp
                    )
                }
            }
        }

        if (message.isNotBlank()) Text(message, color = C.Blue, fontSize = 12.sp, lineHeight = 17.sp)

        if (journalTarget != null) {
            val selectedJournalTarget = journalTarget!!
            AlertDialog(
                onDismissRequest = { journalTarget = null },
                title = { Text("Nhật ký tin nhắn • ${selectedJournalTarget.identifier}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Tin nhắn được lưu trên thiết bị và sắp xếp từ cũ đến mới. Điểm từng tin là đánh giá cục bộ; phần dưới là phân tích ngữ cảnh từ AI máy chủ.",
                            color = C.Sub, fontSize = 11.sp
                        )
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFEFF6FF)),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(11.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text("PHÂN TÍCH NGỮ CẢNH BẰNG AI", color = C.Blue, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                if (journalAnalysis == null) {
                                    Text(
                                        if (journalAiPending) "Đang chờ máy chủ phân tích tối đa 12 tin gần nhất của cuộc trò chuyện này..."
                                        else if (autoContextEnabled)
                                            "Chưa có kết quả AI cho cuộc trò chuyện này. Khi có tin mới được ghi nhận, chế độ tự động sẽ gửi tối đa 12 tin gần nhất để phân tích."
                                        else
                                            "Chưa có kết quả AI. Bạn có thể bật tự động hiểu ngữ cảnh hoặc bấm nút phân tích bên dưới.",
                                        color = C.Sub, fontSize = 11.sp, lineHeight = 16.sp
                                    )
                                    if (journalAiPendingError.isNotBlank()) {
                                        Text("Trạng thái: $journalAiPendingError", color = Color(0xFFB77900), fontSize = 10.sp, lineHeight = 14.sp)
                                    }
                                } else {
                                    val stale = journalLatestTimestamp > journalAnalysis.lastMessageTimestamp
                                    val levelText = when {
                                        journalAnalysis.riskScore >= 70 -> "NGUY CƠ CAO"
                                        journalAnalysis.riskScore >= 35 -> "ĐÁNG NGỜ"
                                        else -> "CHƯA THẤY RỦI RO RÕ RÀNG"
                                    }
                                    val levelColor = when {
                                        journalAnalysis.riskScore >= 70 -> Color(0xFFC62828)
                                        journalAnalysis.riskScore >= 35 -> Color(0xFFB77900)
                                        else -> Color(0xFF23834D)
                                    }
                                    Text("$levelText • ${journalAnalysis.riskScore}/100", color = levelColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    Text(journalAnalysis.summary, color = C.Text, fontSize = 12.sp, lineHeight = 17.sp)
                                    journalAnalysis.evidence.forEach { evidence ->
                                        Text("• $evidence", color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp)
                                    }
                                    if (journalAnalysis.recommendedAction.isNotBlank()) {
                                        Text("Khuyến nghị: ${journalAnalysis.recommendedAction}", color = C.Text, fontSize = 11.sp, lineHeight = 16.sp)
                                    }
                                    Text(
                                        "Độ tin cậy: ${journalAnalysis.confidence} · ${journalAnalysis.messageCount} tin · ${SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(journalAnalysis.analyzedAt))}",
                                        color = C.Sub, fontSize = 9.sp
                                    )
                                    if (stale) {
                                        Text("Có tin mới hơn kết quả này. Hãy phân tích lại để cập nhật ngữ cảnh.", color = Color(0xFFB77900), fontSize = 10.sp)
                                    }
                                }
                                if (aiAnalysisMessage.isNotBlank()) {
                                    Text(aiAnalysisMessage, color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val key = MonitorStore.latestConversationKey(c, selectedJournalTarget.id)
                                        if (key.isNullOrBlank()) {
                                            aiAnalysisMessage = "Chưa có tin nhắn được lưu để phân tích."
                                        } else {
                                            aiAnalysisLoading = true
                                            aiAnalysisMessage = "Đang gửi tối đa 12 tin gần nhất (đã lọc một số dữ liệu nhạy cảm) tới máy chủ ScamShield..."
                                            ConversationAiMonitor.analyzeNow(c, selectedJournalTarget.id, key) { result, error ->
                                                aiAnalysisLoading = false
                                                aiAnalysisMessage = error ?: if (result != null) "Đã cập nhật kết quả phân tích ngữ cảnh." else "Chưa nhận được kết quả AI."
                                                refresh++
                                            }
                                        }
                                    },
                                    enabled = !aiAnalysisLoading && journalMessages.isNotEmpty(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (aiAnalysisLoading) {
                                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                        Text("Đang phân tích...")
                                    } else {
                                        Icon(Icons.Rounded.AutoAwesome, null)
                                        Spacer(Modifier.width(7.dp))
                                        Text("Phân tích ngữ cảnh ngay")
                                    }
                                }
                                Text(
                                    "Chỉ gửi transcript khi bạn bấm phân tích hoặc đã bật công tắc tự động. Nội dung được xử lý theo cấu hình AI của máy chủ.",
                                    color = C.Sub, fontSize = 9.sp, lineHeight = 13.sp
                                )
                            }
                        }
                        if (journalMessages.isEmpty()) {
                            Text("Chưa có tin nhắn được lưu.", color = C.Sub, fontSize = 13.sp)
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                itemsIndexed(journalMessages) { _, item ->
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .background(Color(0xFFF4F8FF), RoundedCornerShape(11.dp))
                                            .padding(9.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Text(
                                            "${item.sender} • " + SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(item.timestamp)),
                                            color = C.Blue, fontSize = 10.sp, fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            when (item.channel) { "screen" -> "Nguồn: màn hình (ghi nhận lúc đọc)"; "social" -> "Nguồn: thông báo"; else -> "Nguồn: SMS" },
                                            color = C.Sub, fontSize = 9.sp
                                        )
                                        Text(item.body, color = C.Text, fontSize = 12.sp, lineHeight = 17.sp)
                                        val (verdict, verdictColor) = when (item.riskLevel) {
                                            "DANGER" -> "NGUY HIỂM" to Color(0xFFC62828)
                                            "SUSPICIOUS" -> "ĐÁNG NGỜ" to Color(0xFFB77900)
                                            "SAFE" -> "AN TOÀN" to Color(0xFF23834D)
                                            else -> "CHƯA ĐÁNH GIÁ" to C.Sub
                                        }
                                        Text(
                                            "$verdict • ${item.riskScore}/100",
                                            color = verdictColor,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        if (item.riskReasons.isNotEmpty()) {
                                            Text(
                                                item.riskReasons.joinToString(" • "),
                                                color = C.Sub,
                                                fontSize = 10.sp,
                                                lineHeight = 14.sp
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { journalTarget = null }) { Text("Đóng") }
                }
            )
        }



        if (askAutoContextConsent) {
            AlertDialog(
                onDismissRequest = { askAutoContextConsent = false },
                title = { Text("Bật ScamShield tự động hiểu ngữ cảnh?") },
                text = {
                    Text(
                        "Sau khi có nội dung mới trong một cuộc trò chuyện bạn đã thêm theo dõi, bao gồm nội dung đọc từ thông báo hoặc bong bóng tin nhắn đến và đi đang hiển thị trên màn hình khi bạn bật Trợ năng, ScamShield sẽ đợi khoảng 15 giây rồi gửi tối đa 12 tin gần nhất của đúng cuộc trò chuyện đó qua máy chủ tới AI của máy chủ ScamShield (Groq). " +
                            "Nếu server tạm tắt hoặc mất kết nối, yêu cầu sẽ được giữ trên thiết bị và tự gửi lại khi server hoạt động trở lại; bạn có thể xem trạng thái đang chờ trong mục này. " +
                            "ScamShield không gửi toàn bộ lịch sử; một số mã OTP, mật khẩu, số điện thoại và dãy số dài sẽ được ẩn trước khi gửi. " +
                            "Nội dung có thể vẫn chứa thông tin riêng tư, và việc phân tích sẽ sử dụng hạn mức sử dụng của nhà cung cấp AI đang cấu hình. " +
                            "Bạn có thể tắt tính năng này bất cứ lúc nào; thao tác đó sẽ hủy các yêu cầu đang chờ."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        askAutoContextConsent = false
                        ConversationAiMonitor.setEnabled(c, true)
                        autoContextEnabled = true
                        message = "Đã bật. ScamShield AI sẽ phân tích khi có tin nhắn mới trong các cuộc trò chuyện đang theo dõi."
                    }) { Text("Đồng ý bật") }
                },
                dismissButton = {
                    TextButton(onClick = { askAutoContextConsent = false }) { Text("Hủy") }
                }
            )
        }

        if (askNotificationAccess) {
            AlertDialog(
                onDismissRequest = { askNotificationAccess = false },
                title = { Text("Cho phép ScamShield đọc thông báo?") },
                text = {
                    Text(
                        "Để theo dõi tin nhắn mới từ ứng dụng bạn chọn, ScamShield cần quyền Truy cập thông báo của Android. " +
                            "Đây là quyền ở cấp dịch vụ và có thể cho phép ScamShield nhận thông báo từ nhiều ứng dụng. " +
                            "Hồ sơ theo dõi chỉ lưu tin nhắn khớp với ứng dụng và tên người gửi bạn chọn; tính năng cảnh báo lừa đảo riêng có thể phân tích thông báo từ các ứng dụng xã hội được hỗ trợ để cảnh báo ngay trên máy. " +
                            "Nội dung không tự gửi lên máy chủ. Bạn có thể tắt quyền này bất cứ lúc nào trong Cài đặt."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        askNotificationAccess = false
                        openSocialSettings()
                    }) { Text("Mở cài đặt") }
                },
                dismissButton = {
                    TextButton(onClick = { askNotificationAccess = false }) { Text("Để sau") }
                }
            )
        }
    }
}
