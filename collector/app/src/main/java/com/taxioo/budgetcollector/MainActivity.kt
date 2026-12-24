package com.taxioo.budgetcollector

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.taxioo.budgetcollector.core.*
import java.time.format.DateTimeFormatter

/** Stock platform controls only. Visual design is owned by Claude. */
class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var connectionStatus: TextView
    private lateinit var accessStatus: TextView
    private lateinit var progress: TextView
    private lateinit var code: EditText
    private val states = mutableMapOf<String, TextView>()
    private val handler = Handler(Looper.getMainLooper())
    private val update = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1500) }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        store = Store(this)
        val gap = (16 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(gap, gap / 2, gap, gap) }
        // Android 15+ draws apps under the status and navigation bars: keep the last buttons and messages above them.
        setContentView(ScrollView(this).apply {
            addView(content)
            clipToPadding = false
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    val ime = insets.getInsets(WindowInsets.Type.ime())
                    view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                } else {
                    @Suppress("DEPRECATION")
                    view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        })
        fun text(value: String) = TextView(this).apply { text = value; content.addView(this) }
        fun button(value: String, action: () -> Unit) = Button(this).apply {
            text = value; setOnClickListener { action() }; content.addView(this)
        }
        text("구매 내역 수집기")
        text("집에 둔 수집 폰이 영수증·주문 화면 글자를 읽고 장부에 품목을 붙여요. 지원하는 쇼핑몰에서는 상품 사진 부분만 잘라 함께 보내요. 쇼핑 앱 로그인은 직접 해 주세요.")
        connectionStatus = text("")
        code = EditText(this).apply {
            hint = "수집 폰 연결 코드 붙여넣기"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
            setSingleLine(true)
            content.addView(this)
        }
        button("연결 코드 저장·바꾸기") {
            try {
                store.setConnection(code.text.toString())
                code.text.clear()
                Diagnostics.message = "연결 코드를 저장했어요. 접근성을 켜 주세요."
                CollectorScheduler.schedule(this)
            } catch (_: Exception) { Diagnostics.message = ConnectionCode.ERROR }
            refresh()
        }
        accessStatus = text("")
        button("접근성 설정 열기") { openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
        text(getString(R.string.accessibility_description))
        text("수집 폰이 계속 확인할 수 있도록 배터리 설정에서 이 앱의 최적화를 꺼 주세요.")
        button("배터리 최적화 설정 열기") { openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }
        text("이 폰은 화면 잠금을 '없음'이나 '밀어서 잠금 해제'로 두어야 해요. PIN·패턴·지문 잠금은 수집기가 풀 수 없어요.")
        button("화면 잠금 설정 열기") { openSettings(Settings.ACTION_SECURITY_SETTINGS) }
        for (shop in CollectorSources.all) {
            @Suppress("DEPRECATION")
            val toggle = Switch(this).apply {
                text = if (shop.supported) shop.label else "${shop.label} · 준비 중"
                isChecked = store.enabled(shop.id)
                isEnabled = shop.supported
                setOnCheckedChangeListener { _, enabled -> store.setEnabled(shop.id, enabled); refresh() }
            }
            content.addView(toggle)
            states[shop.id] = text("")
            if (hasShopTest(shop.id)) button("${shop.label} 최근 주문으로 시험(보내지 않음)") {
                CollectorCoordinator.requestShopTest(this, shop.id); refresh()
            }
        }
        button("지금 한 번 확인") { CollectorCoordinator.request(this); refresh() }
        button("길찾기 시험(보내지 않음)") { CollectorCoordinator.request(this, dryRun = true); refresh() }
        progress = text("")
        CollectorScheduler.schedule(this)
    }
    override fun onResume() { super.onResume(); handler.post(update) }
    override fun onPause() { handler.removeCallbacks(update); code.text.clear(); super.onPause() }
    private fun openSettings(action: String) {
        try { startActivity(Intent(action)) } catch (_: Exception) {
            Diagnostics.message = "설정 앱에서 직접 열어 주세요."
            refresh()
        }
    }
    private fun refresh() {
        connectionStatus.text = when {
            store.disconnected() -> "연결 코드가 끊겼어요. 웹앱에서 새 코드를 만들어 주세요."
            store.connection() != null -> "연결 코드가 저장되어 있어요."
            else -> "웹앱의 설정에서 수집 폰 연결 코드를 만들어 주세요."
        }
        accessStatus.text = if (CollectorService.active != null) "접근성이 켜져 있어요." else "접근성이 꺼져 있어요."
        for ((id, view) in states) {
            val status = store.status(id)
            val last = status.lastOkAt?.atZone(SEOUL)?.format(DateTimeFormatter.ofPattern("MM월 dd일 HH:mm"))
            view.text = CollectorCoordinator.statusMessage(status.state, id) + if (last == null) "" else "\n마지막 성공: $last"
        }
        progress.text = (listOf(Diagnostics.message) + Diagnostics.steps).joinToString("\n")
    }
}
