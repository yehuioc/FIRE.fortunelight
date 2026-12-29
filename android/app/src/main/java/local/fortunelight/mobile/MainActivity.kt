package local.fortunelight.mobile

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.*
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : Activity() {
    private val ink = Color.rgb(24, 48, 43)
    private val green = Color.rgb(125, 85, 22)
    private val muted = Color.rgb(88, 108, 101)
    private lateinit var content: LinearLayout
    private lateinit var settings: AppSettings
    private lateinit var store: LedgerStore
    private lateinit var stage: FrameLayout
    private var lightView: LightPulseView? = null
    private var scroller: ScrollView? = null
    private var tab = 0
    private var page = 0
    private var historyOpen = false
    private var reviewOpen = false
    private var showAll = false
    private var incomingCode: String? = null
    private var activeSince = 0L
    private val updated = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { render() } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this); store = LedgerStore(this)
        tab = savedInstanceState?.getInt("tab")?.coerceIn(0,2) ?: 0
        reviewOpen = savedInstanceState?.getBoolean("review") == true
        historyOpen = savedInstanceState?.getBoolean("history") == true
        showAll = savedInstanceState?.getBoolean("all") == true
        page = savedInstanceState?.getInt("page") ?: 0
        stage = FrameLayout(this)
        setContentView(stage)
        acceptPairIntent(intent)
        if (savedInstanceState == null) notificationPage(intent)
        window.decorView.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab",tab)
        outState.putBoolean("review",reviewOpen)
        outState.putBoolean("history",historyOpen)
        outState.putBoolean("all",showAll)
        outState.putInt("page",page)
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume()
        PhoneLight.connect(this)
        activeSince = android.os.SystemClock.elapsedRealtime()
        // Signature permission also protects API26-32, where the newer non-exported bit is ignored.
        registerReceiver(updated, IntentFilter(SyncJobService.ACTION_UPDATED), "$packageName.INTERNAL", null, RECEIVER_NOT_EXPORTED)
        ReminderScheduler.catchUp(this)
        ReminderScheduler.schedule(this)
        CaptureHealth.reconnect(this)
        CaptureHealth.check(this)
        SyncScheduler.soon(this)
        render()
        incomingCode?.let { incomingCode = null; pairingForm(it) }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); acceptPairIntent(intent); notificationPage(intent) }
    private fun notificationPage(intent: Intent?) {
        // This exported activity only navigates. It cannot confirm, upload or dismiss entries from an intent.
        when (intent?.action) {
            "local.fortunelight.mobile.REVIEW" -> { tab = 0; reviewOpen = true }
            "local.fortunelight.mobile.HEALTH" -> { tab = 2; reviewOpen = false }
            "local.fortunelight.mobile.ANALYSIS" -> { tab = 1; reviewOpen = false }
            else -> return
        }
        scroller?.scrollTo(0,0)
    }
    private fun acceptPairIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.scheme == "fortune1") {
            incomingCode = intent.dataString?.takeIf { it.length <= 4096 }
            // The URI contains a secret; do not retain it in the Activity's current intent.
            intent.data = null
        }
    }
    override fun onUserInteraction() { recordEffort(); super.onUserInteraction() }
    private fun recordEffort() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (activeSince > 0) ManualEffort.add(this, now - activeSince)
        activeSince = now
    }
    override fun onPause() {
        PhoneLight.disconnect(this)
        clearLight()
        recordEffort(); activeSince = 0; unregisterReceiver(updated); super.onPause()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) { ReminderScheduler.schedule(this); render() }
    }
    override fun onDestroy() { store.close(); super.onDestroy() }
    internal fun showLight(mode: LightMode, pulse: LightPulse): ((LightEstimate) -> Unit)? {
        if (!stage.isShown || isFinishing || !lightScreenAvailable(this)) return null
        val active = lightView
        if (active != null && active.mode == mode) {
            return active.play(pulse)
        }
        clearLight()
        val animation = LightPulseView(this, mode, ::clearLight)
        lightView = animation
        stage.addView(animation, FrameLayout.LayoutParams(-1, -1))
        return animation.play(pulse)
    }
    internal fun clearLight() {
        val previous = lightView ?: return
        lightView = null
        previous.finish()
        stage.removeView(previous)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun column(padding: Int = 0) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(padding), dp(padding), dp(padding), dp(padding)) }
    private fun label(text: String, size: Float = 14f, color: Int = ink) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); setPadding(0, dp(4), 0, dp(4))
    }
    private fun paper(fill: Int, edge: Int) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(fill)
        setStroke(dp(1),edge)
    }
    private fun section(title: String): LinearLayout = column(16).also {
        it.background = paper(0xfffffcf6.toInt(),0xffded4c4.toInt())
        content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        it.addView(label(title, 18f).apply { setTypeface(typeface, android.graphics.Typeface.BOLD) })
    }
    private fun button(parent: LinearLayout, title: String, action: () -> Unit) {
        val primary = title == "手动补记一笔" || title == "启用微信、支付宝和银行卡采集"
        parent.addView(Button(this).apply {
            text = title; isAllCaps = false
            setTextColor(if (primary) Color.WHITE else ink)
            background = if (primary) paper(ink,ink) else paper(0xfff4ede0.toInt(),0xffe0d6c6.toInt())
            setPadding(dp(6),dp(8),dp(6),dp(8))
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(8) })
    }
    private fun switch(parent: LinearLayout, title: String, checked: Boolean, action: (Boolean) -> Unit) {
        parent.addView(Switch(this).apply { text = title; textSize = 15f; isChecked = checked; setPadding(0, dp(10), 0, dp(10)); setOnCheckedChangeListener { _, value -> action(value) } })
    }
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun open(action: String, data: Uri? = null) {
        try { startActivity(Intent(action, data)) } catch (_: Exception) { toast("此设备未提供该设置页，请从系统设置中手动打开") }
    }
    private fun accessibilityGranted() = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?.split(':')?.any { it.startsWith("$packageName/") } == true
    private fun listenerGranted() = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        ?.split(':')?.any { it.startsWith("$packageName/") } == true
    private fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()
    private fun stamp(ms: Long) = if (ms <= 0) "尚无" else Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    private fun money(cents: Long?) = cents?.let { String.format(Locale.ROOT, "¥%,.2f", it / 100.0) } ?: "金额待确认"
    private fun source(source: Source) = when(source) { Source.WECHAT -> "微信"; Source.ALIPAY -> "支付宝"; Source.BANK -> "银行"; Source.MANUAL -> "手动" }
    private fun kind(kind: Kind) = when(kind) { Kind.EXPENSE -> "支出"; Kind.INCOME -> "收入"; Kind.REFUND -> "退款"; Kind.TRANSFER -> "转账/非收支"; Kind.UNKNOWN -> "待分类" }
    private fun state(state: LedgerState) = when(state) { LedgerState.OBSERVED -> "已采集 · 待整理"; LedgerState.REVIEW -> "待确认"; LedgerState.READY -> "待同步"; LedgerState.SYNCED -> "已同步"; LedgerState.IGNORED -> "已忽略"; LedgerState.ERROR -> "同步待修"; LedgerState.FUNDING -> "银行卡扣款凭证" }
    private fun error(code: String) = when(code) {
        "refund_exceeds_expense" -> "退款超过原支出，请核对金额或原账"
        "original_changed", "entry_conflict" -> "Windows 账目存在冲突，请核对后确认"
        "invalid_entry" -> "Windows 拒收此笔，请核对金额、类型和原账"
        "entry_changed_after_send" -> "Windows 已收到发送时的旧值，本机记录随后改变；请先在 Windows 核对，避免重复记账"
        "synced_evidence_conflict" -> "此笔已同步，但同一交易证据出现金额冲突；请在 Windows 核对"
        else -> code
    }
    private fun navigate(index: Int) {
        reviewOpen = false; historyOpen = false; showAll = false
        tab = index; page = 0; scroller?.scrollTo(0,0); render()
    }
    private fun LinearLayout.controls(vararg actions: Pair<String, () -> Unit>) {
        val strip = LinearLayout(this@MainActivity)
        for ((index,choice) in actions.withIndex()) strip.addView(Button(this@MainActivity).apply {
            val selected = if (this@controls === content) index==tab else choice.first=="手动补记一笔"
            text = choice.first; isAllCaps = false; textSize = 14f
            setTextColor(if (selected) Color.WHITE else ink)
            background = if (selected) paper(ink,ink) else paper(0xfff2ebdd.toInt(),0xffddd2be.toInt())
            minWidth = 0; minimumWidth = 0; setPadding(0,0,0,0); setOnClickListener { choice.second() }
        },LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(2),dp(6),dp(2),dp(5)) })
        addView(strip)
    }
    private fun showMap() {
        val map = Mirror.read(store.readableDatabase)
        if (map == null) {
            section("等待电脑灯阵").apply {
                addView(label("配对后读取精简流水，断网也能算灯。现在可独立采集和补记，暂不显示天数。",14f,muted))
                button(this, "去设置配对") { navigate(2) }
            }
            return
        }
        section(if (map.cost > 0) "自由时间   ${map.assets+map.income} 天" else "等待有效生活成本").apply {
            addView(label("独立资产 ${map.assets} 天   ·   净储蓄 ${map.income} 天",14f,muted).apply {
                setPadding(0,dp(2),0,dp(12))
            })
            if (map.future > 0) {
                val grid = LifeGridView(this@MainActivity,map)
                addView(grid, LinearLayout.LayoutParams(-1,dp(206)))
                controls("今天" to {grid.focus(map.past)}, "末灯" to {grid.focus(map.edge)},
                    "全景" to {grid.overview()}, "−" to {grid.zoom(.75f)}, "＋" to {grid.zoom(1.333f)})
                addView(label("一格一天 · 蓝色为本金，金色为净储蓄。浅灰已过，棕色为实际登记日，深灰尚未覆盖。",12f,muted))
            } else addView(label("已到达人生坐标"))
            addView(label("今日支出 ${money(map.spent)}    收入 ${money(map.earned)}",16f))
            addView(label("电脑数据截至 ${map.asOf} · 另计本机 ${map.local} 笔，待核实项除外",12f,muted))
        }
    }
    private fun render() {
        val previousY = scroller?.scrollY ?: 0
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(244, 240, 231)) }
        scroller?.let(stage::removeView)
        scroller = scroll
        content = column(20)
        scroll.addView(content)
        stage.addView(scroll, 0, FrameLayout.LayoutParams(-1, -1))
        content.addView(label("财富自由指南灯    ·    "+packageManager.getPackageInfo(packageName,0).versionName, 21f))
        content.controls("指南灯" to {navigate(0)}, "分析" to {navigate(1)}, "设置" to {navigate(2)})
        val all = if (tab == 0) store.list() else emptyList()
        val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
        val records = all.filter { it.state != LedgerState.FUNDING }
        val active = records.filter { it.state != LedgerState.IGNORED }
        val waiting = active.filter { it.state == LedgerState.REVIEW || it.state == LedgerState.ERROR }
        if (tab == 0) {
            val issues = CaptureHealth.issues(this)
            val problem = if (!settings.enabled) "自动采集未开启" else issues.firstOrNull()
            content.addView(label(problem?.plus("  ›") ?: "采集已开启 · 上次捕获 ${stamp(CaptureHealth.lastCapture(this))}",13f,
                if (problem == null) green else Color.rgb(156,75,26)).apply { setOnClickListener { navigate(2) } })
            if (!reviewOpen) showMap()
            val day = active.filter { date(it.occurredAt) == today }
            val manual = day.count { it.source == Source.MANUAL }
            val ready = active.count { it.state == LedgerState.READY }
            val paired = settings.pairing() != null
            section(if (reviewOpen) "核对今天" else "今天").apply {
                addView(label("自动采集 ${day.size-manual} 笔    手动补记 $manual 笔",16f,green))
                if (waiting.isNotEmpty()) addView(label("还有 ${waiting.size} 笔待确认，已排在最前面。",13f))
                val unmatched = CaptureHealth.unknownCount(this@MainActivity)
                if (unmatched > 0) addView(label("有 $unmatched 次信号没看清，可能重复。请对照支付记录。",13f,muted))
                if (reviewOpen) {
                    addView(label("先处理待确认项，再检查今天有无漏记。完成核对只结束今天的提醒。",13f,muted))
                } else {
                    val status = if (!paired) "未配对 · 记录保存在手机" else "上次同步 ${stamp(settings.lastSync)}"
                    addView(label(status + if (ready>0) " · 累计 $ready 笔待同步" else "",12f,muted))
                }
                controls("手动补记一笔" to { entryForm(null) },
                    (if (reviewOpen) "返回灯阵" else if (waiting.isNotEmpty()) "去核对 (${waiting.size})"
                     else if (CaptureHealth.checkedToday(this@MainActivity)) "已核对 · 查看" else "核对今天") to {
                        if (!reviewOpen) {
                            store.settle(System.currentTimeMillis())
                            if (paired) SyncScheduler.soon(this@MainActivity)
                        }
                        reviewOpen = !reviewOpen
                        scroller?.scrollTo(0,0)
                        render()
                    })
            }
        }
        if (tab != 0) section(if (tab==1) "周月消费分析" else "采集状态").apply {
            if (tab == 2) {
                val issues = CaptureHealth.issues(this@MainActivity)
                val normal = if (settings.enabled) "采集服务已连接" else "请开启本机采集并选择来源"
                addView(label(issues.joinToString("\n").ifEmpty { normal },14f,if (issues.isEmpty()) ink else Color.rgb(160,50,30)))
                addView(label("通知 ${stamp(CaptureHealth.lastSignal(this@MainActivity,"notice"))}    页面 ${stamp(CaptureHealth.lastSignal(this@MainActivity,"screen"))}",12f,muted))
                addView(label("上次捕获 ${stamp(CaptureHealth.lastCapture(this@MainActivity))} · 今天未识别 ${CaptureHealth.unknownCount(this@MainActivity)} 次",12f,muted))
                button(this, if (CaptureTrace.active(this@MainActivity)) "诊断中 · 查看处理记录" else "漏记排查") { diagnostics() }
            }
            if (tab==1 && !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
                val summaries = CaptureHealth.summaries(this@MainActivity)
                if (summaries.length() == 0) addView(label("每周与每月摘要将在连接 Windows 后显示；离线保留已收到的摘要。", 13f, muted))
                for (i in (summaries.length() - 1) downTo 0) summaries.optJSONObject(i)?.let {
                    addView(label(it.optString("title"), 16f)); addView(label(it.optString("body"), 13f, muted))
                }
            }
        }
        if (tab == 2) {
            section("采集与权限").apply {
                if (!settings.enabled || listOf(Source.WECHAT,Source.ALIPAY,Source.BANK).any { !settings.sourceEnabled(it) }) {
                    button(this,"启用微信、支付宝和银行卡采集") {
                        AlertDialog.Builder(this@MainActivity).setTitle("启用三个来源")
                            .setMessage("仅处理微信、支付宝的支付结果页和允许来源的支付通知。订单号按哈希保存，不保存页面和通知全文。系统权限仍需单独开启，之后可逐项关闭。")
                            .setPositiveButton("同意启用") { _, _ ->
                                listOf(Source.WECHAT,Source.ALIPAY,Source.BANK).forEach { settings.setSourceEnabled(it,true) }
                                settings.enabled = true
                                CaptureHealth.reconnect(this@MainActivity)
                                render()
                            }.setNegativeButton("取消",null).show()
                    }
                }
                switch(this, "启用本机采集", settings.enabled) { enable ->
                    if (enable) AlertDialog.Builder(this@MainActivity).setTitle("只保留记账必需的信息")
                        .setMessage("启用后，从你勾选的应用支付结果页和支付通知提取金额、时间、商户与交易类型。无障碍和通知访问范围较广。应用按来源过滤，跳过密码节点，排除验证码通知。订单号按哈希保存，不保存页面或通知全文。可随时关闭。")
                        .setPositiveButton("同意启用") { _, _ -> settings.enabled = true; CaptureHealth.reconnect(this@MainActivity); render() }
                        .setNegativeButton("暂不开启") { _, _ -> render() }.setOnCancelListener { render() }.show()
                    else { settings.enabled = false; render() }
                }
                for (s in listOf(Source.WECHAT, Source.ALIPAY, Source.BANK)) switch(this, "允许${source(s)}", settings.sourceEnabled(s)) { value -> settings.setSourceEnabled(s, value); render() }
                addView(label("无障碍：${if (accessibilityGranted()) "已授权" else "未授权，无法读支付结果页"}\n通知访问：${if (listenerGranted()) "已授权" else "未授权，无法读支付/银行通知"}", 13f, muted))
                addView(label(if (settings.enabled) "采集先存手机。跨网配对后明确收支自动发送，局域网配对在核对后发送。" else "采集已停用；历史账目保留，已确认账目的同步与每日提醒仍可使用。", 13f, muted))
                button(this, "打开无障碍设置") { open(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
                button(this, "打开通知访问设置") { open(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }
                if (Build.VERSION.SDK_INT >= 33 && !accessibilityGranted()) {
                    addView(label("若系统提示“受限制的设置”，可在本应用信息页的更多菜单中按需允许，再返回开启无障碍。此步骤需要你在系统界面亲自确认。", 12f, muted))
                    button(this, "打开本应用信息") { open(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")) }
                }
                addView(label("银行白名单：工行、建行、中行、招行、农行、交行 App；或系统短信通知中的受信银行服务号。无需短信读取权限。未识别的银行或隐藏通知内容，请手动补记。", 12f, muted))
            }
            section("即时灯阵").apply {
                val mode = settings.lightMode
                button(this, mode.title) {
                    val modes = LightMode.entries
                    AlertDialog.Builder(this@MainActivity).setTitle("选择灯阵")
                        .setSingleChoiceItems(modes.map { it.title }.toTypedArray(), mode.ordinal) { dialog, index ->
                            settings.lightMode = modes[index]
                            PhoneLight.clear()
                            if (settings.lightBasisEnabled && settings.lightMode != LightMode.OFF) SyncScheduler.soon(this@MainActivity)
                            dialog.dismiss()
                            render()
                        }.setNegativeButton("取消", null).show()
                }
                if (mode != LightMode.OFF) {
                    addView(label(if (PhoneLight.hasOverlay()) "跨应用灯阵已就绪。锁屏时自动隐藏。"
                        else "当前可在本应用内显示灯阵。跨应用显示需要连接无障碍服务。", 13f, muted))
                    button(this, "预览点亮") { showLight(mode, LightPulse(true, preview = true)) }
                    button(this, "预览熄灭") { showLight(mode, LightPulse(false, preview = true)) }
                }
                addView(label("从已配对电脑同步日均成本和可覆盖时间，可在手机离线时估算自由时间变化。这些数据可能反推出财务状况。", 13f, muted))
                switch(this, "允许同步时间估算基准", settings.lightBasisEnabled) {
                    settings.lightBasisEnabled = it
                    PhoneLight.clear()
                    if (it && mode != LightMode.OFF) SyncScheduler.soon(this@MainActivity)
                    render()
                }
                addView(label("历史配对直接用本地流水计算。仅摘要配对可单独开启时间估算。无基准时只提示保存，预览不入账。", 12f, muted))
            }
            section("每天提醒一次").apply {
                switch(this, "启用每日核对提醒", settings.reminderEnabled) { settings.reminderEnabled = it; ReminderScheduler.schedule(this@MainActivity); render() }
                button(this, String.format(Locale.ROOT, "提醒时间  %02d:%02d（手机本地时区）", settings.reminderHour, settings.reminderMinute)) {
                    TimePickerDialog(this@MainActivity, { _, h, m -> settings.reminderHour = h; settings.reminderMinute = m; ReminderScheduler.schedule(this@MainActivity); render() }, settings.reminderHour, settings.reminderMinute, true).show()
                }
                val precise = ReminderScheduler.exactAllowed(this@MainActivity)
                addView(label(when {
                    !settings.reminderEnabled -> "提醒已关闭。有疑问的记录请在指南灯点「核对今天」。"
                    !Notices.allowed(this@MainActivity) -> "通知不可用：提醒无法显示。请允许应用通知及“每日核对”通知渠道。"
                    !precise -> "当前为非精确提醒：系统省电或锁屏时可能延迟，无法保证选定时刻送达。"
                    else -> "精确提醒权限已授予；锁屏时可提醒，重启解锁、时间或时区变化后自动恢复。系统强行停止或厂商限制后台可能中断。"
                }, 13f, muted))
                button(this, "允许显示提醒通知") {
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
                    else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                }
                if (Build.VERSION.SDK_INT >= 31 && !precise) button(this, "允许准确的闹钟与提醒") { open(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")) }
                val unrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
                addView(label(if (unrestricted) "电池优化：已排除此应用" else "电池优化：系统可能延后后台同步；可在系统设置允许后台运行。", 12f, muted))
                button(this, "查看后台电池限制") { open(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }
            }
            section("Windows 配对").apply {
                val pair = settings.pairing()
                addView(label(if (pair == null) "在电脑双击「跨网配对.cmd」，用手机系统扫码复制配对码，再到这里粘贴。离线仍可采集和确认。"
                    else if (pair.remote) "已配对 · 跨网加密同步\n可使用移动数据。明确收支自动发送，疑似重复项留待核对。电脑离线时保存在手机，恢复后重试。"
                    else "已配对 ${pair.host}:${pair.port}\n同一私网内，HTTPS 证书指纹固定验证；连接失败不清除待同步记录。", 13f, muted))
                button(this, if (pair == null) "粘贴配对码" else "重新配对") { pairingForm() }
                if (pair != null) {
                    addView(label("上次同步 ${stamp(settings.lastSync)} · ${settings.syncStatus}",13f,muted))
                    button(this,"立即与电脑同步") { SyncScheduler.soon(this@MainActivity); toast("发送已确认收支，更新电脑历史和摘要。离线时自动重试。") }
                }
                if (pair != null) button(this, "断开此 Windows") { settings.clearPairing(); PhoneLight.clear(); settings.syncStatus = "已断开配对；手机账目保留"; render() }
            }
        }
        if (tab == 0) {
            if (!reviewOpen && Mirror.revision(store.readableDatabase).isNotEmpty()) {
                button(content,if (historyOpen) "收起电脑流水" else "查看电脑流水") { historyOpen = !historyOpen; page = 0; render() }
                if (historyOpen) {
                    val slice = Mirror.page(store.readableDatabase,page*20,21)
                    if (slice.isNotEmpty() || page>0) section("电脑账本 · 只读").apply {
                        addView(label("按日期、收支和分类显示。已同步的手机记录在下方保留采集凭据，统计只算一次。",12f,muted))
                        for ((day,cents,name) in slice.take(20)) addView(label("$day    $name    ${money(cents)}",14f))
                        controls("上一页" to { if (page>0) { page--; render() } },
                            "第 ${page+1} 页" to {}, "下一页" to { if (slice.size>20) { page++; render() } })
                    }
                }
            }
            section(if (reviewOpen) "待确认和今日记录" else "最近记录").apply {
                val recent = records.asReversed()
                val funding = all.filter { it.state == LedgerState.FUNDING }.associateBy { it.possibleDuplicateId }
                val display = when {
                    reviewOpen -> recent.filter { date(it.occurredAt) == today && it.state != LedgerState.IGNORED }
                    showAll -> recent.take(100)
                    else -> recent.filter { it.state != LedgerState.IGNORED }.take(4)
                }
                val visible = (waiting.asReversed() + display).distinctBy { it.id }
                if (visible.isEmpty()) addView(label(if (reviewOpen) "今天还没有记录。若有消费，请先补记。" else "付款识别后会出现在这里。",14f,muted))
                for (entry in visible) {
                    val row = column().apply { setPadding(0, dp(12), 0, dp(12)) }
                    row.addView(label("${money(entry.amountCents)}  ${kind(entry.kind)}", 18f, if (entry.state == LedgerState.ERROR) Color.rgb(160, 50, 30) else green))
                    row.addView(label("${entry.merchant}\n${source(entry.source)} · ${stamp(entry.occurredAt)} · ${state(entry.state)}", 13f, muted))
                    funding[entry.id]?.let { bank ->
                        row.addView(label("银行卡扣款 · ${bank.merchant} · 只记一次  ›",13f,green).apply {
                            setOnClickListener {
                                AlertDialog.Builder(this@MainActivity).setTitle("银行卡扣款凭证")
                                    .setMessage("银行通知注明对应支付渠道，金额一致、时间相近。已按一笔支出处理。如果实际是两笔，可拆开后单独核对银行记录。")
                                    .setNegativeButton("保留关联",null)
                                    .setPositiveButton("拆开核对") { _,_ -> store.separateFunding(entry.id); render() }.show()
                            }
                        })
                    }
                    entry.lastError?.let { row.addView(label(error(it), 13f, Color.rgb(160, 50, 30))) }
                    entry.possibleDuplicateId?.let { duplicate -> all.firstOrNull { it.id == duplicate }?.let { other ->
                        row.addView(label("可能与 ${source(other.source)} ${stamp(other.occurredAt)} ${money(other.amountCents)} 重复，请核对。", 13f, muted))
                    } }
                    if (entry.state !in setOf(LedgerState.SYNCED, LedgerState.IGNORED)) {
                        if (entry in waiting) button(row, "处理这笔账") { entryForm(entry) }
                        else {
                            row.addView(label("点此修改或忽略",12f,green))
                            row.setOnClickListener { entryForm(entry) }
                        }
                    }
                    addView(row)
                    addView(View(this@MainActivity).apply { setBackgroundColor(Color.rgb(229, 237, 232)) }, LinearLayout.LayoutParams(-1, dp(1)))
                }
                if (!reviewOpen && (records.size > 4 || records.any { it.state == LedgerState.IGNORED }))
                    button(this, if (showAll) "收起记录" else "查看更多手机记录") { showAll = !showAll; render() }
                if (showAll && !reviewOpen && records.size>100) addView(label("显示最近 100 笔和所有待确认项。",12f,muted))
                if (reviewOpen && waiting.isEmpty()) button(this,"今天没有遗漏，完成核对") {
                    store.settle(System.currentTimeMillis())
                    if (store.list().any { it.state == LedgerState.REVIEW || it.state == LedgerState.ERROR }) {
                        toast("有新记录，请先核对")
                    } else {
                        CaptureHealth.markChecked(this@MainActivity)
                        val manager = getSystemService(android.app.NotificationManager::class.java)
                        manager.cancel(501)
                        manager.cancel(502)
                        SyncScheduler.soon(this@MainActivity)
                        reviewOpen = false
                        scroller?.scrollTo(0,0)
                        toast("今天已核对")
                    }
                    render()
                }
            }
        }
        if (tab == 2) content.addView(label("今日人工操作约 ${ManualEffort.seconds(this)} 秒，按前台活跃时间估计。",12f,muted))
        scroll.post { scroll.scrollTo(0, previousY) }
    }
    private var exportPreview: String? = null
    private fun diagnostics() {
        val running = CaptureTrace.active(this)
        val log = CaptureTrace.report(this)
        val box = column(18)
        val chooser = RadioGroup(this)
        val week = RadioButton(this).apply { text="7 天"; id=View.generateViewId() }
        if (!running) {
            box.addView(label("支付格式诊断",17f))
            box.addView(label("仅检查已开启的支付来源。保留通知字段、文案结构和处理结果。金额与账号用 # 代替，自由文本按长度遮挡。验证码和普通聊天不保存。",13f,muted))
            val day = RadioButton(this).apply { text="24 小时"; id=View.generateViewId() }
            chooser.orientation=RadioGroup.HORIZONTAL
            chooser.addView(day); chooser.addView(week); chooser.check(day.id)
            box.addView(chooser)
            if (log.isNotEmpty()) box.addView(label("上次诊断已停止。重开会清空旧记录，请先导出。",13f,green))
        } else {
            box.addView(label("诊断中 · "+stamp(CaptureTrace.until(this))+" 自动停止",16f))
        }
        box.addView(label("通知服务"+(if (CaptureHealth.notificationConnected) "已连接" else "未连接")+
            "  ·  页面服务"+(if (CaptureHealth.accessibilityConnected) "已连接" else "未连接"),13f))
        if (!settings.enabled) box.addView(label("请先在设置开启本机采集。",13f,green))
        if (log.isNotEmpty()) {
            box.addView(label(CaptureTrace.summary(this),14f))
            box.addView(label("保存为 TXT 后，把文件附在当前对话即可。不会随账本同步。待确认交易请在首页处理。",13f,muted))
            button(box,"预览并导出脱敏诊断") { previewTrace(CaptureTrace.export(this)) }
            button(box,"查看未识别和待核对记录") {
                val issues = CaptureTrace.report(this,true)
                if (issues.isEmpty()) toast("目前没有未识别或待核对的通知") else previewTrace(issues,false)
            }
            box.addView(label("最近处理 · 长按可复制",14f))
            box.addView(label(log.take(1800),13f).apply { setTextIsSelectable(true) })
        }
        box.addView(label("保留最近 300 条通知明细和 100 条处理记录。结束一天后再打开时清空。没有事件时先检查服务连接和支付应用的通知设置。",12f,muted))
        val dialog = AlertDialog.Builder(this).setTitle("漏记排查")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭",null)
        if (!running) dialog.setPositiveButton(if (log.isEmpty()) "开启诊断" else "清空并重开") { _,_ ->
            CaptureTrace.start(this,if(week.isChecked) 7 else 1)
            render(); toast("已开启，付款后回到设置查看处理记录")
        }
        if (log.isNotEmpty()) dialog.setNeutralButton("停止并清空") { _,_ ->
            exportPreview=null
            CaptureTrace.clear(this); render()
        }
        dialog.show()
    }

    private fun previewTrace(text: String,save: Boolean=true) {
        if (text.isEmpty()) { toast("诊断已到期，请重新开启"); return }
        val box=column(16)
        val pageLabel=label("",12f,muted)
        box.addView(pageLabel)
        val detail=label("",13f).apply { setTextIsSelectable(true) }
        val scroll=ScrollView(this).apply { addView(detail) }
        val pages=(text.length+5999)/6000
        var index=0
        fun showPage(i: Int) {
            index=i.coerceIn(0,pages-1)
            pageLabel.text=String.format(Locale.ROOT,"第 %d / %d 页 · 仅手动保存到你选择的位置",index+1,pages)
            detail.text=text.substring(index*6000,minOf((index+1)*6000,text.length))
            scroll.scrollTo(0,0)
        }
        if (pages>1) box.controls("上一页" to { showPage(index-1) }, "下一页" to { showPage(index+1) })
        box.addView(scroll,LinearLayout.LayoutParams(-1,-2,1f))
        showPage(0)
        val dialog=AlertDialog.Builder(this).setTitle(if(save) "脱敏诊断预览" else "需排查的通知")
            .setView(box).setNegativeButton("返回",null)
        if (save) dialog.setPositiveButton("保存 TXT") { _,_ ->
            exportPreview=text
            val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE,"指南灯诊断-"+LocalDate.now()+".txt")
            try { startActivityForResult(intent,160) }
            catch (_:android.content.ActivityNotFoundException) { exportPreview=null; toast("未找到文件选择器，可长按预览内容复制") }
        }
        dialog.show()
    }

    @Deprecated("Platform activity result for the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=160) return
        val preview=exportPreview
        exportPreview=null
        if(resultCode!=RESULT_OK) return
        val uri=data?.data
        if (preview==null || uri?.scheme!="content") { toast("未保存，请重新预览导出"); return }
        Thread {
            val ok=runCatching {
                requireNotNull(contentResolver.openOutputStream(uri,"wt")).bufferedWriter(Charsets.UTF_8).use { it.write(preview) }
            }.isSuccess
            runOnUiThread { if (!isDestroyed) toast(if(ok) "已保存，可将 TXT 文件附在对话里" else "保存失败，请换个位置重试") }
        }.start()
    }
    private fun input(parent: LinearLayout, hint: String, text: String = "", numeric: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint; setText(text); setTextColor(ink); setSingleLine()
        if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }
    private fun pairingForm(prefill: String = "") {
        val box = column(20)
        box.addView(label("跨网配对会使用移动数据和公共中继，中继可见连接信息。明确收支会尽快自动同步。配对后向电脑发送账目、权限及同步状态、手机操作时间和回复次数，并读取周月摘要。若使用历史同步码，还会在本机保存日期、金额、分类、登记日期和灯阵参数，断开时清除电脑副本。配对码由 Android Keystore 加密保存，持有码者可入账及读取摘要。泄露时请在电脑撤销配对。", 14f, muted))
        val field = input(box, "fortune1:…", prefill)
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val dialog = AlertDialog.Builder(this).setTitle("连接 Windows").setView(box).setNegativeButton("取消", null).setPositiveButton("保存配对", null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try { settings.savePairing(Pairing.fromCode(field.text.toString().trim())); PhoneLight.clear(); SyncScheduler.soon(this); dialog.dismiss(); render() }
            catch (e: Exception) { field.error = if (e is IllegalArgumentException) e.message else "配对码无法保存，请检查格式或设备安全存储" }
        } }
        dialog.show()
    }
    private fun entryForm(entry: LedgerEntry?) {
        val box = column(20)
        val amount = input(box, "金额（元，正数）", entry?.amountCents?.let { BigDecimal.valueOf(it, 2).toPlainString() }.orEmpty(), true)
        val merchant = input(box, "商户或简短说明", entry?.merchant.orEmpty())
        val day = input(box, "日期 YYYY-MM-DD（北京时间）", (entry?.let { date(it.occurredAt) } ?: LocalDate.now(ZoneId.of("Asia/Shanghai"))).toString())
        day.isEnabled = entry == null
        val kinds = listOfNotNull(Kind.UNKNOWN.takeIf { entry?.kind == Kind.UNKNOWN }, Kind.EXPENSE, Kind.INCOME, Kind.REFUND, Kind.TRANSFER)
        box.addView(label("类型"))
        val type = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, kinds.map(::kind)); setSelection(kinds.indexOf(entry?.kind).coerceAtLeast(0)) }
        box.addView(type)
        val originals = store.list().filter { it.kind == Kind.EXPENSE && it.state in setOf(LedgerState.READY, LedgerState.SYNCED) && it.id != entry?.id }
        box.addView(label("退款原账（仅退款需要；原支出先确认）", 13f, muted))
        val original = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("选择原支出") + originals.map { "${date(it.occurredAt)} ${money(it.amountCents)} ${it.merchant}" })
            setSelection(originals.indexOfFirst { it.id == entry?.originalId } + 1)
        }
        box.addView(original)
        val message = label("确认表示这是一笔独立交易。转账/非收支将留待核对，不当作收入或支出同步。", 13f, muted); box.addView(message)
        val scroll = ScrollView(this).apply { addView(box) }
        val builder = AlertDialog.Builder(this).setTitle(if (entry == null) "补记一笔" else "核对这笔记录").setView(scroll).setNegativeButton("取消", null).setPositiveButton("确认保存", null)
        if (entry != null) builder.setNeutralButton("忽略此笔", null)
        val dialog = builder.create()
        if (entry?.possibleDuplicateId != null) button(box, "这是重复通知，保留对应原记录") {
            if (InFlightLedger.edit(entry.id) { store.markDuplicate(entry.id) }) { dialog.dismiss(); render() } else message.text = "此笔正在同步、等待上次发送回执或有关联退款，请恢复与 Windows 连接后再核对。"
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val cents = BigDecimal(amount.text.toString().trim()).movePointRight(2).longValueExact()
                    require(cents in 1..99_999_999_999L) { "金额须为大于0的有效金额，最多两位小数" }
                    val chosenDay = LocalDate.parse(day.text.toString().trim())
                    require(!chosenDay.isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai")))) { "日期不能晚于今天" }
                    val chosenKind = kinds[type.selectedItemPosition]
                    require(chosenKind != Kind.UNKNOWN) { "请先选择支出、收入、退款或转账" }
                    val originalId = if (chosenKind == Kind.REFUND) originals.getOrNull(original.selectedItemPosition - 1)?.id else null
                    require(chosenKind != Kind.REFUND || originalId != null) { "退款必须选择已确认的原支出" }
                    require(merchant.text.length <= 80) { "说明请保持在80字以内" }
                    if (entry == null) store.addManual(chosenDay.atTime(12, 0).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli(), cents, chosenKind, merchant.text.toString(), originalId)
                    else require(InFlightLedger.edit(entry.id) { store.review(entry.id, chosenKind, originalId, cents, merchant.text.toString()) }) { "此笔正在同步或等待上次回执，请先恢复与 Windows 连接；也请核对原支出和退款余额" }
                    SyncScheduler.soon(this); dialog.dismiss(); render()
                } catch (e: Exception) { message.text = if (e is NumberFormatException || e is ArithmeticException) "请输入有效金额，最多两位小数" else e.message ?: "请检查输入"; message.setTextColor(Color.rgb(160, 50, 30)) }
            }
            if (entry != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (InFlightLedger.edit(entry.id) { store.ignore(entry.id) }) { dialog.dismiss(); render() } else message.text = "此笔正在同步、等待回执、已同步或有关联退款，请恢复连接或核对原记录。"
            }
        }
        dialog.show()
    }
}
