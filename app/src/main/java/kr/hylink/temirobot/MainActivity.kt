package kr.hylink.temirobot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity(), ServerLink.Listener, RobotGateway.Events {

    private lateinit var link: ServerLink
    private lateinit var robot: RobotGateway
    private lateinit var mic: QuestionMic
    private var question: String? = null
    private var foreground = false
    private lateinit var stage: FrameLayout
    private lateinit var speech: TextView
    private lateinit var status: TextView
    private lateinit var setup: LinearLayout
    private lateinit var setupInfo: TextView
    private lateinit var face: FaceView
    private lateinit var root: FrameLayout
    private lateinit var themeButton: Button
    private var light = false
    private var connected = false
    private var lastCommand = "-"
    private var notice = ""
    private var demo = false
    private val http = OkHttpClient()
    private val main = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            sendHeartbeat()
            main.postDelayed(this, HEARTBEAT_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        light = getPreferences(MODE_PRIVATE).getBoolean(PREF_LIGHT, false)
        setContentView(buildLayout())

        robot = RobotGateway({ type, payload, replyTo -> link.send(type, payload, replyTo) }, this)
        robot.voiceMode = savedVoiceMode()
        robot.speechInput = savedSpeechInput()
        robot.voiceBaseUrl = httpBase() + "/twin/voice"
        link = ServerLink(BuildConfig.SERVER_URL, BuildConfig.TEMI_TOKEN, this)
        mic = QuestionMic(this, "${httpBase()}/api/speech", ::onNotice) { id, text ->
            // 서버는 현재 질문 번호와 일치하는 답만 받는다.
            onHeard(text)
            link.send("speech.heard", JSONObject().put("text", text), id)
        }

        robot.attach()
        link.start()
        loadVoiceManifest()
        showIdle()
        applyVoiceExtra(intent)
        renderStatus()
        main.post(heartbeat)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyVoiceExtra(intent)
    }

    override fun onResume() {
        super.onResume()
        foreground = true
    }

    override fun onPause() {
        foreground = false
        stopListening()
        super.onPause()
    }

    private fun stopListening() {
        question = null
        mic.cancel()
    }

    override fun onDestroy() {
        mic.close()
        main.removeCallbacks(heartbeat)
        link.stop()
        robot.detach()
        super.onDestroy()
    }

    override fun onConnected() {
        connected = true
        notice = ""
        if (!demo) showIdle()
        renderStatus()
    }

    override fun onDisconnected(reason: String) {
        stopListening()
        connected = false
        robot.resetSpeech()
        notice = "서버 연결 끊김: $reason"
        renderStatus()
    }

    override fun onMessage(msg: JSONObject) {
        val type = msg.optString("type")
        val id = msg.optString("id")
        val p = msg.optJSONObject("payload") ?: JSONObject()
        if (type.startsWith("temi.")) stopListening()
        if (type != "pong") {
            lastCommand = type
            Log.i(TAG, "<- $type $p")
        }
        when (type) {
            "hello", "pong" -> Unit
            "error" -> notice = "서버 오류: ${p.optString("message")}"
            "temi.say" -> robot.say(id, p.optString("text"))
            "temi.ask" -> {
                if (foreground && robot.speechInput == SpeechInput.TEMI_MIC) question = id
                robot.ask(id, p.optString("text"))
            }
            "temi.show" -> show(p)
            "temi.goto" -> robot.goTo(p.optString("location"))
            "temi.video_call" -> robot.videoCall(p.optInt("staff_id"), p.optString("name"))
            else -> notice = "모르는 명령: $type"
        }
        renderStatus()
    }

    override fun onReady() {
        robot.hideTopBar()
        runCatching { robot.startSkill(packageManager.getActivityInfo(componentName, PackageManager.GET_META_DATA)) }
            .onFailure { Log.w(TAG, "robot.onStart failed", it) }
        renderStatus()
    }

    override fun onSaying(text: String?, ask: Boolean) {
        if (text != null) speech.text = text
        speech.visibility = if (text == null) View.INVISIBLE else View.VISIBLE
        face.saying(text, ask)
    }

    override fun onQuestionFinished(id: String) {
        if (foreground && connected && question == id) {
            question = null
            mic.listen(id)
        }
    }

    override fun onHeard(text: String) {
        notice = "들은 말: $text"
        face.heard()
        renderStatus()
    }

    override fun onCall(name: String?, state: String?) {
        if (name == null) {
            face.screen(FaceView.Mood.IDLE)
            return
        }
        if (state == "ringing") showMessage("$name 선생님께\n연결하고 있어요", mood = FaceView.Mood.CALL)
    }

    override fun onNotice(text: String) {
        notice = text
        renderStatus()
    }

    private fun show(p: JSONObject) {
        demo = false
        when (p.optString("screen")) {
            "idle" -> showIdle()
            "walk" -> showWalk(p.optString("condition"), p.optInt("attempt", 1))
            "game" -> showGame(p.optInt("game_id"), p.optString("game_type"), p.optInt("level", 1))
            else -> notice = "모르는 화면: ${p.optString("screen")}"
        }
    }

    private fun showIdle() {
        showMessage("", "카드를 찍거나 이름을 누르면 시작해요",
            onResident = { name, tag -> scanCard(name, tag) }, onGame = { label, type -> pickPlayer(label, type) })
    }

    /** 검사가 없을 때의 게임 버튼: 누가 할지 먼저 고르고, 서버가 그 어르신의 게임 검사를 연다. */
    private fun pickPlayer(label: String, type: String) {
        val box = showMessage(label, "누가 하시나요?", onResident = { _, tag ->
            requestGame(label, type, tag)
            idleIfStillShown(showMessage(label, "잠시만 기다려 주세요"))
        }, onCancel = { showIdle() })
        idleIfStillShown(box)
    }

    /** 서버가 다른 화면을 띄우지 않고 그대로 두면 처음 화면으로 돌아간다. */
    private fun idleIfStillShown(view: LinearLayout) {
        main.postDelayed({ if (stage.getChildAt(0) === view) showIdle() }, PICK_TIMEOUT_MS)
    }

    private fun requestGame(label: String, type: String, tag: String?) {
        val payload = JSONObject().put("game_type", type)
        if (tag != null) payload.put("tag", tag)
        val sent = link.send("game.request", payload)
        notice = if (sent) "$label 요청" else "서버에 연결되지 않아 $label 을(를) 시작하지 못했어요"
        renderStatus()
    }

    private fun scanCard(name: String, tag: String) {
        val sent = link.send("rfid.scanned", JSONObject().put("tag", tag))
        notice = if (sent) "$name 카드 대신 버튼으로 시작 요청" else "서버에 연결되지 않아 $name 검사를 시작하지 못했어요"
        renderStatus()
    }

    private fun showWalk(condition: String, attempt: Int) {
        val title = CONDITIONS[condition] ?: condition
        showMessage(title, if (attempt > 1) "한 번 더 해 볼게요 (${attempt}회째)" else "신호가 나면 끝선까지 걸어가세요",
            onGame = { label, type -> requestGame(label, type, null) })
    }

    private fun showGame(gameId: Int, gameType: String, level: Int) {
        when (gameType) {
            "stroop" -> {
                stage.removeAllViews()
                stage.addView(StroopView(this, gameId, level) { result ->
                    if (gameId > 0) link.send("game.completed", result)
                    else Log.i(TAG, "demo stroop result (not sent): $result")
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }
            "whack" -> showMessage("두더지 잡기", "앞에 있는 버튼 패드로 해 주세요", FaceView.Mood.FOCUS)
            else -> {
                showMessage("준비 중인 게임", gameType)
                notice = "이 앱에서 아직 만들지 않은 게임: $gameType"
            }
        }
    }

    /**
     * 가운데는 얼굴과 안내 글, 왼쪽 칸은 어르신 A·B, 오른쪽 칸은 게임(또는 취소) 버튼. 버튼이 없어도 양쪽 칸을 비워 두어
     * 얼굴 크기와 자리가 화면마다 같다. 같은 얼굴을 옮겨 달아 표정이 끊기지 않게 한다. 스트룹 화면만 얼굴이 없다.
     */
    private fun showMessage(
        title: String,
        body: String = "",
        mood: FaceView.Mood = FaceView.Mood.IDLE,
        onResident: ((String, String) -> Unit)? = null,
        onGame: ((String, String) -> Unit)? = null,
        onCancel: (() -> Unit)? = null,
    ): LinearLayout {
        stage.removeAllViews()
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(32))
        }
        (face.parent as? ViewGroup)?.removeView(face)
        center.addView(face, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        face.screen(mood)
        if (title.isNotEmpty()) center.addView(text(title, 56f, bold = true, color = ink()))
        if (body.isNotEmpty()) center.addView(text(body, 32f, color = tone(0xB3)).apply {
            tag = BODY_TAG
            setPadding(0, dp(16), 0, 0)
        })

        val left = sideColumn()
        if (onResident != null) for ((name, tag) in CARD_BUTTONS) left.addView(pill(name, 56f) { onResident(name, tag) }, sideCell(dp(170)))
        val right = sideColumn()
        if (onGame != null) for ((label, type) in GAME_BUTTONS) right.addView(pill(label, 30f) { onGame(label, type) }, sideCell(dp(120)))
        if (onCancel != null) right.addView(pill("취소", 30f) { onCancel() }, sideCell(dp(120)))

        val box = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        box.addView(left, LinearLayout.LayoutParams(dp(SIDE_DP), LinearLayout.LayoutParams.MATCH_PARENT))
        box.addView(center, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        box.addView(right, LinearLayout.LayoutParams(dp(SIDE_DP), LinearLayout.LayoutParams.MATCH_PARENT))
        stage.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        return box
    }

    private fun sideColumn() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(24), dp(24), dp(24), dp(24))
    }

    private fun sideCell(height: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height).apply { setMargins(0, dp(14), 0, dp(14)) }

    private fun renderStatus() {
        val server = if (connected) "서버 연결됨" else "서버 연결 중"
        val robotState = if (robot.ready) "로봇 준비됨" else "로봇 준비 중"
        val missing = if (robot.ready) {
            val saved = robot.locations()
            REQUIRED_LOCATIONS.filter { name -> saved.none { it.equals(name, ignoreCase = true) } }
        } else emptyList()
        val locations = if (missing.isEmpty()) "" else " · 저장 안 된 위치: ${missing.joinToString()}"
        val voice = if (robot.voiceMode == VoiceMode.TEMI_TTS) "Temi 음성" else "서버 음성"
        val input = "듣기: ${robot.speechInput.label}"
        status.text = "$server · $robotState · $voice · $input · 마지막 명령 $lastCommand$locations" +
            if (notice.isEmpty()) "" else "\n$notice"
        if (setup.visibility == View.VISIBLE) renderSetup()
    }

    // 설정(상태 줄을 길게 누르면 열림): 측정 위치 저장, 음성 방식, 키오스크

    private fun renderSetup() {
        setupInfo.text = "저장된 위치: ${robot.locations().joinToString().ifEmpty { "없음" }}\n" +
            "음성: ${if (robot.voiceMode == VoiceMode.TEMI_TTS) "Temi 음성(기본)" else "서버 음성 파일(없는 문장은 Temi 음성)"}\n" +
            "듣기: ${robot.speechInput.label}"
    }

    private fun buildSetup(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.argb(0xF2, 0xFF, 0xFF, 0xFF))
        setPadding(dp(40), dp(32), dp(40), dp(32))
        visibility = View.GONE
        addView(text("설정", 40f, bold = true))
        setupInfo = text("", 24f, color = Color.DKGRAY).apply { gravity = Gravity.START }
        addView(setupInfo)
        addView(text("Temi를 그 자리에 세운 뒤 누르세요", 24f, color = Color.DKGRAY).apply {
            gravity = Gravity.START
            setPadding(0, dp(16), 0, 0)
        })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (name in REQUIRED_LOCATIONS) row.addView(button("$name 저장") { saveLocation(name) })
        addView(row)
        val more = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        more.addView(button("음성 방식 바꾸기") {
            setVoiceMode(if (robot.voiceMode == VoiceMode.TEMI_TTS) VoiceMode.SERVER_AUDIO else VoiceMode.TEMI_TTS)
        })
        more.addView(button("듣기 방식 바꾸기") {
            val inputs = SpeechInput.values()
            setSpeechInput(inputs[(robot.speechInput.ordinal + 1) % inputs.size])
        })
        more.addView(button("키오스크 앱으로 지정") { robot.requestKiosk() })
        more.addView(button("닫기") { visibility = View.GONE })
        addView(more)
    }

    private fun buildLayout(): View {
        // 말풍선이 화면 위를 덮으므로 얼굴은 그 아래에서 그린다
        face = FaceView(this).apply { setPadding(0, dp(110), 0, dp(8)) }
        root = FrameLayout(this)
        // 상태 줄은 화면 아래에 따로 둔다: 게임 화면 위에 겹치면 아래쪽 버튼(스트룹 "시작하기")을 가린다
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        stage = FrameLayout(this)
        column.addView(stage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        speech = text("", 40f).apply {
            setPadding(dp(32), dp(20), dp(32), dp(20))
            visibility = View.INVISIBLE
        }
        root.addView(speech, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        status = text("", 16f).apply {
            gravity = Gravity.START
            setPadding(dp(16), dp(6), dp(16), dp(6))
            setOnLongClickListener {
                setup.visibility = View.VISIBLE
                renderSetup()
                true
            }
        }
        column.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        themeButton = pill("", 22f) { toggleTheme() }.apply {
            minHeight = dp(64)
            setPadding(dp(28), 0, dp(28), 0)
        }
        root.addView(themeButton, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END,
        ).apply { setMargins(0, dp(16), dp(16), 0) })

        setup = buildSetup()
        root.addView(setup, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        applyTheme()
        return root
    }

    private fun toggleTheme() {
        light = !light
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_LIGHT, light).apply()
        applyTheme()
    }

    /** 다크(검은 바탕·민트)와 라이트(흰 바탕·검정) 색을 칠한다. 지금 화면은 다시 만들지 않고 색만 바꾼다(스트룹은 자기 색). */
    private fun applyTheme() {
        root.setBackgroundColor(background())
        face.ink = ink()
        speech.setTextColor(ink())
        speech.setBackgroundColor((0xCC shl 24) or (background() and 0xFFFFFF))
        status.setTextColor(if (light) Color.rgb(0x66, 0x66, 0x66) else Color.rgb(0x88, 0x88, 0x88))
        status.setBackgroundColor(if (light) Color.rgb(0xEE, 0xEE, 0xEE) else Color.rgb(0x11, 0x11, 0x11))
        themeButton.text = if (light) "다크 모드" else "라이트 모드"
        stylePill(themeButton)
        val screen = stage.getChildAt(0)
        if (screen != null && screen !is StroopView) recolor(screen)
    }

    private fun recolor(view: View) {
        when (view) {
            is Button -> stylePill(view)
            is TextView -> view.setTextColor(if (view.tag == BODY_TAG) tone(0xB3) else ink())
            is ViewGroup -> for (i in 0 until view.childCount) recolor(view.getChildAt(i))
        }
    }

    private fun ink() = if (light) Color.rgb(0x11, 0x11, 0x11) else FaceView.MINT

    private fun background() = if (light) Color.WHITE else Color.BLACK

    private fun tone(alpha: Int) = (alpha shl 24) or (ink() and 0xFFFFFF)

    private fun text(value: String, size: Float, bold: Boolean = false, color: Int = Color.rgb(0x1B, 0x2A, 0x2F)) =
        TextView(this).apply {
            text = value
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 22f
        setOnClickListener { onClick() }
    }

    /** 얼굴과 같은 민트색 테두리·글씨의 둥근 버튼(대기·걷기 화면용). 설정 화면은 button()을 그대로 쓴다. */
    private fun pill(label: String, size: Float, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = size
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        minHeight = dp(110)
        stateListAnimator = null
        stylePill(this)
        setOnClickListener { onClick() }
    }

    private fun stylePill(button: Button) {
        button.setTextColor(ink())
        button.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pillShape(0x40))
            addState(intArrayOf(), pillShape(0x14))
        }
    }

    private fun pillShape(fillAlpha: Int) = GradientDrawable().apply {
        cornerRadius = dp(999).toFloat()
        setColor(tone(fillAlpha))
        setStroke(dp(2), tone(0x99))
    }

    private fun savedVoiceMode(): VoiceMode {
        val saved = getPreferences(MODE_PRIVATE).getString(PREF_VOICE, null)
        return VoiceMode.values().firstOrNull { it.name == saved } ?: VoiceMode.TEMI_TTS
    }

    private fun setVoiceMode(mode: VoiceMode) {
        robot.voiceMode = mode
        getPreferences(MODE_PRIVATE).edit().putString(PREF_VOICE, mode.name).apply()
        renderStatus()
    }

    private fun savedSpeechInput(): SpeechInput {
        val saved = getPreferences(MODE_PRIVATE).getString(PREF_INPUT, null)
        return SpeechInput.values().firstOrNull { it.name == saved } ?: SpeechInput.PI_MIC
    }

    private fun setSpeechInput(input: SpeechInput) {
        stopListening()
        robot.speechInput = input
        getPreferences(MODE_PRIVATE).edit().putString(PREF_INPUT, input.name).apply()
        if (input == SpeechInput.TEMI_MIC &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41)
        }
        renderStatus()
    }

    /**
     * adb로 바꿀 수 있게 한다: am start -n kr.hylink.temirobot/.MainActivity --es voice server|temi --es input pi|temi
     * --es demo stroop: 서버 없이 스트룹 화면을 띄운다. 결과는 서버로 보내지 않고 로그에만 남긴다.
     * --es save_location <이름>: 지금 자리와 방향을 그 이름으로 저장한다(설정 화면의 저장 버튼과 같다).
     *   화면이 다시 만들어질 때 다른 자리가 다시 저장되지 않도록 처리한 뒤 intent에서 지운다.
     * --es dump locations: 저장된 위치별 좌표·방향과 지금 자세를 로그(TemiRobot)에 남긴다.
     * --es pose x,y,각도: 지도 좌표로 가서 그 방향을 본다(같은 x,y면 제자리 회전). --es repose 1: 손으로 옮긴 뒤 위치를 다시 잡는다.
     * --es face <표정>: FaceView.Mood 이름(예: cheer, worried)의 표정을 4초 보여 준다.
     * --es face_say <문장>: 소리 없이 그 문장을 말하는 것처럼 말풍선·얼굴만 3초 보여 준다(표정 시험·시연용).
     */
    private fun applyVoiceExtra(intent: Intent?) {
        when (intent?.getStringExtra("voice")) {
            "server" -> setVoiceMode(VoiceMode.SERVER_AUDIO)
            "temi" -> setVoiceMode(VoiceMode.TEMI_TTS)
        }
        when (intent?.getStringExtra("input")) {
            "pi" -> setSpeechInput(SpeechInput.PI_MIC)
            "temi" -> setSpeechInput(SpeechInput.TEMI)
            "mic" -> setSpeechInput(SpeechInput.TEMI_MIC)
        }
        intent?.removeExtra("input")
        if (intent?.getStringExtra("demo") == "stroop") {
            demo = true
            showGame(0, "stroop", 1)
        }
        if (intent?.getStringExtra("repose") != null) {
            intent.removeExtra("repose")
            Log.i(TAG, "repose")
            robot.repose()
        }
        intent?.getStringExtra("pose")?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }?.let { v ->
            intent.removeExtra("pose")
            if (v.size == 3) {
                Log.i(TAG, "pose x=${v[0]} y=${v[1]} 방향=${v[2]}")
                robot.goToPose(v[0], v[1], v[2])
            } else {
                Log.w(TAG, "pose needs x,y,degrees")
            }
        }
        intent?.getStringExtra("face")?.let { name ->
            intent.removeExtra("face")
            val mood = FaceView.Mood.values().firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (mood != null) face.pose(mood) else Log.w(TAG, "unknown face: $name")
        }
        intent?.getStringExtra("face_say")?.let { text ->
            intent.removeExtra("face_say")
            onSaying(text, false)
            main.postDelayed({ onSaying(null, false) }, FACE_SAY_MS)
        }
        when (intent?.getStringExtra("dump")) {
            "locations" -> Log.i(TAG, "locations:\n${robot.describeLocations()}")
            "contacts" -> Log.i(TAG, "contacts:\n${robot.describeContacts()}")
        }
        intent?.removeExtra("dump")
        intent?.getStringExtra("save_location")?.let { name ->
            intent.removeExtra("save_location")
            saveLocation(name)
        }
    }

    private fun saveLocation(name: String) {
        notice = if (robot.saveLocation(name)) "위치 저장함: $name" else "위치 저장 실패: $name"
        Log.i(TAG, notice)
        renderStatus()
    }

    private fun loadVoiceManifest() {
        val request = Request.Builder().url("${robot.voiceBaseUrl}/manifest.json").build()
        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "voice manifest failed", e)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.use { if (it.isSuccessful) it.body?.string() else null } ?: return
                val json = runCatching { JSONObject(body) }.getOrNull() ?: return
                val voices = json.keys().asSequence().associateWith { json.getString(it) }
                runOnUiThread { robot.voices = voices }
            }
        })
    }

    /** 학교 망은 DHCP라 IP가 바뀐다. adb로 붙을 주소를 서버(GET /api/devices, 트윈)에서 볼 수 있게 1분마다 알린다. */
    private fun sendHeartbeat() {
        val ips = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress }
        @Suppress("DEPRECATION")
        val ssid = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).connectionInfo?.ssid
            ?.trim('"')?.takeUnless { it.isBlank() || it == "<unknown ssid>" }
        val body = JSONObject().put("hostname", "temi").put("ips", JSONArray(ips)).put("ssid", ssid ?: JSONObject.NULL)
        robot.battery()?.let { (percent, charging) -> body.put("battery_percent", percent).put("charging", charging) }
        val request = Request.Builder().url("${httpBase()}/api/devices/heartbeat")
            .header("Authorization", "Bearer ${BuildConfig.TEMI_TOKEN}")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "heartbeat failed", e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { if (!it.isSuccessful) Log.w(TAG, "heartbeat HTTP ${it.code}") }
            }
        })
    }

    private fun httpBase(): String = BuildConfig.SERVER_URL
        .replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
        .substringBefore("/ws/")

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "TemiRobot"
        private const val PREF_VOICE = "voice_mode"
        private const val PREF_INPUT = "speech_input"
        private const val HEARTBEAT_MS = 60_000L
        private const val PICK_TIMEOUT_MS = 30_000L
        private const val FACE_SAY_MS = 3_000L
        private const val SIDE_DP = 240
        private const val PREF_LIGHT = "light_mode"
        private const val BODY_TAG = "body"
        val REQUIRED_LOCATIONS = listOf("보행_측정", "보행_시작", "보행_끝")
        val CARD_BUTTONS = listOf("A" to "RFID-A-0001", "B" to "RFID-B-0002")
        val GAME_BUTTONS = listOf("두더지 게임" to "whack", "스트룹 게임" to "stroop")
        val CONDITIONS = mapOf(
            "single" to "평소처럼 걸어 주세요",
            "animals" to "동물 이름을 말하며 걸어 주세요",
            "countdown" to "100부터 1씩 거꾸로 세며 걸어 주세요",
        )
    }
}
