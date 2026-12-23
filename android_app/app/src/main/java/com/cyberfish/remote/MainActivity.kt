package com.cyberfish.remote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.Switch
import android.widget.Spinner
import android.widget.ArrayAdapter
import java.util.UUID
import java.util.Calendar
import java.util.ArrayDeque

class MainActivity : Activity() {
    private val requestBluetoothEnable = 8
    private val serviceId = UUID.fromString("12345678-1234-5678-1234-56789abcdef0")
    private val commandId = UUID.fromString("12345678-1234-5678-1234-56789abcdef1")
    private val statusId = UUID.fromString("12345678-1234-5678-1234-56789abcdef2")
    private val cccdId = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private var gatt: BluetoothGatt? = null
    private var commandChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private lateinit var statusText: TextView
    private lateinit var balanceText: TextView
    private lateinit var pageHost: FrameLayout
    private lateinit var marketPage: View
    private lateinit var focusPresetRow: LinearLayout
    private lateinit var focusTimerText: TextView
    private lateinit var focusStateText: TextView
    private lateinit var wifiStateText: TextView
    private lateinit var scanButton: Button
    private val pages = mutableListOf<View>()
    private val tabButtons = mutableListOf<TextView>()
    private val fishCountLabels = mutableMapOf<String, MutableList<TextView>>()
    private val fishPreviewViews = mutableMapOf<String, View>()
    private val placementButtons = mutableMapOf<String, Button>()
    private val bioPlacementButtons = mutableMapOf<String, Button>()
    private lateinit var seaweedPlacementButton: Button
    private lateinit var navIndicator: View
    private lateinit var navTrack: FrameLayout
    private var navTouchX = 0f
    private var navTouchOffset = 0f
    private var selectedTab = 0
    private var wifiWriteQueue: ArrayDeque<ByteArray>? = null
    private val focusPrefs by lazy { getSharedPreferences("cyberfish_focus", MODE_PRIVATE) }
    private val focusHandler = Handler(Looper.getMainLooper())
    private var selectedFocusMinutes = 25
    private var selectedBreakMinutes = 5
    private var isBreakPhase = false
    private var focusRemainingMs = 25L * 60_000L
    private var focusEndAtMs = 0L
    private var focusRunning = false
    private var rewardInFlight = 0
    private var walletDirty = false
    private var walletSyncInFlight = false
    private var walletSyncCoins = 0
    private var walletSyncFish = 0
    private var walletSyncPending = 0
    private var refreshStatsChart: (() -> Unit)? = null
    private var marketOpen = false
    private var linkedTask = ""

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull()
            if (name == "CyberFish") {
                val boundId = focusPrefs.getString("bound_tank_id", null)
                if (boundId != null && boundId != device.address) {
                    runOnUiThread { statusText.text = "此 App 已绑定另一台鱼缸" }
                    return
                }
                stopScan()
                runOnUiThread { statusText.text = "发现鱼缸，正在连接…" }
                connect(device)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            runOnUiThread { scanning = false; statusText.text = "扫描失败 · 请稍后重试"; scanButton.text = "重试连接"; scanButton.isEnabled = true }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val existingId = focusPrefs.getString("bound_tank_id", null)
                val currentId = g.device.address
                if (existingId != null && existingId != currentId) {
                    runOnUiThread { statusText.text = "绑定 ID 不匹配，已拒绝连接" }
                    g.disconnect(); g.close(); return
                }
                if (existingId == null) focusPrefs.edit().putString("bound_tank_id", currentId).apply()
                runOnUiThread { statusText.text = "已绑定鱼缸 · ${currentId.takeLast(5)}，读取状态…" }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runOnUiThread { statusText.text = "未连接。点“连接鱼缸”重新连接。" }
                g.close()
                if (gatt === g) gatt = null
            }
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val service = g.getService(serviceId)
            commandChar = service?.getCharacteristic(commandId)
            val state = service?.getCharacteristic(statusId)
            if (commandChar == null || state == null) {
                runOnUiThread { statusText.text = "BLE 服务不匹配，请先烧录新版固件。" }
                return
            }
            statusChar = state
            g.setCharacteristicNotification(state, true)
            state.getDescriptor(cccdId)?.let { d ->
                if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                else { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
            } ?: readStatus(g, state)
            runOnUiThread { statusText.text = "专属鱼缸已连接" }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == cccdId && status == BluetoothGatt.GATT_SUCCESS) statusChar?.let { readStatus(g, it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == statusId) updateState(characteristic.value)
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == statusId) updateState(value)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == statusId) {
                updateState(value)
                syncPhoneTime()
                send(15, byteArrayOf(if (focusPrefs.getBoolean("clock_visible", true)) 1 else 0))
                walletDirty = true
            }
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (characteristic.uuid != commandId) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (walletSyncInFlight) { walletSyncInFlight = false; walletDirty = true }
                rewardInFlight = 0
                runOnUiThread { wifiStateText.text = "发送失败，请重试"; wifiWriteQueue?.clear() }
                return
            }
            if (walletSyncInFlight) {
                walletSyncInFlight = false
                val pendingNow = focusPrefs.getInt("pending_coins", 0)
                focusPrefs.edit().putInt("pending_coins", (pendingNow - walletSyncPending).coerceAtLeast(0)).apply()
                if (focusPrefs.getInt("fish_coins", 0) != walletSyncCoins || focusPrefs.getInt("fish_count_local", 1) != walletSyncFish) walletDirty = true
                runOnUiThread { updateBalanceFromPrefs() }
                syncSpeciesToDevice()
            }
            if (rewardInFlight > 0) {
                val pending = focusPrefs.getInt("pending_coins", 0)
                focusPrefs.edit().putInt("pending_coins", (pending - rewardInFlight).coerceAtLeast(0)).apply()
                rewardInFlight = 0
                runOnUiThread { updateBalanceFromPrefs() }
            }
            writeNextWifiPacket(g)
            if (wifiWriteQueue == null) syncLocalWallet()
        }
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == statusId) {
                updateState(characteristic.value)
                syncPhoneTime()
                walletDirty = true
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUiModern()
        restoreFocusTimer()
        if (hasPermissions()) initScanner() else requestPermissions(requiredPermissions(), 7)
    }

    override fun onResume() {
        super.onResume()
        if (::statusText.isInitialized && !scanning && gatt == null) refreshBluetoothState()
    }

    @Deprecated("Android system Bluetooth enable result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestBluetoothEnable) {
            refreshBluetoothState()
            if (resultCode == RESULT_OK && (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true) {
                statusText.text = "蓝牙已开启，正在查找鱼缸…"
                statusText.postDelayed({ beginScan() }, 250)
            } else {
                statusText.text = "蓝牙仍处于关闭状态"
            }
        }
    }

    private fun buildUi() {
        window.statusBarColor = 0xfff9fafb.toInt()
        window.navigationBarColor = 0xfff4f5f7.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xfff4f5f7.toInt()) }
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(28)) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        brand.addView(label("我的数字鱼缸", 27f, 0xff17191c.toInt(), true))
        brand.addView(label("CYBERFISH  ·  AQUARIUM", 10f, 0xff8a8d93.toInt(), true).apply { letterSpacing = .12f; setPadding(0, dp(3), 0, 0) })
        top.addView(brand)
        val dot = TextView(this).apply { text = "●"; textSize = 10f; setTextColor(0xffe09b42.toInt()); setPadding(0, 0, dp(5), 0) }
        statusText = TextView(this).apply { text = "未连接"; textSize = 12f; setTextColor(0xff555a61.toInt()); setPadding(0, 0, 0, 0) }
        val statusPill = LinearLayout(this).apply { gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL; setPadding(dp(11), dp(8), dp(11), dp(8)); background = rounded(0xffffffff.toInt(), 30) }
        statusPill.addView(dot); statusPill.addView(statusText); top.addView(statusPill)
        content.addView(top)
        content.addView(TextView(this).apply { text = "把一点海底带在身边。"; textSize = 15f; setTextColor(0xff777b82.toInt()); setPadding(0, dp(12), 0, dp(17)) })

        content.addView(section("场景", "左右滑动，点按切换屏幕"))
        val sceneScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false }
        val sceneStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sceneStrip.addView(sceneTile("🐠", "海底鱼缸", "鱼群巡游", 0xffe8f6f1.toInt()) { send(2) }, LinearLayout.LayoutParams(dp(154), dp(138)).apply { rightMargin = dp(8) })
        sceneStrip.addView(sceneTile("🎆", "赛博烟花", "霓虹绽放", 0xfff0edff.toInt()) { send(3) }, LinearLayout.LayoutParams(dp(154), dp(138)).apply { rightMargin = dp(8) })
        sceneStrip.addView(sceneTile("🍅", "番茄专注", "专注换鱼", 0xfffff1e8.toInt()) { send(5, byteArrayOf(25, 0)) }, LinearLayout.LayoutParams(dp(154), dp(138)).apply { rightMargin = dp(8) })
        sceneStrip.addView(sceneTile("💜", "粒子爱心", "呼吸旋转", 0xffffedf3.toInt()) { send(4) }, LinearLayout.LayoutParams(dp(154), dp(138)))
        sceneScroll.addView(sceneStrip); content.addView(sceneScroll)

        val hero = card(0xffe4f2ed.toInt(), 22)
        hero.addView(label("YOUR AQUARIUM", 10f, 0xff578878.toInt(), true).apply { letterSpacing = .16f })
        hero.addView(label("海底正在发光", 23f, 0xff173d35.toInt(), true).apply { setPadding(0, dp(8), 0, dp(3)) })
        hero.addView(label("鱼群 · 海龟 · 螃蟹 · 皮皮虾", 12f, 0xff5c7c73.toInt()))
        hero.addView(label("🐠    🫧    🐢    🫧", 25f, 0xff286353.toInt()).apply { setPadding(0, dp(9), 0, 0) })
        content.addView(hero)

        val connectCard = card(0xffffffff.toInt(), 18)
        val connectRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val connectCopy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        connectCopy.addView(label("设备连接", 16f, 0xff202329.toInt(), true))
        connectCopy.addView(label("通过蓝牙连接你的鱼缸", 12f, 0xff858990.toInt()).apply { setPadding(0, dp(4), 0, 0) })
        connectRow.addView(connectCopy)
        scanButton = button("连接", true) { beginScan() }.apply { layoutParams = LinearLayout.LayoutParams(dp(86), dp(42)) }
        connectRow.addView(scanButton); connectCard.addView(connectRow); content.addView(connectCard)

        content.addView(section("鱼缸互动", "给小鱼一点回应"))
        val interactionCard = card(0xffffffff.toInt(), 18)
        interactionCard.addView(label("投喂小鱼或敲敲玻璃", 13f, 0xff777b82.toInt()).apply { setPadding(0, 0, 0, dp(10)) })
        row(interactionCard,
            button("投喂小鱼", true) { send(9); toast("撒下鱼食，小鱼来啦") },
            button("敲敲玻璃", false) { send(10); toast("咚！鱼群散开了") })
        content.addView(interactionCard)

        content.addView(section("专注控制", "25 分钟一轮"))
        val timerCard = card(0xffffffff.toInt(), 18)
        val timerTitle = label("番茄时钟", 16f, 0xff202329.toInt(), true)
        timerCard.addView(timerTitle)
        timerCard.addView(label("完成一轮后自动获得 1 个番茄币", 12f, 0xff858990.toInt()).apply { setPadding(0, dp(5), 0, dp(12)) })
        row(timerCard, button("开始专注", true) { send(5, byteArrayOf(25, 0)) }, button("暂停 / 继续", false) { send(6) })
        row(timerCard, button("重置", false) { send(7) }, button("回到鱼缸", false) { send(2) })
        content.addView(timerCard)

        content.addView(section("鱼缸收藏", "你的养鱼进度"))
        val collection = card(0xffffffff.toInt(), 18)
        balanceText = label("🍅  0 番茄币       🐟  1 条鱼", 17f, 0xff25282d.toInt(), true).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(15)) }
        collection.addView(balanceText)
        collection.addView(label("霓虹鱼 · 金鱼 · 海龟 · 螃蟹 · 皮皮虾 · 海草", 12f, 0xff777b82.toInt()).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(13)) })
        collection.addView(button("用 1 个番茄币兑换鱼", true) { send(8) })
        content.addView(collection)
        content.addView(label("CyberFish  ·  手机与鱼缸通过 BLE 通信", 11f, 0xffa0a3a8.toInt()).apply { gravity = Gravity.CENTER; setPadding(0, dp(20), 0, dp(4)) })
        scroll.addView(content); page.addView(scroll); setContentView(page)
        for (i in 0 until content.childCount) {
            val child = content.getChildAt(i)
            child.alpha = 0f; child.translationY = dp(10).toFloat()
            child.animate().alpha(1f).translationY(0f).setStartDelay((i * 35).toLong()).setDuration(320).start()
        }
    }

    private fun buildUiModern() {
        window.statusBarColor = 0xfff9fafb.toInt()
        window.navigationBarColor = 0xffffffff.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xfff9fafb.toInt()) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        brand.addView(label("专注", 24f, 0xff111827.toInt(), true))
        brand.addView(label("CYBERFISH  ·  FOCUS", 9f, 0xff6b7280.toInt(), true).apply { letterSpacing = .13f; setPadding(0, dp(2), 0, 0) })
        header.addView(brand)
        val connection = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusText = TextView(this).apply { text = "检查蓝牙…"; textSize = 12f; maxLines = 1; maxWidth = dp(128); setTextColor(0xff6b7280.toInt()); ellipsize = android.text.TextUtils.TruncateAt.END }
        connection.addView(statusText)
        scanButton = button("连接鱼缸", true) { beginScan() }.apply { layoutParams = LinearLayout.LayoutParams(dp(108), dp(48)).apply { leftMargin = dp(8) } }
        connection.addView(scanButton); header.addView(connection); root.addView(header)

        pageHost = FrameLayout(this)
        root.addView(pageHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val nav = FrameLayout(this).apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(0xfff9fafb.toInt())
        }
        navTrack = FrameLayout(this).apply {
            background = rounded(0xffedf1f6.toInt(), 22)
            clipChildren = false
            clipToPadding = false
        }
        // A single saturated active pill gives the draggable tab a clear destination.
        navIndicator = View(this).apply {
            // Keep the indicator flat and pale so it can never visually bury its label.
            background = rounded(0xffdbeafe.toInt(), 18)
            elevation = 0f
        }
        navTrack.addView(navIndicator, FrameLayout.LayoutParams(dp(64), dp(40)))
        val navLabels = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val names = listOf("专注", "计划", "统计")
        for (i in names.indices) {
            val item = TextView(this).apply {
                text = names[i]
                textSize = 14f
                gravity = Gravity.CENTER
                includeFontPadding = false
                minHeight = dp(44)
                setPadding(dp(4), 0, dp(4), 0)
                // Keep tab labels above the elevated active pill so white text stays visible.
                elevation = dp(5).toFloat()
            }
            tabButtons.add(item)
            navLabels.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        navTrack.addView(navLabels, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        navLabels.elevation = dp(2).toFloat()
        navLabels.bringToFront()
        navTrack.isClickable = true
        navTrack.setOnTouchListener { _, event ->
            val segment = navTrack.width.toFloat() / tabButtons.size.coerceAtLeast(1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { navTouchX = event.x; navTouchOffset = navIndicator.translationX; true }
                MotionEvent.ACTION_MOVE -> {
                    val minX = dp(4).toFloat()
                    val maxX = (navTrack.width - segment).coerceAtLeast(0f) + dp(4)
                    navIndicator.translationX = (navTouchOffset + event.x - navTouchX).coerceIn(minX, maxX)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val target = (event.x / segment).toInt().coerceIn(0, tabButtons.lastIndex)
                    showTab(target); navTrack.performClick(); true
                }
                MotionEvent.ACTION_CANCEL -> { positionNavIndicator(true); true }
                else -> true
            }
        }
        nav.addView(navTrack, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        navTrack.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionNavIndicator(false) }
        root.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)))
        setContentView(root)
        pages.clear()
        pages.add(makeFocusPage())
        pages.add(makePlanPage())
        pages.add(makeStatsPage())
        marketPage = makeCollectionPage()
        updateBalanceFromPrefs()
        showTab(0, false)
    }

    private fun positionNavIndicator(animate: Boolean) {
        if (!::navTrack.isInitialized || !::navIndicator.isInitialized || tabButtons.isEmpty() || navTrack.width == 0) return
        val segment = navTrack.width / tabButtons.size
        val params = navIndicator.layoutParams as FrameLayout.LayoutParams
        params.width = segment - dp(8); params.height = navTrack.height - dp(8); params.topMargin = dp(4)
        navIndicator.layoutParams = params
        val target = selectedTab * segment + dp(4).toFloat()
        if (animate) navIndicator.animate().translationX(target).setDuration(260).setInterpolator(DecelerateInterpolator()).start() else navIndicator.translationX = target
    }

    private fun scrollPage(content: LinearLayout): View = ScrollView(this).apply {
        isFillViewport = true; clipToPadding = false; addView(content)
    }
    private fun pageContent() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(16)) }

    private fun makePlanPage(): View {
        val content = pageContent()
        content.addView(section("计划", "把要做的事拆成一轮一轮专注"))
        val editorCard = card(0xffffffff.toInt(), 16)
        val objective = EditText(this).apply {
            hint = "OKR 目标：例如，稳定完成本周复习计划"
            setText(focusPrefs.getString("okr_objective", ""))
            textSize = 15f; setPadding(dp(14), dp(8), dp(14), dp(8)); background = rounded(0xfff3f4f6.toInt(), 12)
        }
        editorCard.addView(objective, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { bottomMargin = dp(8) })
        val keyResults = EditText(this).apply {
            hint = "关键结果：每行一项，可关联下方计划"
            setText(focusPrefs.getString("okr_results", ""))
            textSize = 14f; minLines = 2; gravity = Gravity.TOP; setPadding(dp(14), dp(10), dp(14), dp(10)); background = rounded(0xfff3f4f6.toInt(), 12)
        }
        editorCard.addView(keyResults, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(84)).apply { bottomMargin = dp(8) })
        editorCard.addView(button("保存 OKR", false) {
            focusPrefs.edit().putString("okr_objective", objective.text.toString().trim()).putString("okr_results", keyResults.text.toString().trim()).apply()
            toast("OKR 已保存")
        })
        val calendarCard = card(0xffffffff.toInt(), 16)
        calendarCard.addView(label("计划日历", 16f, 0xff111827.toInt(), true))
        val calendarModes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(4)) }
        val calendarBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        val calendarModeButtons = mutableListOf<Button>()
        var calendarMode = 0
        fun renderCalendar() {
            calendarBody.removeAllViews()
            val now = Calendar.getInstance()
            if (calendarMode == 0) {
                calendarBody.addView(label("今天 · ${now.get(Calendar.YEAR)}年${now.get(Calendar.MONTH) + 1}月${now.get(Calendar.DAY_OF_MONTH)}日", 14f, 0xff334155.toInt(), true))
                calendarBody.addView(label("今日专注 ${focusPrefs.getInt("day_%04d%02d%02d".format(now.get(Calendar.YEAR), now.get(Calendar.MONTH)+1, now.get(Calendar.DAY_OF_MONTH)), 0)} 分钟", 12f, 0xff64748b.toInt()).apply { setPadding(0, dp(5), 0, 0) })
            } else if (calendarMode == 1) {
                val week = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (offset in 6 downTo 0) {
                    val d = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -offset) }
                    val key = "day_%04d%02d%02d".format(d.get(Calendar.YEAR), d.get(Calendar.MONTH)+1, d.get(Calendar.DAY_OF_MONTH))
                    val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = rounded(if (offset == 0) 0xffe7f0ff.toInt() else 0xfff6f7f9.toInt(), 10); setPadding(0, dp(8), 0, dp(8)) }
                    cell.addView(label(listOf("日","一","二","三","四","五","六")[d.get(Calendar.DAY_OF_WEEK)-1], 11f, 0xff64748b.toInt()))
                    cell.addView(label("${d.get(Calendar.DAY_OF_MONTH)}", 13f, 0xff1f2937.toInt(), true))
                    cell.addView(label("${focusPrefs.getInt(key, 0)}′", 9f, 0xff3b82f6.toInt()))
                    week.addView(cell, LinearLayout.LayoutParams(0, dp(64), 1f).apply { if (offset < 6) leftMargin = dp(3) })
                }
                calendarBody.addView(week)
            } else {
                val month = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1) }
                calendarBody.addView(label("${month.get(Calendar.YEAR)}年${month.get(Calendar.MONTH)+1}月 · 专注记录", 14f, 0xff334155.toInt(), true))
                val firstOffset = (month.get(Calendar.DAY_OF_WEEK) + 5) % 7
                val total = month.getActualMaximum(Calendar.DAY_OF_MONTH)
                val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
                var day = 1
                repeat(6) { weekIndex ->
                    val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    repeat(7) { col ->
                        val n = weekIndex * 7 + col - firstOffset + 1
                        val cell = if (n in 1..total) {
                            val key = "day_%04d%02d%02d".format(month.get(Calendar.YEAR), month.get(Calendar.MONTH)+1, n)
                            val minutes = focusPrefs.getInt(key, 0)
                            label("$n" + if (minutes > 0) "\n•" else "", 11f, if (minutes > 0) 0xff2563eb.toInt() else 0xff64748b.toInt()).apply { gravity = Gravity.CENTER; background = rounded(if (minutes > 0) 0xffe8f1ff.toInt() else 0xfff6f7f9.toInt(), 8) }
                        } else View(this)
                        line.addView(cell, LinearLayout.LayoutParams(0, dp(32), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
                    }
                    grid.addView(line)
                }
                calendarBody.addView(grid)
            }
        }
        listOf("日", "周", "月").forEachIndexed { i, title ->
            val b = button(title, i == 0) {
                calendarMode = i; renderCalendar()
                calendarModeButtons.forEachIndexed { j, item -> item.background = rounded(if (j == i) 0xff3b82f6.toInt() else 0xffeef0f2.toInt(), 22); item.setTextColor(if (j == i) Color.WHITE else 0xff3c4148.toInt()) }
            }
            calendarModeButtons.add(b)
            calendarModes.addView(b, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (i > 0) leftMargin = dp(6) })
        }
        calendarCard.addView(calendarModes); calendarCard.addView(calendarBody); renderCalendar()
        val setNames = (focusPrefs.getStringSet("plan_sets", setOf("日常")) ?: setOf("日常")).toMutableSet().apply { if (isEmpty()) add("日常") }
        val selectedSet = focusPrefs.getString("selected_plan_set", "日常") ?: "日常"
        val setRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val setSpinner = Spinner(this)
        fun setAdapter(select: String) {
            val sorted = setNames.sorted()
            setSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sorted)
            setSpinner.setSelection(sorted.indexOf(select).coerceAtLeast(0))
        }
        setAdapter(if (selectedSet in setNames) selectedSet else setNames.first())
        setRow.addView(setSpinner, LinearLayout.LayoutParams(0, dp(48), 1f))
        setRow.addView(button("＋ 计划集", false) {
            val input = EditText(this).apply { hint = "例如：考试复习"; maxLines = 1 }
            AlertDialog.Builder(this).setTitle("新建计划集").setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("创建") { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isNotEmpty()) {
                        setNames.add(name); focusPrefs.edit().putStringSet("plan_sets", setNames).putString("selected_plan_set", name).apply()
                        setAdapter(name); setSpinner.setSelection(setNames.sorted().indexOf(name))
                    }
                }.show()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(120), dp(48)) })
        editorCard.addView(setRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(16) })
        val input = EditText(this).apply {
            hint = "例如：复习英语 25 分钟"; maxLines = 1; textSize = 15f
            setPadding(dp(16), 0, dp(16), 0); background = rounded(0xfff3f4f6.toInt(), 8)
        }
        editorCard.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(16) })
        val planList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun renderPlans() {
            planList.removeAllViews()
            val set = setSpinner.selectedItem?.toString() ?: "日常"
            focusPrefs.edit().putString("selected_plan_set", set).apply()
            val key = "plans_${set.hashCode()}"
            val plans = focusPrefs.getStringSet(key, emptySet())?.toList().orEmpty().sorted()
            if (plans.isEmpty()) planList.addView(label("这个计划集还没有任务。", 14f, 0xff6b7280.toInt()).apply { setPadding(0, dp(10), 0, dp(10)) })
            plans.forEach { task ->
                val item = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
                val doneKey = "done_${set.hashCode()}_${task.hashCode()}"
                val check = CheckBox(this).apply { text = task; textSize = 14f; setTextColor(0xff111827.toInt()); isChecked = focusPrefs.getBoolean(doneKey, false) }
                check.setOnCheckedChangeListener { _, checked -> focusPrefs.edit().putBoolean(doneKey, checked).apply() }
                item.addView(check, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                item.addView(button("专注", true) { linkedTask = task; focusPrefs.edit().putString("linked_task", task).apply(); showTab(0); startFocusTimer() }.apply { layoutParams = LinearLayout.LayoutParams(dp(80), dp(48)) })
                planList.addView(item)
            }
        }
        setSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = renderPlans()
        }
        editorCard.addView(button("新增计划", true) {
            val task = input.text.toString().trim()
            if (task.isNotEmpty()) {
                val set = setSpinner.selectedItem?.toString() ?: "日常"
                val key = "plans_${set.hashCode()}"
                val plans = focusPrefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
                plans.add(task); focusPrefs.edit().putStringSet(key, plans).apply(); input.text.clear(); renderPlans()
            }
        })
        editorCard.addView(planList)
        content.addView(editorCard)
        content.addView(calendarCard)
        renderPlans()
        return scrollPage(content)
    }

    private fun makeFocusPage(): View {
        val content = pageContent()
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(8), dp(2), dp(12)) }
        val titleColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        titleColumn.addView(label("专注", 26f, 0xff111827.toInt(), true))
        titleColumn.addView(label("FOCUS · WORK / REST", 10f, 0xff6b7280.toInt(), true).apply { letterSpacing = .10f; setPadding(0, dp(2), 0, 0) })
        titleRow.addView(titleColumn)
        val marketButton = button("🛍 鱼市", false) { openMarket() }.apply { layoutParams = LinearLayout.LayoutParams(dp(104), dp(44)) }
        titleRow.addView(marketButton)
        content.addView(titleRow)

        val focus = card(0xffffffff.toInt(), 22)
        focusStateText = label("工作 25 分 · 休息 5 分", 14f, 0xff6b7280.toInt(), true).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4)) }
        focusTimerText = label("25:00", 54f, 0xff2563eb.toInt(), true).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(12)) }
        focus.addView(focusStateText); focus.addView(focusTimerText)
        row(focus,
            button("默认 25 / 5", !focusPrefs.contains("duration_work")) { selectFocusDurations(25, 5); toast("已切换默认番茄周期") },
            button("自定义时长", false) { showDurationDialog() })
        focusPresetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(3), 0, dp(10)) }
        focus.addView(focusPresetRow)
        refreshDurationPresets()
        focus.addView(button("开始专注", true) { startFocusTimer() }.apply { textSize = 16f; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply { bottomMargin = dp(8) } })
        row(focus, button("暂停 / 继续", false) { toggleFocusTimer() }, button("重置", false) { resetFocusTimer() })
        focus.addView(label("完成工作段后自动进入休息，并按专注时长获得鱼币。", 12f, 0xff6b7280.toInt()).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) })
        content.addView(focus)

        val linked = focusPrefs.getString("linked_task", "") ?: ""
        if (linked.isNotBlank()) content.addView(label("当前关联计划：$linked", 13f, 0xff2563eb.toInt(), true).apply { setPadding(dp(4), dp(12), dp(4), 0) })
        return scrollPage(content)
    }
    private fun makeCollectionPage(): View {
        ensureFishSlotMap()
        val content = pageContent()
        val marketHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(6), dp(2), dp(8)) }
        marketHeader.addView(label("鱼市", 24f, 0xff111827.toInt(), true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        marketHeader.addView(button("‹ 返回", false) { closeMarket() }.apply { layoutParams = LinearLayout.LayoutParams(dp(88), dp(42)) })
        content.addView(marketHeader)
        val fishOffers = listOf(
            Triple("koi", "铜带蝴蝶鱼", 4), Triple("neon", "皇家宝石鱼", 1), Triple("mechanical", "狐面鱼", 5),
            Triple("angel", "皇帝神仙鱼", 3), Triple("gold", "红海蝶鱼", 3), Triple("betta", "火焰蓑鲉", 4),
            Triple("puffer", "刺鲀", 3), Triple("shark", "黑鳍礁鲨", 6), Triple("guppy", "蓝绿雀鲷", 2),
            Triple("eel", "海鳗", 5), Triple("jelly", "蓝月水母", 4), Triple("seahorse", "海马", 5),
            Triple("shrimp", "清洁虾", 2), Triple("clown", "小丑鱼", 4), Triple("tang", "蓝吊", 5)
        )
        content.addView(section("鱼缸管理", "鱼群 · 鱼只 · 整体设置"))
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(12)) }
        val panel = android.widget.ViewFlipper(this).apply { setInAnimation(this@MainActivity, android.R.anim.fade_in); setOutAnimation(this@MainActivity, android.R.anim.fade_out) }
        val tabButtons = mutableListOf<TextView>()
        fun selectTab(index: Int) {
            panel.displayedChild = index
            tabButtons.forEachIndexed { i, v -> v.isSelected = i == index; v.setTextColor(if (i == index) 0xffffffff.toInt() else 0xff364152.toInt()); v.background = rounded(if (i == index) 0xff2563eb.toInt() else 0xffe8edf4.toInt(), 24) }
        }
        listOf("鱼群", "鱼只", "整体").forEachIndexed { index, title ->
            val tab = label(title, 14f, 0xff364152.toInt(), true).apply { gravity = Gravity.CENTER; minHeight = dp(44); setOnClickListener { selectTab(index) } }
            tabButtons.add(tab); tabs.addView(tab, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (index > 0) leftMargin = dp(8) })
        }
        content.addView(tabs)
        val groupPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fishPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val overallPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(groupPage); panel.addView(fishPage); panel.addView(overallPage); content.addView(panel)
        val wallet = card(0xffffffff.toInt(), 16)
        wallet.addView(label("鱼币余额", 15f, 0xff475569.toInt(), true))
        balanceText = label("", 25f, 0xff1d4ed8.toInt(), true).apply { setPadding(0, dp(6), 0, dp(6)) }
        wallet.addView(balanceText)
        wallet.addView(label("鱼市由手机独立管理，绑定后会同步鱼缸鱼群。", 13f, 0xff6b7280.toInt()))
        groupPage.addView(wallet)
        groupPage.addView(section("鱼类市场", "多种热带鱼与水母，可兑换后放入鱼缸"))
        val fishCard = card(0xffffffff.toInt(), 16)
        fishOffers.forEachIndexed { i, offer ->
            val entry = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            val fishName = label("${offer.second}  ·  ${focusPrefs.getInt("fish_${offer.first}", 0)} 条", 15f, 0xff111827.toInt(), true)
            fishCountLabels.getOrPut(offer.first) { mutableListOf() }.add(fishName)
            val preview = FishMarkView(this, i, offer.first)
            fishPreviewViews[offer.first] = preview
            entry.addView(preview, LinearLayout.LayoutParams(dp(52), dp(52)))
            entry.addView(fishName, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(8) })
            entry.addView(button("${offer.third} 币兑换", true) { purchaseFish(offer.first, offer.second, offer.third) }.apply { layoutParams = LinearLayout.LayoutParams(dp(120), dp(48)) })
            fishCard.addView(entry)
            val placementRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(60), 0, 0, dp(8)) }
            placementRow.addView(label("鱼缸展示", 12f, 0xff6b7280.toInt()), LinearLayout.LayoutParams(0, dp(40), 1f))
            val placed = button(if (focusPrefs.getBoolean("placed_${offer.first}", false)) "移出鱼缸" else "放入鱼缸", false) { toggleFishPlacement(offer.first, offer.second) }
                .apply { layoutParams = LinearLayout.LayoutParams(dp(108), dp(40)) }
            placementButtons[offer.first] = placed
            placementRow.addView(placed)
            fishCard.addView(placementRow)
            if (i != fishOffers.lastIndex) fishCard.addView(View(this).apply { setBackgroundColor(0xfff1f3f5.toInt()) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        }
        groupPage.addView(fishCard)

        groupPage.addView(section("海草与伙伴", "像素生物也可以单独放入或收回鱼缸"))
        val decorCard = card(0xffffffff.toInt(), 16)
        addDecorOffer(decorCard, "seaweed", "像素海草", 2, R.drawable.env_03)
        addDecorOffer(decorCard, "turtle", "绿海龟", 3, R.drawable.env_01)
        addDecorOffer(decorCard, "crab", "礁石螃蟹", 3, R.drawable.env_00)
        groupPage.addView(decorCard)

        groupPage.addView(section("鱼饵与成长", "选择鱼种和鱼饵，喂养升级后可出售"))
        val growCard = card(0xffffffff.toInt(), 16)
        val baitText = label("", 14f, 0xff111827.toInt(), true)
        val baitTypes = listOf(Triple("basic", "普通饵 · 1币", 1), Triple("color", "彩虹饵 · 2币", 2), Triple("protein", "高蛋白饵 · 3币", 3))
        val targetSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, fishOffers.map { it.second }) }
        val baitSpinner = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, baitTypes.map { it.second }) }
        val choiceRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        choiceRow.addView(targetSpinner, LinearLayout.LayoutParams(0, dp(48), 1f))
        choiceRow.addView(baitSpinner, LinearLayout.LayoutParams(0, dp(48), 1f))
        growCard.addView(choiceRow)
        fun refreshGrowText() {
            val fish = fishOffers[targetSpinner.selectedItemPosition.coerceIn(0, fishOffers.lastIndex)]
            baitText.text = "鱼饵：普 ${focusPrefs.getInt("bait_basic", 0)} · 彩 ${focusPrefs.getInt("bait_color", 0)} · 高蛋白 ${focusPrefs.getInt("bait_protein", 0)}\n${fish.second} 成长 Lv.${focusPrefs.getInt("growth_${fish.first}", 0)}"
        }
        refreshGrowText(); growCard.addView(baitText.apply { setPadding(0, 0, 0, dp(8)) })
        targetSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = refreshGrowText()
        }
        val buyFeedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buyFeedRow.addView(button("购买所选鱼饵", true) {
            val bait = baitTypes[baitSpinner.selectedItemPosition.coerceIn(0, baitTypes.lastIndex)]
            purchaseBait(bait.first, bait.third); refreshGrowText()
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        buyFeedRow.addView(View(this), LinearLayout.LayoutParams(dp(8), dp(8)))
        buyFeedRow.addView(button("投喂成长", false) {
            val fish = fishOffers[targetSpinner.selectedItemPosition.coerceIn(0, fishOffers.lastIndex)]
            val bait = baitTypes[baitSpinner.selectedItemPosition.coerceIn(0, baitTypes.lastIndex)]
            growFish(fish.first, fish.second, bait.first, bait.third); refreshGrowText()
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        growCard.addView(buyFeedRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        growCard.addView(button("出售所选鱼", false) {
            val fish = fishOffers[targetSpinner.selectedItemPosition.coerceIn(0, fishOffers.lastIndex)]
            sellFish(fish.first, fish.second); refreshGrowText()
        })
        groupPage.addView(growCard)

        fishPage.addView(section("鱼只管理", "手机保存每种鱼的数量、成长与收藏"))
        val inventory = card(0xffffffff.toInt(), 16)
        inventory.addView(label("鱼缸展示海水热带鱼与水母；购买后同步物种，场景保持轻量流畅。", 13f, 0xff64748b.toInt()).apply { setPadding(0, 0, 0, dp(8)) })
        fishOffers.forEachIndexed { i, offer ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(5), 0, dp(5)) }
            row.addView(FishMarkView(this, i, offer.first), LinearLayout.LayoutParams(dp(48), dp(42)))
            row.addView(label(offer.second, 14f, 0xff1f2937.toInt(), true), LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(8) })
            val count = label("${focusPrefs.getInt("fish_${offer.first}", 0)} 条  ·  Lv.${focusPrefs.getInt("growth_${offer.first}", 0)}", 13f, 0xff475569.toInt())
            fishCountLabels.getOrPut(offer.first) { mutableListOf() }.add(count)
            row.addView(count)
            inventory.addView(row)
        }
        inventory.addView(button("同步鱼种到鱼缸", true) {
            if (gatt == null || commandChar == null) toast("请先连接鱼缸") else { syncSpeciesToDevice(); toast("鱼种列表已发送") }
        })
        fishPage.addView(inventory)

        overallPage.addView(section("鱼缸互动", "轻触后，鱼群会做出回应"))
        val actions = card(0xffffffff.toInt(), 16)
        row(actions, button("投喂", true) { send(9); toast("已投喂") }, button("敲敲玻璃", false) { send(10); toast("鱼群散开了") })
        row(actions, button("情侣同游", false) { send(18); toast("双鱼心动互动已开始") }, button("好友来访", false) { send(19); toast("鱼群欢迎好友来访") })
        overallPage.addView(actions)

        overallPage.addView(section("鱼缸与时间", "Wi‑Fi 仅用于鱼缸自动校时"))
        val wifi = card(0xffffffff.toInt(), 16)
        wifi.addView(label("Wi‑Fi 自动校时", 16f, 0xff111827.toInt(), true))
        val ssid = EditText(this).apply { hint = "Wi‑Fi 名称（SSID）"; maxLines = 1; textSize = 14f; setPadding(dp(16), 0, dp(16), 0); background = rounded(0xfff3f4f6.toInt(), 8) }
        wifi.addView(ssid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(16); bottomMargin = dp(8) })
        val password = EditText(this).apply { hint = "Wi‑Fi 密码"; maxLines = 1; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; textSize = 14f; setPadding(dp(16), 0, dp(16), 0); background = rounded(0xfff3f4f6.toInt(), 8) }
        wifi.addView(password, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) })
        wifiStateText = label("等待配置", 12f, 0xff6b7280.toInt()).apply { setPadding(0, 0, 0, dp(8)) }
        wifi.addView(wifiStateText)
        wifi.addView(button("保存并连接 Wi‑Fi", true) { sendWifiConfig(ssid.text.toString().trim(), password.text.toString()) })
        val clockSwitch = Switch(this).apply {
            text = "在鱼缸显示时间"; isChecked = focusPrefs.getBoolean("clock_visible", true); setTextColor(0xff111827.toInt())
            setPadding(0, dp(8), 0, 0)
            setOnCheckedChangeListener { _, enabled -> focusPrefs.edit().putBoolean("clock_visible", enabled).apply(); send(15, byteArrayOf(if (enabled) 1 else 0)) }
        }
        wifi.addView(clockSwitch)
        overallPage.addView(wifi)
        selectTab(0)
        return scrollPage(content)
    }

    private lateinit var statsSummary: TextView
    private fun makeStatsPage(): View {
        val content = pageContent()
        content.addView(section("统计", "专注趋势 · 日 / 周 / 月"))
        val summary = card(0xffffffff.toInt(), 16)
        statsSummary = label("", 15f, 0xff111827.toInt())
        summary.addView(statsSummary)
        content.addView(summary)
        val chartCard = card(0xffffffff.toInt(), 16)
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chartScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false }
        val chart = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(0, dp(8), 0, dp(8)) }
        var selectedRange = 1
        fun renderChart() {
            chart.removeAllViews()
            val count = when (selectedRange) { 0 -> 24; 1 -> 7; else -> 30 }
            val values = mutableListOf<Int>()
            val labels = mutableListOf<String>()
            val now = java.util.Calendar.getInstance()
            val todayKey = "%04d%02d%02d".format(now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH) + 1, now.get(java.util.Calendar.DAY_OF_MONTH))
            if (selectedRange == 0) {
                for (hour in 0..23) { values += focusPrefs.getInt("hour_${todayKey}_%02d".format(hour), 0); labels += if (hour % 6 == 0) "%02d".format(hour) else "" }
            } else {
                for (offset in count - 1 downTo 0) {
                    val day = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -offset) }
                    val key = "%04d%02d%02d".format(day.get(java.util.Calendar.YEAR), day.get(java.util.Calendar.MONTH) + 1, day.get(java.util.Calendar.DAY_OF_MONTH))
                    values += focusPrefs.getInt("day_$key", 0)
                    labels += if (selectedRange == 1) listOf("日", "一", "二", "三", "四", "五", "六")[day.get(java.util.Calendar.DAY_OF_WEEK) - 1] else if (offset % 5 == 0 || offset == 0) "%02d".format(day.get(java.util.Calendar.DAY_OF_MONTH)) else ""
                }
            }
            val max = (values.maxOrNull() ?: 0).coerceAtLeast(25)
            values.forEachIndexed { i, value ->
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL }
                val columnWidth = if (selectedRange == 0) 20 else if (selectedRange == 1) 36 else 20
                if (selectedRange != 2) col.addView(label(if (value == 0) "" else "$value", 9f, 0xff6b7280.toInt()).apply { gravity = Gravity.CENTER })
                val bar = View(this).apply { background = rounded(if (i == values.lastIndex) 0xff3b82f6.toInt() else 0xffbfdbfe.toInt(), 6) }
                col.addView(bar, LinearLayout.LayoutParams(dp(if (selectedRange == 2) 8 else 16), dp((value * 80 / max).coerceAtLeast(5))).apply { topMargin = dp(5); bottomMargin = dp(5) })
                col.addView(label(labels[i], 9f, 0xff6b7280.toInt()).apply { gravity = Gravity.CENTER })
                chart.addView(col, LinearLayout.LayoutParams(dp(columnWidth), ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        val modeButtons = mutableListOf<Button>()
        listOf("日", "周", "月").forEachIndexed { i, text ->
            val modeButton = button(text, i == selectedRange) {
                selectedRange = i; renderChart()
                modeButtons.forEachIndexed { j, child -> child.background = rounded(if (i == j) 0xff3b82f6.toInt() else 0xffeef0f2.toInt(), 24); child.setTextColor(if (i == j) Color.WHITE else 0xff3c4148.toInt()) }
            }
            modeButtons.add(modeButton)
            modes.addView(modeButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        chartCard.addView(modes)
        chartScroll.addView(chart)
        chartCard.addView(chartScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)).apply { topMargin = dp(8) })
        content.addView(chartCard)
        refreshStatsChart = { renderChart() }
        renderChart()
        updateStatsSummary()
        return scrollPage(content)
    }
    private fun updateStatsSummary() {
        if (!::statsSummary.isInitialized) return
        statsSummary.text = "已完成 ${focusPrefs.getInt("sessions", 0)} 轮\n专注 ${focusPrefs.getInt("total_minutes", 0)} 分钟\n待同步鱼币 ${focusPrefs.getInt("pending_coins", 0)}"
    }

    private fun showTab(index: Int, animate: Boolean = true) {
        if (!::pageHost.isInitialized || pages.isEmpty()) return
        marketOpen = false
        val previousTab = selectedTab
        selectedTab = index.coerceIn(0, pages.lastIndex)
        if (selectedTab == 2) { updateStatsSummary(); refreshStatsChart?.invoke() }
        pageHost.removeAllViews()
        val page = pages[selectedTab]
        pageHost.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (animate) {
            val direction = if (selectedTab >= previousTab) 1f else -1f
            page.alpha = 0f; page.translationX = direction * dp(20).toFloat()
            page.animate().alpha(1f).translationX(0f).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
        }
        tabButtons.forEachIndexed { i, tab ->
            tab.setTextColor(if (i == selectedTab) 0xff1d4ed8.toInt() else 0xff475569.toInt())
            tab.setTypeface(tab.typeface, if (i == selectedTab) Typeface.BOLD else Typeface.NORMAL)
        }
        positionNavIndicator(animate)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply { this.text=text; textSize=size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD) }
    private fun card(color: Int, radius: Int) = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16)); background=rounded(color, 16); elevation=dp(1).toFloat(); layoutParams=LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin=dp(16) } }
    private fun section(title: String, subtitle: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(16), 0, dp(8))
        addView(label(title, 20f, 0xff111827.toInt(), true))
        addView(label(subtitle, 13f, 0xff6b7280.toInt()).apply { setPadding(0, dp(4), 0, 0) })
    }
    private fun sceneTile(icon: String, title: String, subtitle: String, tint: Int, action: () -> Unit): View {
        val tile = card(0xffffffff.toInt(), 18)
        val top = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
        val badge = TextView(this).apply { text=icon; textSize=23f; gravity=Gravity.CENTER; setBackground(rounded(tint, 12)); layoutParams=LinearLayout.LayoutParams(dp(42), dp(42)) }
        top.addView(badge)
        top.addView(label("↗", 16f, 0xffa2a5aa.toInt()).apply { gravity=Gravity.RIGHT; layoutParams=LinearLayout.LayoutParams(0, -2, 1f) })
        tile.addView(top)
        tile.addView(label(title, 15f, 0xff25282d.toInt(), true).apply { setPadding(0, dp(13), 0, dp(3)) })
        tile.addView(label(subtitle, 12f, 0xff858990.toInt()))
        if (title == "粒子爱心") {
            ObjectAnimator.ofPropertyValuesHolder(badge,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.13f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.13f)
            ).apply { duration = 760; repeatMode = ObjectAnimator.REVERSE; repeatCount = ObjectAnimator.INFINITE; start() }
        }
        tile.isClickable=true; tile.isFocusable=true; tile.setOnClickListener { action() }
        return tile
    }
    private fun menuCard(icon: String, title: String, subtitle: String, tint: Int, action: () -> Unit): View {
        val outer = card(0xffffffff.toInt(), 17)
        val row = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
        val badge = TextView(this).apply { text=icon; textSize=22f; gravity=Gravity.CENTER; setBackground(rounded(tint, 14)); layoutParams=LinearLayout.LayoutParams(dp(50), dp(50)) }
        row.addView(badge)
        val copy = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(13), 0, 0, 0); layoutParams=LinearLayout.LayoutParams(0, -2, 1f) }
        copy.addView(label(title, 16f, 0xff202329.toInt(), true))
        copy.addView(label(subtitle, 12f, 0xff858990.toInt()).apply { setPadding(0, dp(4), 0, 0) })
        row.addView(copy)
        row.addView(label("›", 27f, 0xffa2a5aa.toInt()))
        outer.addView(row); outer.isClickable=true; outer.isFocusable=true; outer.setOnClickListener { action() }
        return outer
    }
    private fun row(parent: LinearLayout, a: Button, b: Button) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        r.addView(a, LinearLayout.LayoutParams(0, dp(48), 1f))
        r.addView(View(this), LinearLayout.LayoutParams(dp(8), dp(8)))
        r.addView(b, LinearLayout.LayoutParams(0, dp(48), 1f))
        parent.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
    }

    private inner class FishMarkView(context: android.content.Context, private val species: Int = 0, private val fishId: String? = null) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sprite: android.graphics.Bitmap = android.graphics.BitmapFactory.decodeResource(resources, when (species % 15) {
            0 -> R.drawable.fish_00; 1 -> R.drawable.fish_01; 2 -> R.drawable.fish_02; 3 -> R.drawable.fish_03; 4 -> R.drawable.fish_04
            5 -> R.drawable.fish_05; 6 -> R.drawable.fish_06; 7 -> R.drawable.fish_07; 8 -> R.drawable.fish_08; 9 -> R.drawable.fish_09
            10 -> R.drawable.fish_10; 11 -> R.drawable.fish_11; 12 -> R.drawable.fish_12; 13 -> R.drawable.fish_13; else -> R.drawable.fish_14
        })
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val s = minOf(width, height).toFloat()
            val cx = width / 2f; val cy = height / 2f
            p.style = Paint.Style.FILL; p.color = 0xffeaf4ff.toInt()
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), s * .27f, s * .27f, p)
            val growth = fishId?.let { focusPrefs.getInt("growth_$it", 0) } ?: 0
            val scale = 1f + growth.coerceIn(0, 3) * .07f
            canvas.save(); canvas.scale(scale, scale, cx, cy)
            val inset = s * .025f
            canvas.drawBitmap(sprite, null, android.graphics.RectF(inset, inset, width - inset, height - inset), p)
            canvas.restore()
        }
    }    private fun button(text: String, primary: Boolean, action: () -> Unit) = Button(this).apply {
        this.text=text; textSize=13f; isAllCaps=false; setTypeface(typeface, Typeface.BOLD); gravity=Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else 0xff3c4148.toInt())
        background=rounded(if (primary) 0xff3b82f6.toInt() else 0xffeef0f2.toInt(), 24)
        stateListAnimator=null; minHeight=0; minimumHeight=0; setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { action() }
        layoutParams=LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin=dp(8) }
    }

    private fun requiredPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun hasPermissions() = requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && hasPermissions()) refreshBluetoothState()
        else if (::statusText.isInitialized) statusText.text = "允许蓝牙权限后才能连接"
    }

    @SuppressLint("MissingPermission")
    private fun refreshBluetoothState() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        scanner = if (adapter?.isEnabled == true && hasPermissions()) adapter.bluetoothLeScanner else null
        when {
            !hasPermissions() -> { statusText.text = "需要蓝牙权限"; scanButton.text = "授权蓝牙" }
            adapter == null -> { statusText.text = "此手机不支持蓝牙"; scanButton.text = "不可用"; scanButton.isEnabled = false }
            !adapter.isEnabled -> { statusText.text = "手机蓝牙已关闭"; scanButton.text = "开启蓝牙"; scanButton.isEnabled = true }
            gatt != null -> { statusText.text = "鱼缸连接中"; scanButton.text = "已连接"; scanButton.isEnabled = true }
            else -> { statusText.text = "蓝牙已开启 · 等待鱼缸"; scanButton.text = "连接鱼缸"; scanButton.isEnabled = true }
        }
    }

    private fun openMarket() {
        if (!::pageHost.isInitialized || !::marketPage.isInitialized || marketOpen) return
        marketOpen = true
        pageHost.removeAllViews()
        marketPage.alpha = 0.92f
        marketPage.translationX = pageHost.width.toFloat().coerceAtLeast(dp(48).toFloat())
        pageHost.addView(marketPage)
        marketPage.animate().translationX(0f).alpha(1f).setDuration(300).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun closeMarket() {
        if (!marketOpen) return
        marketPage.animate().translationX(pageHost.width.toFloat()).alpha(.92f).setDuration(220)
            .setInterpolator(DecelerateInterpolator()).withEndAction { showTab(selectedTab, false) }.start()
    }

    @SuppressLint("MissingPermission")
    private fun initScanner() = refreshBluetoothState()

    @SuppressLint("MissingPermission")
    private fun beginScan() {
        if (!hasPermissions()) { requestPermissions(requiredPermissions(), 7); return }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) { refreshBluetoothState(); return }
        if (!adapter.isEnabled) {
            statusText.text = "请在系统弹窗中开启蓝牙"
            runCatching { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), requestBluetoothEnable) }
                .onFailure { statusText.text = "请从快捷设置开启蓝牙后重试" }
            return
        }
        scanner = adapter.bluetoothLeScanner
        val s = scanner
        if (s == null) { statusText.text = "蓝牙扫描不可用，请重开蓝牙"; scanButton.text = "重试连接"; return }
        if (scanning) return
        statusText.text = "正在附近查找鱼缸…"
        scanButton.text = "正在查找"
        scanButton.isEnabled = false
        scanning = true
        try {
            s.startScan(scanCallback)
            statusText.postDelayed({
                if (scanning) {
                    stopScan()
                    if (gatt == null) { statusText.text = "没找到鱼缸 · 确认供电后重试"; scanButton.text = "重试连接" }
                }
            }, 12000)
        } catch (_: SecurityException) {
            scanning = false; statusText.text = "蓝牙权限失效，请重新授权"; scanButton.text = "授权蓝牙"; scanButton.isEnabled = true
        } catch (_: RuntimeException) {
            scanning = false; statusText.text = "系统蓝牙暂不可用，请稍后重试"; scanButton.text = "重试连接"; scanButton.isEnabled = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan(){if(scanning){runCatching { scanner?.stopScan(scanCallback) };scanning=false;runOnUiThread{scanButton.isEnabled=true; if (gatt == null) scanButton.text="重试连接"}}}
    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice){gatt?.close();gatt=if(Build.VERSION.SDK_INT>=23)device.connectGatt(this,false,gattCallback,2)else device.connectGatt(this,false,gattCallback)}
    @SuppressLint("MissingPermission")
    private fun readStatus(g:BluetoothGatt,ch:BluetoothGattCharacteristic){if(Build.VERSION.SDK_INT>=33)g.readCharacteristic(ch)else g.readCharacteristic(ch)}
    private fun selectFocusDurations(work: Int, rest: Int, announce: Boolean = false) {
        if (focusRunning) { toast("请先暂停或结束当前专注"); return }
        if (work !in 1..120 || rest !in 1..60) { toast("工作 1–120 分钟，休息 1–60 分钟"); return }
        selectedFocusMinutes = work; selectedBreakMinutes = rest; isBreakPhase = false
        focusRemainingMs = work * 60_000L
        focusPrefs.edit().putInt("duration_work", work).putInt("duration_break", rest).putBoolean("break_phase", false).putLong("remaining_ms", focusRemainingMs).apply()
        updateFocusDisplay(); if (announce) toast("已选择 $work / $rest 分钟")
    }
    private fun refreshDurationPresets() {
        if (!::focusPresetRow.isInitialized) return
        focusPresetRow.removeAllViews()
        val presets = (focusPrefs.getStringSet("duration_presets", emptySet()) ?: emptySet()).toList().sorted()
        if (presets.isNotEmpty()) {
            val scroller = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            presets.forEachIndexed { i, value ->
                val parts = value.split("/"); val work = parts.getOrNull(0)?.toIntOrNull(); val rest = parts.getOrNull(1)?.toIntOrNull()
                if (work != null && rest != null) line.addView(button("$work / $rest", selectedFocusMinutes == work && selectedBreakMinutes == rest) { selectFocusDurations(work, rest, true) }.apply { layoutParams = LinearLayout.LayoutParams(dp(92), dp(40)).apply { if (i > 0) leftMargin = dp(6) } })
            }
            scroller.addView(line); focusPresetRow.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        }
    }
    private fun showDurationDialog() {
        val workInput = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(selectedFocusMinutes.toString()); hint = "工作分钟（1–120）" }
        val restInput = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(selectedBreakMinutes.toString()); hint = "休息分钟（1–60）" }
        val savePreset = CheckBox(this).apply { text = "保存为可复用时长"; isChecked = true; setTextColor(0xff334155.toInt()) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0); addView(workInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))); addView(restInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))); addView(savePreset) }
        AlertDialog.Builder(this).setTitle("自定义番茄周期").setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val work = workInput.text.toString().toIntOrNull(); val rest = restInput.text.toString().toIntOrNull()
                if (work == null || rest == null || work !in 1..120 || rest !in 1..60) toast("工作 1–120 分钟，休息 1–60 分钟") else {
                    selectFocusDurations(work, rest)
                    if (savePreset.isChecked) { val presets = (focusPrefs.getStringSet("duration_presets", emptySet()) ?: emptySet()).toMutableSet(); presets.add("$work/$rest"); focusPrefs.edit().putStringSet("duration_presets", presets).apply() }
                    refreshDurationPresets(); toast("已保存并选择 $work / $rest 分钟")
                }
            }.show()
    }
    private fun persistFocusTimer() {
        focusPrefs.edit().putInt("duration_min", selectedFocusMinutes).putInt("duration_work", selectedFocusMinutes).putInt("duration_break", selectedBreakMinutes).putBoolean("break_phase", isBreakPhase).putLong("remaining_ms", focusRemainingMs)
            .putLong("end_at_ms", focusEndAtMs).putBoolean("running", focusRunning).apply()
    }
    private fun restoreFocusTimer() {
        selectedFocusMinutes = focusPrefs.getInt("duration_min", 25).coerceIn(1, 120)
        selectedFocusMinutes = focusPrefs.getInt("duration_work", selectedFocusMinutes).coerceIn(1, 120)
        selectedBreakMinutes = focusPrefs.getInt("duration_break", 5).coerceIn(1, 60)
        isBreakPhase = focusPrefs.getBoolean("break_phase", false)
        focusRemainingMs = focusPrefs.getLong("remaining_ms", selectedFocusMinutes * 60_000L)
        focusEndAtMs = focusPrefs.getLong("end_at_ms", 0L)
        focusRunning = focusPrefs.getBoolean("running", false)
        if (focusRunning) refreshFocusTimer() else updateFocusDisplay()
        updateBalanceFromPrefs()
    }
    private fun startFocusTimer() {
        if (focusRunning) return
        if (focusRemainingMs <= 0L) focusRemainingMs = (if (isBreakPhase) selectedBreakMinutes else selectedFocusMinutes) * 60_000L
        focusEndAtMs = System.currentTimeMillis() + focusRemainingMs
        focusRunning = true
        persistFocusTimer()
        refreshFocusTimer()
    }
    private fun toggleFocusTimer() {
        if (focusRunning) {
            focusRemainingMs = (focusEndAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            focusRunning = false; focusEndAtMs = 0L
            persistFocusTimer(); updateFocusDisplay()
        } else startFocusTimer()
    }
    private fun resetFocusTimer() {
        focusRunning = false; focusEndAtMs = 0L; isBreakPhase = false; focusRemainingMs = selectedFocusMinutes * 60_000L
        persistFocusTimer(); updateFocusDisplay()
    }
    private fun refreshFocusTimer() {
        focusHandler.removeCallbacksAndMessages(null)
        if (focusRunning) {
            focusRemainingMs = (focusEndAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            if (focusRemainingMs == 0L) { completeFocusSession(); return }
            updateFocusDisplay()
            focusHandler.postDelayed({ refreshFocusTimer() }, 250L)
        } else updateFocusDisplay()
    }
    private fun updateFocusDisplay() {
        if (!::focusTimerText.isInitialized) return
        val seconds = (focusRemainingMs + 999L) / 1000L
        focusTimerText.text = "%02d:%02d".format(seconds / 60, seconds % 60)
        val phaseTotal = (if (isBreakPhase) selectedBreakMinutes else selectedFocusMinutes) * 60_000L
        focusStateText.text = if (isBreakPhase) { if (focusRunning) "休息中 · $selectedBreakMinutes 分钟" else if (focusRemainingMs < phaseTotal) "休息已暂停" else "休息阶段" } else { if (focusRunning) "工作中 · $selectedFocusMinutes 分钟" else if (focusRemainingMs < phaseTotal) "已暂停" else "工作 $selectedFocusMinutes 分 · 休息 $selectedBreakMinutes 分" }
    }
    private fun completeFocusSession() {
        focusRunning = false; focusEndAtMs = 0L
        if (isBreakPhase) {
            isBreakPhase = false; focusRemainingMs = selectedFocusMinutes * 60_000L; persistFocusTimer(); updateFocusDisplay(); toast("休息完成，下一轮准备好了"); return
        }
        val coins = (selectedFocusMinutes + 4) / 5
        val oldPending = focusPrefs.getInt("pending_coins", 0)
        val sessions = focusPrefs.getInt("sessions", 0) + 1
        val totalMinutes = focusPrefs.getInt("total_minutes", 0) + selectedFocusMinutes
        focusPrefs.edit().putInt("pending_coins", oldPending + coins).putInt("sessions", sessions)
            .putInt("fish_coins", focusPrefs.getInt("fish_coins", 0) + coins)
            .putInt("total_minutes", totalMinutes).putLong("last_session_at", System.currentTimeMillis()).apply()
        val cal = java.util.Calendar.getInstance(); val dayKey = "day_%04d%02d%02d".format(cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH)+1, cal.get(java.util.Calendar.DAY_OF_MONTH))
        focusPrefs.edit().putInt(dayKey, focusPrefs.getInt(dayKey, 0) + selectedFocusMinutes).apply()
        val hourKey = "hour_${dayKey}_%02d".format(cal.get(java.util.Calendar.HOUR_OF_DAY))
        focusPrefs.edit().putInt(hourKey, focusPrefs.getInt(hourKey, 0) + selectedFocusMinutes).apply()
        isBreakPhase = true; focusRemainingMs = selectedBreakMinutes * 60_000L
        persistFocusTimer(); updateFocusDisplay(); updateBalanceFromPrefs(); updateStatsSummary(); refreshStatsChart?.invoke()
        toast("专注完成！获得 $coins 枚鱼币")
        walletDirty = true
        syncLocalWallet()
    }
    private fun updateBalanceFromPrefs() {
        if (::statsSummary.isInitialized) updateStatsSummary()
        if (::balanceText.isInitialized) {
            balanceText.text = "${focusPrefs.getInt("fish_coins", 0)} 鱼币  ·  ${focusPrefs.getInt("fish_count_local", 1)} 条鱼"
        }
        val names = mapOf("koi" to "铜带蝴蝶鱼", "neon" to "皇家宝石鱼", "mechanical" to "狐面鱼", "angel" to "皇帝神仙鱼", "gold" to "红海蝶鱼", "betta" to "火焰蓑鲉", "puffer" to "刺鲀", "shark" to "黑鳍礁鲨", "guppy" to "蓝绿雀鲷", "eel" to "海鳗", "jelly" to "蓝月水母", "seahorse" to "海马", "shrimp" to "清洁虾", "clown" to "小丑鱼", "tang" to "蓝吊")
        names.forEach { (id, name) -> fishCountLabels[id]?.forEach { it.text = "$name  ·  ${focusPrefs.getInt("fish_$id", 0)} 条 · Lv.${focusPrefs.getInt("growth_$id", 0)}" } }
        placementButtons.forEach { (id, view) ->
            val placed = focusPrefs.getBoolean("placed_$id", false)
            view.text = if (placed) "移出鱼缸" else "放入鱼缸"
            view.setTextColor(if (placed) 0xff1d4ed8.toInt() else 0xff334155.toInt())
            view.background = rounded(if (placed) 0xffdbeafe.toInt() else 0xffeef2f7.toInt(), 22)
        }
        bioPlacementButtons.forEach { (id, view) ->
            val placed = if (id == "seaweed") focusPrefs.getInt("seaweed_placed", 4) else if (id == "turtle") focusPrefs.getBoolean("placed_bio_turtle", true) else focusPrefs.getBoolean("placed_bio_crab", true)
            view.text = when (id) { "seaweed" -> if ((placed as Int) > 0) "收回海草 $placed/4" else "放入海草"; else -> if (placed as Boolean) "移出鱼缸" else "放入鱼缸" }
            view.setTextColor(if ((id == "seaweed" && placed as Int > 0) || (id != "seaweed" && placed as Boolean)) 0xff1d4ed8.toInt() else 0xff334155.toInt())
            view.background = rounded(if (view.text.toString().startsWith("收回") || view.text.toString().startsWith("移出")) 0xffdbeafe.toInt() else 0xffeef2f7.toInt(), 22)
        }
        fishPreviewViews.values.forEach { it.invalidate() }
    }
    private fun initializeLocalWallet(deviceCoins: Int, deviceFish: Int) {
        if (!focusPrefs.getBoolean("wallet_initialized", false)) {
            val savedCoins = focusPrefs.getInt("fish_coins", -1)
            val coins = if (savedCoins >= 0) maxOf(savedCoins, deviceCoins) else deviceCoins + focusPrefs.getInt("pending_coins", 0)
            val fish = maxOf(focusPrefs.getInt("fish_count_local", 1), deviceFish)
            val knownFish = listOf("koi", "neon", "mechanical", "angel", "gold", "betta", "puffer", "shark", "guppy", "eel", "jelly", "seahorse", "shrimp", "clown", "tang").sumOf { focusPrefs.getInt("fish_$it", 0) }
            val neonFish = focusPrefs.getInt("fish_neon", 0) + (fish - knownFish).coerceAtLeast(0)
            val editor = focusPrefs.edit().putInt("fish_coins", coins).putInt("fish_count_local", fish)
                .putInt("fish_neon", neonFish).putBoolean("wallet_initialized", true)
            editor.apply()
            walletDirty = true
        }
        updateBalanceFromPrefs()
    }
    private fun purchaseFish(id: String, name: String, price: Int) {
        val coins = focusPrefs.getInt("fish_coins", 0)
        if (!BuildConfig.DEBUG && coins < price) { toast("鱼币不够，完成专注可以获得鱼币"); return }
        focusPrefs.edit().putInt("fish_coins", if (BuildConfig.DEBUG) coins else coins - price)
            .putInt("fish_count_local", focusPrefs.getInt("fish_count_local", 1) + 1)
            .putInt("fish_$id", focusPrefs.getInt("fish_$id", 0) + 1).apply()
        updateBalanceFromPrefs(); walletDirty = true; syncLocalWallet(); syncSpeciesToDevice()
        toast("已兑换$name")
    }
    private fun purchaseBait(kind: String, price: Int) {
        val coins = focusPrefs.getInt("fish_coins", 0)
        if (!BuildConfig.DEBUG && coins < price) { toast("鱼币不够，完成专注可以获得鱼币"); return }
        focusPrefs.edit().putInt("fish_coins", if (BuildConfig.DEBUG) coins else coins - price).putInt("bait_$kind", focusPrefs.getInt("bait_$kind", 0) + 1).apply()
        updateBalanceFromPrefs(); walletDirty = true; syncLocalWallet(); toast("鱼饵已放进库存")
    }

    private fun addDecorOffer(parent: LinearLayout, id: String, name: String, price: Int, icon: Int) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        row.addView(android.widget.ImageView(this).apply { setImageResource(icon); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(48), dp(44)))
        row.addView(label(name, 15f, 0xff111827.toInt(), true), LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(8) })
        row.addView(button("${price} 币兑换", true) { purchaseDecor(id, price) }.apply { layoutParams = LinearLayout.LayoutParams(dp(120), dp(44)) })
        parent.addView(row)
        val placement = button("", false) { toggleDecorPlacement(id, name) }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)) }
        bioPlacementButtons[id] = placement
        parent.addView(placement, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply { bottomMargin = dp(6) })
    }

    private fun purchaseDecor(id: String, price: Int) {
        val coins = focusPrefs.getInt("fish_coins", 0)
        if (!BuildConfig.DEBUG && coins < price) { toast("鱼币不够，完成番茄专注可以获得鱼币"); return }
        val key = "decor_$id"
        focusPrefs.edit().putInt("fish_coins", if (BuildConfig.DEBUG) coins else coins - price)
            .putInt(key, focusPrefs.getInt(key, 0) + 1).apply()
        updateBalanceFromPrefs(); walletDirty = true; syncLocalWallet(); toast("已兑换像素装饰")
    }

    private fun toggleFishPlacement(id: String, name: String) {
        ensureFishSlotMap()
        val ids = fishSpeciesIds()
        val species = ids.indexOf(id)
        if (species < 0) return
        val slot = (0..3).firstOrNull { focusPrefs.getInt("tank_slot_$it", -1) == species }
        val edit = focusPrefs.edit().putBoolean("placement_configured", true)
        if (slot != null) {
            edit.putInt("tank_slot_$slot", -1).putBoolean("placed_$id", false)
        } else {
            if (!BuildConfig.DEBUG && focusPrefs.getInt("fish_$id", 0) < 1) { toast("先兑换$name"); return }
            val freeSlot = (0..3).firstOrNull { focusPrefs.getInt("tank_slot_$it", -1) < 0 }
            if (freeSlot == null) { toast("C3 鱼缸最多放 4 条，先收回一条"); return }
            edit.putInt("tank_slot_$freeSlot", species).putBoolean("placed_$id", true)
        }
        edit.apply()
        updateBalanceFromPrefs(); syncSpeciesToDevice(); toast(if (slot != null) "已从鱼缸收回$name" else "$name 正在从水面落入鱼缸")
    }

    private fun toggleDecorPlacement(id: String, name: String) {
        if (id == "seaweed") {
            val placed = focusPrefs.getInt("seaweed_placed", 4)
            if (placed < 4 && !BuildConfig.DEBUG && focusPrefs.getInt("decor_seaweed", 0) < 1) { toast("先兑换像素海草"); return }
            focusPrefs.edit().putInt("seaweed_placed", if (placed > 0) placed - 1 else 1).apply()
            updateBalanceFromPrefs(); syncSpeciesToDevice(); toast(if (placed > 0) "收回一株海草" else "海草正在种入鱼缸")
        } else {
            val key = "placed_bio_$id"
            val placed = focusPrefs.getBoolean(key, true)
            if (!placed && !BuildConfig.DEBUG && focusPrefs.getInt("decor_$id", 0) < 1) { toast("先兑换$name"); return }
            focusPrefs.edit().putBoolean(key, !placed).apply()
            updateBalanceFromPrefs(); syncSpeciesToDevice(); toast(if (placed) "已收回$name" else "$name 已放入鱼缸")
        }
    }
    private fun growFish(fishId: String, fishName: String, baitKind: String, growth: Int) {
        val bait = focusPrefs.getInt("bait_$baitKind", 0)
        if (bait < 1) { toast("先兑换鱼饵"); return }
        ensureFishSlotMap()
        val species = fishSpeciesIds().indexOf(fishId)
        var placed = (0..3).any { focusPrefs.getInt("tank_slot_$it", -1) == species }
        var autoAdded = false
        if (!placed && BuildConfig.DEBUG) {
            val freeSlot = (0..3).firstOrNull { focusPrefs.getInt("tank_slot_$it", -1) < 0 }
            if (freeSlot == null) { toast("鱼缸已满，先收回一条鱼再放入要喂的鱼"); return }
            val edit = focusPrefs.edit().putInt("tank_slot_$freeSlot", species).putBoolean("placed_$fishId", true).putBoolean("placement_configured", true)
            if (focusPrefs.getInt("fish_$fishId", 0) < 1) {
                edit.putInt("fish_$fishId", 1).putInt("fish_count_local", focusPrefs.getInt("fish_count_local", 1) + 1)
            }
            edit.apply(); placed = true; autoAdded = true
            syncSpeciesToDevice(); walletDirty = true; syncLocalWallet()
        } else if (!placed) {
            if (focusPrefs.getInt("fish_$fishId", 0) < 1) toast("先在鱼市兑换一条$fishName") else toast("先把${fishName}放入鱼缸再投喂")
            return
        }
        val pointsKey = "growth_points_$fishId"
        val levelKey = "growth_$fishId"
        val points = focusPrefs.getInt(pointsKey, 0) + growth
        val gainedLevels = points / 5
        val level = focusPrefs.getInt(levelKey, 0) + gainedLevels
        focusPrefs.edit().putInt("bait_$baitKind", bait - 1).putInt(pointsKey, points % 5).putInt(levelKey, level).apply()
        updateBalanceFromPrefs()
        if (gatt != null && commandChar != null) send(9)
        val prefix = if (autoAdded) "已免费放入鱼缸并投喂：" else "已投喂："
        toast(prefix + if (level >= 3) "${fishName}已经长成大鱼，成长 Lv.$level" else "${fishName}成长 Lv.$level")
    }
    private fun sellFish(id: String, name: String) {
        if (focusPrefs.getInt("fish_count_local", 1) <= 1 || focusPrefs.getInt("fish_$id", 0) < 1) { toast("没有可出售的$name，且鱼缸至少留一条鱼"); return }
        val sizeLevel = focusPrefs.getInt("growth_$id", 0)
        val salePrice = 2 + sizeLevel * 2
        focusPrefs.edit().putInt("fish_$id", focusPrefs.getInt("fish_$id", 0) - 1)
            .putInt("fish_count_local", focusPrefs.getInt("fish_count_local", 1) - 1)
            .putInt("fish_coins", focusPrefs.getInt("fish_coins", 0) + salePrice).apply()
        updateBalanceFromPrefs(); walletDirty = true; syncLocalWallet(); syncSpeciesToDevice(); toast("已出售$name，获得 $salePrice 鱼币")
    }
    private fun syncSpeciesToDevice() {
        if (gatt == null || commandChar == null) return
        ensureFishSlotMap()
        val species = ByteArray(12) { 0xff.toByte() }
        for (slot in 0..3) {
            val index = focusPrefs.getInt("tank_slot_$slot", -1)
            if (index in 0..14) species[slot] = index.toByte()
        }
        species[10] = focusPrefs.getInt("seaweed_placed", 4).coerceIn(0, 4).toByte()
        species[11] = ((if (focusPrefs.getBoolean("placed_bio_turtle", true)) 1 else 0) or (if (focusPrefs.getBoolean("placed_bio_crab", true)) 2 else 0) or 4).toByte()
        send(20, species)
    }
    private fun fishSpeciesIds() = listOf("koi", "neon", "mechanical", "angel", "gold", "betta", "puffer", "shark", "guppy", "eel", "jelly", "seahorse", "shrimp", "clown", "tang")
    private fun ensureFishSlotMap() {
        if (focusPrefs.getBoolean("fish_slots_v1", false)) return
        val ids = fishSpeciesIds()
        val initial = if (!focusPrefs.getBoolean("placement_configured", false)) listOf(13, 14, 10, 3) else
            ids.mapIndexedNotNull { index, id -> if (focusPrefs.getBoolean("placed_$id", false)) index else null }.take(4)
        val edit = focusPrefs.edit()
        for (slot in 0..3) edit.putInt("tank_slot_$slot", initial.getOrNull(slot) ?: -1)
        ids.forEachIndexed { index, id -> edit.putBoolean("placed_$id", index in initial) }
        edit.putBoolean("fish_slots_v1", true).apply()
    }
    @SuppressLint("MissingPermission")
    private fun syncLocalWallet() {
        if (!walletDirty || walletSyncInFlight || gatt == null || commandChar == null || !focusPrefs.getBoolean("wallet_initialized", false)) return
        walletSyncCoins = focusPrefs.getInt("fish_coins", 0).coerceIn(0, 65535)
        walletSyncFish = focusPrefs.getInt("fish_count_local", 1).coerceIn(0, 65535)
        walletSyncPending = focusPrefs.getInt("pending_coins", 0)
        walletSyncInFlight = true; walletDirty = false
        val payload = byteArrayOf(walletSyncCoins.toByte(), (walletSyncCoins shr 8).toByte(), walletSyncFish.toByte(), (walletSyncFish shr 8).toByte())
        if (!send(17, payload)) { walletSyncInFlight = false; walletDirty = true }
    }
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun send(cmd:Int,payload:ByteArray=byteArrayOf()): Boolean {val g=gatt;val ch=commandChar;if(g==null||ch==null){toast("先连接鱼缸");return false};val bytes=byteArrayOf(cmd.toByte())+payload;return if(Build.VERSION.SDK_INT>=33)g.writeCharacteristic(ch,bytes,BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)==BluetoothGatt.GATT_SUCCESS else{ch.value=bytes;ch.writeType=BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;g.writeCharacteristic(ch)}}
    private fun syncPhoneTime() {
        val now = Calendar.getInstance()
        send(11, byteArrayOf(now.get(Calendar.HOUR_OF_DAY).toByte(), now.get(Calendar.MINUTE).toByte(), now.get(Calendar.SECOND).toByte()))
    }
    private fun sendWifiConfig(ssid: String, password: String) {
        val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
        val passBytes = password.toByteArray(Charsets.UTF_8)
        if (ssidBytes.isEmpty() || ssidBytes.size > 32 || passBytes.size > 64) {
            wifiStateText.text = "名称需 1–32 字节，密码最多 64 字节"
            return
        }
        if (gatt == null || commandChar == null) { toast("先连接鱼缸"); return }
        val packets = ArrayDeque<ByteArray>()
        fun chunks(cmd: Int, bytes: ByteArray) {
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(17, bytes.size - offset)
                val packet = ByteArray(3 + count)
                packet[0] = cmd.toByte(); packet[1] = offset.toByte(); packet[2] = bytes.size.toByte()
                bytes.copyInto(packet, 3, offset, offset + count)
                packets.add(packet)
                offset += count
            }
        }
        chunks(12, ssidBytes)
        if (passBytes.isEmpty()) packets.add(byteArrayOf(13, 0, 0)) else chunks(13, passBytes)
        packets.add(byteArrayOf(14))
        wifiWriteQueue = packets
        wifiStateText.text = "正在发送网络配置…"
        writeNextWifiPacket(gatt!!)
    }
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeNextWifiPacket(g: BluetoothGatt) {
        val queue = wifiWriteQueue ?: return
        val packet = queue.pollFirst() ?: run {
            wifiWriteQueue = null
            runOnUiThread { wifiStateText.text = "配置已发送，鱼缸正在连接" }
            return
        }
        val ch = commandChar ?: return
        val accepted = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            ch.value = packet; ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; g.writeCharacteristic(ch)
        }
        if (!accepted) runOnUiThread { wifiStateText.text = "BLE 忙，请稍后重试" }
    }
    private fun updateState(b: ByteArray) {
        if (b.size < 10) return
        val scene = b[0].toInt() and 255
        val timer = b[1].toInt() and 255
        val seconds = (b[2].toLong() and 255) or ((b[3].toLong() and 255) shl 8) or ((b[4].toLong() and 255) shl 16) or ((b[5].toLong() and 255) shl 24)
        val coins = (b[6].toInt() and 255) or ((b[7].toInt() and 255) shl 8)
        val fish = (b[8].toInt() and 255) or ((b[9].toInt() and 255) shl 8)
        runOnUiThread {
            val names = listOf("主菜单", "养鱼", "番茄钟", "烟花", "粒子爱心")
            val state = when (timer) { 1 -> "专注中"; 2 -> "已暂停"; 3 -> "已完成"; else -> "设备在线" }
            statusText.text = "专属鱼缸 · ${names.getOrElse(scene) { "未知" }} · $state · %02d:%02d".format(seconds / 60, seconds % 60)
            initializeLocalWallet(coins, fish)
        }
    }
    private fun toast(s:String){Toast.makeText(this,s,Toast.LENGTH_SHORT).show()}
    @SuppressLint("MissingPermission") override fun onDestroy(){stopScan();focusHandler.removeCallbacksAndMessages(null);gatt?.close();gatt=null;super.onDestroy()}
}
