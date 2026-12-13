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
    var autoContextEnabled by remember { mutableStateOf(Store.flag(c, "chat_monitor_gemini_auto")) }
    var askAutoContextConsent by remember { mutableStateOf(false) }
    var importTargetId by remember { mutableStateOf("") }
    var socialAppPackage by remember { mutableStateOf("") }
    var appExpanded by remember { mutableStateOf(false) }
    var askNotificationAccess by remember { mutableStateOf(false) }
    var journalTarget by remember { mutableStateOf<MonitoredTarget?>(null) }
    var aiAnalysisLoading by remember { mutableStateOf(false) }
    var aiAnalysisMessage by remember { mutableStateOf("") }
    var pendingAppConsent by remember { mutableStateOf("") }
    var virusTotalEnabled by remember(c) { mutableStateOf(UrlThreatMonitor.isEnabled(c)) }
    var askVirusTotalConsent by remember { mutableStateOf(false) }
    var aiOnlyEnabled by remember(c, Store.str(c, "token")) { mutableStateOf(AiOnlyExperiment.isEnabled(c)) }
    val autoAiEnabled = autoContextEnabled || aiOnlyEnabled
    var askAiOnlyConsent by remember { mutableStateOf(false) }

    val installedSocialApps = remember(c) {
        SocialListener.apps.entries.filter { it.key in AppChatMonitor.supportedPackages() }.mapNotNull { (pkg, _) ->
            runCatching {
                val info = c.packageManager.getApplicationInfo(pkg, 0)
                pkg to c.packageManager.getApplicationLabel(info).toString()
            }.getOrNull()
        }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
    }
    LaunchedEffect(installedSocialApps) {
        if (socialAppPackage.isBlank() || installedSocialApps.none { it.first == socialAppPackage }) {
            socialAppPackage = installedSocialApps.firstOrNull()?.first.orEmpty()
        }
    }

    val allTargets = remember(refresh) { MonitorStore.targets(c) }
    val targets = allTargets.filter { it.channel != "accessibility" }
    val accessibilityTargets = allTargets.filter { it.channel == "accessibility" }
    val accessibilityServiceEnabled = remember(refresh) { ChatAccessibilityService.isServiceEnabled(c) }
    val appChatMonitoringEnabled = remember(refresh) { AppChatMonitor.isAllEnabled(c) }
    // Chỉ lấy COUNT cho các hồ sơ đang hiển thị; không tải toàn bộ bảng tin nhắn mỗi lần refresh.
    val targetMessageCounts = remember(refresh, allTargets) {
        allTargets.associate { it.id to MonitorStore.messageCount(c, it.id) }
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
                Text("Bảo vệ chat tự động qua Trợ năng", color = C.Text, fontWeight = FontWeight.Bold)
                Text(
                    "Không cần chọn từng ứng dụng hay từng người. Khi bật và cấp quyền Trợ năng Android, ScamShield đọc văn bản không phải ô nhập đang hiển thị trong các ứng dụng chat/mạng xã hội được hỗ trợ. Không chụp màn hình.",
                    color = C.Sub, fontSize = 11.sp
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Quét các ứng dụng được hỗ trợ", color = C.Text, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (installedSocialApps.isEmpty()) "Chưa tìm thấy ứng dụng được hỗ trợ đã cài."
                            else "Đã phát hiện ${installedSocialApps.size} ứng dụng được hỗ trợ trên thiết bị.",
                            color = C.Sub, fontSize = 10.sp
                        )
                    }
                    Switch(
                        checked = appChatMonitoringEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled) pendingAppConsent = "ALL_SUPPORTED"
                            else {
                                AppChatMonitor.setAllEnabled(c, false)
                                refresh++
                                message = "Đã tắt đọc chat qua Trợ năng."
                            }
                        }
                    )
                }
                if (!accessibilityServiceEnabled) {
                    OutlinedButton(onClick = { c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                        Text("Mở cài đặt Trợ năng Android")
                    }
                }
            }
        }
        if (pendingAppConsent == "ALL_SUPPORTED") {
            AlertDialog(
                onDismissRequest = { pendingAppConsent = "" },
                title = { Text("Bật đọc chat tự động?") },
                text = {
                    Text(
                        "ScamShield sẽ theo dõi văn bản đang hiển thị ở các ứng dụng nhắn tin/mạng xã hội được hỗ trợ, không cần bạn chọn từng ứng dụng hoặc người gửi. Ứng dụng chỉ đọc node văn bản không phải ô nhập; không chụp màn hình, không đọc mật khẩu trong ô nhập và không truy cập cơ sở dữ liệu riêng của ứng dụng chat. " +
                            "Việc gửi văn bản lên AI là lựa chọn riêng trong mục tự động hiểu ngữ cảnh. Bạn có thể tắt đọc chat bất cứ lúc nào.",
                        color = C.Sub
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        AppChatMonitor.setExplainedConsent(c, "", true)
                        AppChatMonitor.setAllEnabled(c, true)
                        pendingAppConsent = ""
                        refresh++
                        if (!ChatAccessibilityService.isServiceEnabled(c)) {
                            c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    }) { Text("Đồng ý và bật") }
                },
                dismissButton = { TextButton(onClick = { pendingAppConsent = "" }) { Text("Để sau") } }
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFFF6F1FF)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, Color(0xFFE5D8FF), RoundedCornerShape(18.dp))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Tự động phân tích tin nhắn bằng AI (AI-only)", color = C.Text, fontWeight = FontWeight.Bold)
                Text(
                    "Khi bật, SMS_RECEIVED chỉ gửi SMS đến mà Android chuyển cho ScamShield. Với chat, chỉ bong bóng được xác định đủ tin cậy là do đối phương gửi mới được phân tích; tin bạn gửi đi hoặc không rõ người gửi sẽ bị bỏ qua. Trợ năng ước lượng phía gửi từ bố cục bong bóng nên một số giao diện mơ hồ có thể bị bỏ qua. Cảnh báo tin nhắn chỉ dựa trên kết quả AI; quy tắc từ khóa và TFLite trên máy không chấm điểm cảnh báo. Cần đăng nhập, có mạng và cấp quyền tương ứng. AI vẫn có thể nhận định sai.",
                    color = C.Sub, fontSize = 11.sp, lineHeight = 16.sp
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Bật cảnh báo AI-only", color = C.Text, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (aiOnlyEnabled) "Đang dùng AI cho cảnh báo tin nhắn."
                            else "Đang dùng cơ chế cảnh báo hiện tại.",
                            color = C.Sub, fontSize = 10.sp
                        )
                    }
                    Switch(
                        checked = aiOnlyEnabled,
                        onCheckedChange = { enabled ->
                            if (!enabled) {
                                AiOnlyExperiment.setEnabled(c, false)
                                aiOnlyEnabled = false
                                refresh++
                                message = "Đã tắt chế độ AI-only; cảnh báo cục bộ được khôi phục."
                            } else if (Store.str(c, "token").isBlank()) {
                                message = "Bạn cần đăng nhập ScamShield trước khi bật AI-only."
                            } else {
                                askAiOnlyConsent = true
                            }
                        }
                    )
                }
            }
        }
        if (askAiOnlyConsent) {
            AlertDialog(
                onDismissRequest = { askAiOnlyConsent = false },
                title = { Text("Đồng ý tự động gửi tin nhắn lên server để AI phân tích?") },
                text = {
                    Text(
                        "Khi bật, SMS_RECEIVED chỉ gửi các SMS đến mà Android chuyển cho ScamShield. Với chat, chỉ bong bóng được xác định đủ tin cậy là do đối phương gửi mới được gửi phân tích; tin do bạn gửi đi hoặc không xác định chắc người gửi sẽ bị bỏ qua. Trợ năng ước lượng hướng gửi từ bố cục bong bóng nên các giao diện mơ hồ có thể bị bỏ qua. Chat chỉ được thu thập trong ứng dụng được hỗ trợ và theo nội dung Android cho phép đọc: thông báo có thể không chứa toàn bộ tin nhắn, còn Trợ năng chỉ đọc văn bản đang hiển thị. Trước khi gửi, ứng dụng cố gắng ẩn OTP, mật khẩu/PIN, CVV/CVC, số điện thoại, email, CCCD/CMND, hộ chiếu, ngày sinh, số tài khoản/số thẻ, IBAN, token, địa chỉ và tên chủ tài khoản/tên đăng nhập khi có nhãn rõ ràng; tên người gửi được thay bằng nhãn chung. URL trong chat được kiểm tra riêng qua VirusTotal khi bạn đã bật quyền; URL thô không được đưa vào transcript AI. Bộ lọc dữ liệu riêng tư dựa trên mẫu nên không bảo đảm phát hiện mọi thông tin trong câu văn tự do. Server có thể lưu nội dung đã lọc theo cấu hình hiện tại. Chỉ bật khi bạn có quyền chia sẻ nội dung đó. Bộ quy tắc/TFLite trên máy sẽ không tạo cảnh báo tự động trong AI-only. Nếu mất mạng hoặc AI lỗi, ứng dụng sẽ chờ gửi lại và có thể chưa cảnh báo ngay. Chế độ này không thay đổi phân tích nhanh thủ công, cuộc gọi hoặc deepfake. Bạn có thể tắt bất cứ lúc nào.",
                        color = C.Sub
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        AiOnlyExperiment.setEnabled(c, true)
                        aiOnlyEnabled = true
                        askAiOnlyConsent = false
                        refresh++
                        message = "Đã bật AI-only. Tin nhắn mới thu thập được sẽ tự động gửi lên server; cảnh báo sẽ dựa trên kết quả AI trả về."
                    }) { Text("Đồng ý và bật") }
                },
                dismissButton = {
                    TextButton(onClick = { askAiOnlyConsent = false }) { Text("Hủy") }
                }
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, C.Stroke, RoundedCornerShape(18.dp))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Kiểm tra liên kết với VirusTotal", color = C.Text, fontWeight = FontWeight.Bold)
                Text(
                    "Mặc định tắt. Khi bật, URL thấy trong nội dung chat sẽ được gửi qua máy chủ ScamShield tới VirusTotal để đối chiếu. Việc này độc lập với quyền Trợ năng và đồng ý gửi hội thoại cho AI.",
                    color = C.Sub, fontSize = 11.sp, lineHeight = 16.sp
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Cho phép gửi URL tới VirusTotal", color = C.Text, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (virusTotalEnabled) "Đang bật kiểm tra liên kết qua VirusTotal."
                            else "Không tự cảnh báo URL bằng heuristic cục bộ; VirusTotal chưa được bật.",
                            color = C.Sub, fontSize = 10.sp
                        )
                    }
                    Switch(
                        checked = virusTotalEnabled,
                        onCheckedChange = { enabled ->
                            if (!enabled) {
                                UrlThreatMonitor.setEnabled(c, false)
                                virusTotalEnabled = false
                            } else if (Store.str(c, "token").isBlank()) {
                                message = "Bạn cần đăng nhập ScamShield trước khi bật kiểm tra VirusTotal."
                            } else {
                                askVirusTotalConsent = true
                            }
                        }
                    )
                }
            }
        }
        if (askVirusTotalConsent) {
            AlertDialog(
                onDismissRequest = { askVirusTotalConsent = false },
                title = { Text("Cho phép gửi URL tới VirusTotal?") },
                text = {
                    Text(
                        "Khi bật, các đường link được phát hiện trong phần chat đang hiển thị sẽ được gửi tới máy chủ ScamShield rồi tới dịch vụ VirusTotal để kiểm tra. URL có thể chứa mã theo dõi, mã đăng nhập hoặc thông tin cá nhân trong phần truy vấn. ScamShield sẽ bỏ qua URL có tham số được nhận diện là token, mã đăng nhập, số điện thoại, email hoặc mã định danh; các trường hợp khác vẫn được gửi khi bạn đã bật quyền đồng ý. Chỉ bật khi bạn chấp nhận chia sẻ URL với dịch vụ ngoài. API key VirusTotal được giữ ở server, không nằm trong APK. Bạn có thể tắt bất cứ lúc nào.",
                        color = C.Sub
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        UrlThreatMonitor.setEnabled(c, true)
                        virusTotalEnabled = true
                        askVirusTotalConsent = false
                        message = "Đã bật chia sẻ URL tới VirusTotal. Nếu server chưa có VIRUSTOTAL_API_KEY, kiểm tra sẽ báo chưa cấu hình."
                    }) { Text("Đồng ý và bật") }
                },
                dismissButton = {
                    TextButton(onClick = { askVirusTotalConsent = false }) { Text("Để sau") }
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
                if (channel == "sms") {
                    Text(
                        "Nhận SMS đến: " + if (receiveSmsPermission) "ĐÃ CẤP QUYỀN" else "CHƯA CẤP QUYỀN",
                        color = if (receiveSmsPermission) C.Mint else C.Warn,
                        fontSize = 11.sp, fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "SMS_RECEIVED chỉ nhận tin nhắn đến; không đọc tin bạn gửi đi. READ_SMS chỉ cần khi bạn chủ động nhập lịch sử SMS cũ.",
                        color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp
                    )
                    val smsAiState = when {
                        !receiveSmsPermission -> "Chưa thể nhận SMS mới vì thiếu quyền Android."
                        Store.str(c, "token").isBlank() -> "Cần đăng nhập để gửi SMS lên AI."
                        aiOnlyEnabled -> "AI-only đang bật: SMS đến mà Android chuyển cho ScamShield sẽ được gửi phân tích."
                        autoContextEnabled && targets.any { it.channel == "sms" } ->
                            "AI tự động chỉ gửi SMS đến từ số đã thêm vào danh sách theo dõi."
                        else -> "AI chưa tự gửi SMS lên server; bảo vệ tại máy vẫn phụ thuộc công tắc Bảo vệ."
                    }
                    Text("AI cho SMS: " + smsAiState, color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp)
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
                Text("• Tin nhắn đang hiển thị qua Trợ năng được đánh giá cục bộ bằng bộ quy tắc/TFLite. Nếu người dùng bật riêng AI tự động và đăng nhập, các đoạn mới của chat có tiêu đề nhận diện được sẽ được gửi theo từng cuộc trò chuyện; mỗi lượt chỉ gửi tối đa 12 đoạn gần nhất sau khi lọc một số dữ liệu nhạy cảm.",
                    color = C.Sub, fontSize = 12.sp, lineHeight = 17.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("ScamShield tự động hiểu ngữ cảnh", color = C.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text("Tự động phân tích các tin đến đang hiển thị trong chat qua Trợ năng. Không cần thêm từng người hoặc từng cuộc trò chuyện; chỉ gửi lên server sau khi bạn bật đồng ý.", color = C.Sub, fontSize = 11.sp, lineHeight = 15.sp)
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
                            !autoAiEnabled -> "ĐANG TẮT"
                            else -> "ĐÃ BẬT"
                        },
                        color = if (Store.str(c, "token").isNotBlank() && autoAiEnabled) C.Mint else C.Warn,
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
                            "Khi bạn đang mở ứng dụng chat, thông báo có thể không xuất hiện. Hãy bật đọc chat tự động và kích hoạt ScamShield trong Trợ năng Android.",
                            color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                        )
                    }
                    if (Store.str(c, "token").isBlank() || !autoAiEnabled) {
                        Text(
                            "Muốn AI phân tích nội dung chat đang hiển thị qua Trợ năng: đăng nhập ScamShield rồi bật một trong hai lựa chọn đồng ý phân tích tự động ở phía trên.",
                            color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                        )
                    }
                }
            }
        }

        Text("Đối tượng đang theo dõi", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
        if (targets.isEmpty()) Text("Chưa có số điện thoại hoặc tài khoản nào được thêm thủ công.", color = C.Dim, fontSize = 13.sp)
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
                                else "Ứng dụng: " + (SocialListener.apps[target.appPackage] ?: "Mạng xã hội"),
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

        if (accessibilityTargets.isNotEmpty()) {
            Text("Hội thoại nhận diện tự động qua Trợ năng", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
            accessibilityTargets.forEach { target ->
                val count = targetMessageCounts[target.id] ?: 0
                val key = MonitorStore.latestConversationKey(c, target.id)
                val pending = !key.isNullOrBlank() && ConversationAiMonitor.isPending(c, target.id, key)
                Card(
                    onClick = { journalTarget = target; aiAnalysisMessage = "" },
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    shape = RoundedCornerShape(17.dp),
                    modifier = Modifier.fillMaxWidth().border(1.dp, C.Stroke, RoundedCornerShape(17.dp))
                ) {
                    Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(target.identifier, color = C.Text, fontWeight = FontWeight.Bold)
                        Text("$count đoạn văn bản đã ghi nhận trên thiết bị", color = C.Sub, fontSize = 11.sp)
                        Text(
                            when {
                                Store.str(c, "token").isBlank() -> "Cần đăng nhập để gửi AI"
                                !autoContextEnabled -> "AI tự động đang tắt"
                                pending -> "Đang chờ AI phân tích"
                                else -> "Chạm để xem kết quả AI gần nhất"
                            },
                            color = if (pending) Color(0xFFB77900) else C.Blue,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { journalTarget = target; aiAnalysisMessage = "" },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.AutoAwesome, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Xem phân tích")
                            }
                            OutlinedButton(
                                onClick = {
                                    MonitorStore.removeTarget(c, target.id)
                                    if (journalTarget?.id == target.id) journalTarget = null
                                    refresh++
                                    message = "Đã xóa nội dung Accessibility đã lưu cho cuộc trò chuyện này."
                                }
                            ) {
                                Icon(Icons.Rounded.Delete, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Xóa")
                            }
                        }
                    }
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
                                    val intentLabel = when (journalAnalysis.intent) {
                                        "RETROSPECTIVE" -> "Kể lại chuyện đã xảy ra"
                                        "QUOTED" -> "Trích dẫn lời người khác"
                                        "INFORMATIONAL" -> "Trao đổi / tìm hiểu"
                                        "ACTIVE_REQUEST" -> "Có yêu cầu đang diễn ra"
                                        "MIXED" -> "Trộn chuyện cũ và yêu cầu mới"
                                        else -> "Chưa đủ dữ liệu xác định ý định"
                                    }
                                    val timeLabel = when (journalAnalysis.temporalContext) {
                                        "PAST" -> "Quá khứ"
                                        "PRESENT" -> "Hiện tại"
                                        "MIXED" -> "Quá khứ và hiện tại"
                                        else -> "Chưa rõ thời điểm"
                                    }
                                    Text("Ngữ cảnh: $intentLabel · $timeLabel", color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp)
                                    if (journalAnalysis.requestedAction.isNotBlank()) {
                                        Text(
                                            "Hành động được nhắc đến: ${journalAnalysis.requestedAction} · ${journalAnalysis.actor} → ${journalAnalysis.target}",
                                            color = C.Sub, fontSize = 10.sp, lineHeight = 14.sp
                                        )
                                    }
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
                        "Khi có nội dung mới trong hồ sơ theo dõi thủ công hoặc khi Accessibility nhận diện được tiêu đề của cuộc trò chuyện đang mở, ScamShield sẽ đợi khoảng 15 giây rồi chỉ gửi tối đa 12 tin nhắn đến từ đối phương đã xác định đủ tin cậy của đúng cuộc trò chuyện đó tới endpoint AI trên máy chủ ScamShield. Tin gửi đi và tin không rõ người gửi sẽ bị bỏ qua. Bạn không cần thêm từng người gửi để AI phân tích chat đang mở. " +
                            "Nếu máy chủ tạm tắt hoặc mất kết nối, yêu cầu Accessibility được giữ trong hàng đợi trên thiết bị và tự gửi lại khi có mạng; " +
                            "ScamShield không gửi toàn bộ lịch sử; trước khi gửi, ứng dụng cố gắng ẩn OTP, mật khẩu/PIN, CVV/CVC, số điện thoại, email, CCCD/CMND, hộ chiếu, ngày sinh, số tài khoản/số thẻ, IBAN, token, địa chỉ và tên chủ tài khoản/tên đăng nhập có nhãn rõ ràng. Tên người gửi được thay bằng nhãn chung. Bộ lọc theo mẫu không thể bảo đảm che mọi dữ liệu riêng tư trong câu văn tự do. " +
                            "Nội dung có thể vẫn chứa thông tin riêng tư, và việc phân tích sẽ sử dụng hạn mức sử dụng của nhà cung cấp AI đang cấu hình. " +
                            "Bạn có thể tắt tính năng này bất cứ lúc nào; thao tác đó sẽ hủy các yêu cầu đang chờ."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        askAutoContextConsent = false
                        ConversationAiMonitor.setEnabled(c, true)
                        autoContextEnabled = true
                        message = "Đã bật. AI sẽ phân tích cả hội thoại đang mở được Accessibility nhận diện, không cần thêm từng người gửi."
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
