package kr.hylink.temirobot

import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.robotemi.sdk.Robot
import com.robotemi.sdk.TtsRequest
import com.robotemi.sdk.listeners.OnGoToLocationStatusChangedListener
import com.robotemi.sdk.listeners.OnRobotReadyListener
import com.robotemi.sdk.listeners.OnTelepresenceEventChangedListener
import com.robotemi.sdk.listeners.OnTelepresenceStatusChangedListener
import com.robotemi.sdk.model.CallEventModel
import com.robotemi.sdk.navigation.listener.OnCurrentPositionChangedListener
import com.robotemi.sdk.navigation.model.Position
import com.robotemi.sdk.permission.Permission
import com.robotemi.sdk.telepresence.CallState
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

enum class VoiceMode { TEMI_TTS, SERVER_AUDIO }

enum class SpeechInput(val label: String) {
    PI_MIC("Pi 마이크"), TEMI("Temi 내장 인식"), TEMI_MIC("Temi 마이크 · 서버 전사")
}

/** 서버 명령을 Temi SDK 호출로 바꾸고, SDK 결과를 서버 메시지로 돌려준다. 판단 로직은 두지 않는다. */
class RobotGateway(
    private val send: (type: String, payload: JSONObject, replyTo: String?) -> Unit,
    private val events: Events,
) : OnRobotReadyListener, Robot.TtsListener, Robot.AsrListener, OnGoToLocationStatusChangedListener,
    OnCurrentPositionChangedListener {

    interface Events {
        fun onReady()
        fun onSaying(text: String?, ask: Boolean)
        fun onHeard(text: String)
        fun onQuestionFinished(id: String)
        fun onCall(name: String?, state: String?)
        fun onNotice(text: String)
    }

    private sealed class Line(val id: String, val text: String) {
        class Say(id: String, text: String) : Line(id, text)
        class Ask(id: String, text: String) : Line(id, text)
    }

    private val robot = Robot.getInstance()
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<Line>()
    private var speaking: Line? = null
    private var speakingTts: UUID? = null
    private var player: MediaPlayer? = null
    private var pendingAsk: String? = null
    private var goingTo: String? = null
    private var tiltBeforeMove: Int? = null
    private var tiltBeforeCall: Int? = null
    private var lastTilt: Int? = null
    private var lastPosition: Position? = null
    private var restYaw: Float? = null
    private var call: CallWatch? = null

    var ready = false
        private set
    var voiceMode = VoiceMode.TEMI_TTS
    var speechInput = SpeechInput.PI_MIC
    var voices: Map<String, String> = emptyMap()
    var voiceBaseUrl = ""

    fun attach() {
        robot.addOnRobotReadyListener(this)
        robot.addTtsListener(this)
        robot.addAsrListener(this)
        robot.addOnGoToLocationStatusChangedListener(this)
        robot.addOnCurrentPositionChangedListener(this)
    }

    fun detach() {
        robot.removeOnRobotReadyListener(this)
        robot.removeTtsListener(this)
        robot.removeAsrListener(this)
        robot.removeOnGoToLocationStatusChangedListener(this)
        robot.removeOnCurrentPositionChangedListener(this)
        player?.release()
        player = null
    }

    override fun onRobotReady(isReady: Boolean) {
        ready = isReady
        if (isReady) events.onReady()
    }

    fun locations(): List<String> = if (ready) robot.locations else emptyList()

    /** Temi 본체 배터리(잔량 %, 충전 중). 태블릿의 Android 배터리 값(항상 100%)은 본체와 상관없다. */
    fun battery(): Pair<Int, Boolean>? =
        if (ready) robot.batteryData?.let { (percent, charging) -> percent to charging } else null

    fun saveLocation(name: String): Boolean {
        if (!ready) return false
        // 같은 이름이 있으면 Temi가 덮어쓰기 확인 창을 띄우고, OK를 누를 때까지 이 호출이 앱을 멈춘다. 먼저 지운다.
        locations().firstOrNull { it.equals(name, ignoreCase = true) }?.let { robot.deleteLocation(it) }
        return robot.saveLocation(name)
    }

    /**
     * 지도 좌표(x, y)로 가서 degrees 방향을 보고 선다. 같은 x, y면 제자리 회전이다.
     * 런처 16405는 turnBy를 무시하고, 너무 작은 변화(약 10° 미만)도 무시한다.
     */
    fun goToPose(x: Float, y: Float, degrees: Float) {
        robot.goToPosition(Position(x, y, Math.toRadians(degrees.toDouble()).toFloat(), lastTilt ?: 0))
    }

    /** 손으로 옮긴 뒤 자기 위치를 다시 잡는다(제자리에서 돌며 라이다로 훑는다). */
    fun repose() = robot.repose()

    fun requestKiosk() = robot.requestToBeKioskApp()

    fun hideTopBar() = robot.hideTopBar()

    fun startSkill(info: android.content.pm.ActivityInfo) = robot.onStart(info)

    // 말하기: temi.say와 temi.ask를 받은 순서대로 하나씩 처리한다. 앞 문장을 끊지 않는다.

    fun say(id: String, text: String) {
        lines.add(Line.Say(id, text))
        next()
    }

    fun ask(id: String, text: String) {
        lines.add(Line.Ask(id, text))
        next()
    }

    /** 연결이 끊기면 서버가 이전 명령을 잊으므로, 남은 말과 질문을 버린다. */
    fun resetSpeech() {
        lines.clear()
        speaking = null
        speakingTts = null
        pendingAsk = null
        player?.release()
        player = null
        robot.cancelAllTtsRequests()
        events.onSaying(null, false)
    }

    private fun next() {
        if (speaking != null) return
        val line = lines.poll() ?: return
        speaking = line
        events.onSaying(line.text, line is Line.Ask)
        if (line is Line.Ask && speechInput == SpeechInput.TEMI) {
            pendingAsk = line.id
            robot.askQuestion(line.text)
            finishLine()
            return
        }
        val file = voices[line.text]
        if (voiceMode == VoiceMode.SERVER_AUDIO && file != null) playServerAudio(line, "$voiceBaseUrl/$file")
        else speakWithTemi(line)
    }

    private fun speakWithTemi(line: Line) {
        val request = TtsRequest.create(line.text, false, TtsRequest.Language.KO_KR)
        speakingTts = request.id
        robot.speak(request)
    }

    private fun playServerAudio(line: Line, url: String) {
        val mp = MediaPlayer()
        player = mp
        mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
        mp.setOnPreparedListener { it.start() }
        mp.setOnCompletionListener { spoken(line, completed = true) }
        mp.setOnErrorListener { _, what, _ ->
            Log.w(TAG, "server audio failed ($what), falling back to Temi TTS")
            mp.release()
            player = null
            speakWithTemi(line)
            true
        }
        mp.setDataSource(url)
        mp.prepareAsync()
    }

    override fun onTtsStatusChanged(ttsRequest: TtsRequest) {
        val line = speaking ?: return
        if (ttsRequest.id != speakingTts) return
        when (ttsRequest.status) {
            TtsRequest.Status.COMPLETED, TtsRequest.Status.ERROR, TtsRequest.Status.NOT_ALLOWED,
            TtsRequest.Status.CANCELED -> {
                if (ttsRequest.status != TtsRequest.Status.COMPLETED) {
                    events.onNotice("Temi 말하기 ${ttsRequest.status}: ${line.text}")
                }
                spoken(line, completed = ttsRequest.status == TtsRequest.Status.COMPLETED)
            }
            else -> Unit
        }
    }

    private fun spoken(line: Line, completed: Boolean) {
        if (speaking !== line) return
        player?.release()
        player = null
        if (line is Line.Say) send("temi.say_done", JSONObject(), line.id)
        finishLine()
        if (completed && line is Line.Ask && speechInput == SpeechInput.TEMI_MIC && lines.isEmpty()) {
            events.onQuestionFinished(line.id)
        }
    }

    private fun finishLine() {
        speaking = null
        speakingTts = null
        events.onSaying(null, false)
        main.post { next() }
    }

    override fun onAsrResult(asrResult: String) {
        val text = asrResult.trim()
        robot.finishConversation()
        if (speechInput != SpeechInput.TEMI) {
            Log.i(TAG, "ignored built-in ASR for $speechInput")
            return
        }
        if (text.isEmpty()) return
        events.onHeard(text)
        send("speech.heard", JSONObject().put("text", text), pendingAsk)
        pendingAsk = null
    }

    fun goTo(location: String) {
        val saved = locations().firstOrNull { it.equals(location, ignoreCase = true) }
        if (saved == null) {
            send("temi.goto_failed", JSONObject().put("location", location).put("reason", "저장된 위치가 아님"), null)
            events.onNotice("저장된 위치가 아닙니다: $location")
            return
        }
        goingTo = location
        tiltBeforeMove = lastTilt
        robot.goTo(saved)
    }

    override fun onGoToLocationStatusChanged(location: String, status: String, descriptionId: Int,
                                             description: String) {
        val target = goingTo ?: return
        if (!location.equals(target, ignoreCase = true)) return
        when (status) {
            OnGoToLocationStatusChangedListener.COMPLETE -> {
                goingTo = null
                // 이동하면 고개가 내려간 채로 멈춘다. 이동 전 각도로 되돌린다.
                tiltBeforeMove?.let { robot.tiltAngle(it) }
                send("temi.arrived", JSONObject().put("location", target), null)
            }
            OnGoToLocationStatusChangedListener.ABORT -> {
                goingTo = null
                send("temi.goto_failed", JSONObject().put("location", target).put("reason", description), null)
            }
        }
    }

    override fun onCurrentPositionChanged(position: Position) {
        lastPosition = position
        if (goingTo != null) {
            restYaw = null
            return
        }
        lastTilt = position.tiltAngle
        // 이동 명령 없이 몸이 돌면 기록한다. 저장한 위치의 방향이나 검사 중 카메라 화면이 틀어진 원인을 찾는다.
        val rest = restYaw
        if (rest == null) {
            restYaw = position.yaw
        } else if (abs(atan2(sin(position.yaw - rest), cos(position.yaw - rest))) > TURN_LOG_RAD) {
            Log.i(TAG, "turned without goTo: ${degrees(rest)}° -> ${pose(position)}")
            restYaw = position.yaw
        }
    }

    /** 저장된 위치별 좌표·방향과 지금 자세. MAP 권한이 없으면 권한을 요청하고 그 사실을 돌려준다. */
    fun describeLocations(): String {
        if (robot.checkSelfPermission(Permission.MAP) != Permission.GRANTED) {
            robot.requestPermissions(listOf(Permission.MAP), MAP_PERMISSION_REQUEST)
            return "지도 권한을 요청했다. Temi 화면에서 허용한 뒤 다시 실행한다"
        }
        val map = robot.getMapData() ?: return "지도 데이터를 읽지 못했다"
        val saved = map.locations.map { layer ->
            val p = layer.layerPoses?.firstOrNull()
            if (p == null) "${layer.layerId}: 좌표 없음"
            else "${layer.layerId}: x=${fmt(p.x)} y=${fmt(p.y)} 방향=${degrees(p.theta)}°"
        }
        val now = lastPosition?.let { "지금: ${pose(it)}" } ?: "지금 자세 모름"
        return (saved + now).joinToString("\n")
    }

    /** Temi 연락처 이름과 사용자 ID. 영상통화는 서버가 준 요양사 이름과 이름이 같은 연락처로 건다. */
    fun describeContacts(): String =
        robot.allContact.joinToString("\n") { "${it.name} (${it.userId})" }.ifEmpty { "연락처 없음" }

    private fun pose(p: Position) = "x=${fmt(p.x)} y=${fmt(p.y)} 방향=${degrees(p.yaw)}° 고개=${p.tiltAngle}°"

    private fun fmt(v: Float) = String.format(Locale.US, "%.2f", v)

    private fun degrees(rad: Float) = String.format(Locale.US, "%.0f", Math.toDegrees(rad.toDouble()))

    // 영상통화: Temi 내장 통화. 서버의 요양사 이름과 같은 이름의 Temi 연락처로 건다.

    fun videoCall(staffId: Int, name: String) {
        val before = tiltBeforeCall ?: lastTilt  // 안 받아 다음 요양사에게 이어 거는 통화도 처음 각도로 되돌린다
        call?.finish(false)
        val contact = if (ready) robot.allContact.firstOrNull { it.name.trim() == name.trim() } else null
        if (contact == null) {
            events.onNotice("Temi 연락처에 '$name'이(가) 없습니다")
            send("video_call.result", JSONObject().put("staff_id", staffId).put("answered", false), null)
            return
        }
        tiltBeforeCall = before
        lookDown()
        events.onCall(name, "ringing")
        val sessionId = robot.startTelepresence(name, contact.userId)
        call = CallWatch(staffId, name, sessionId).also { it.watch() }
    }

    /** 영상통화는 넘어지거나 주저앉은 사람을 비춘다. 요양사가 바닥을 볼 수 있게 고개를 끝까지 내린다. */
    private fun lookDown() = robot.tiltAngle(CALL_TILT_DEG)

    private fun restoreTiltAfterCall() {
        tiltBeforeCall?.let { robot.tiltAngle(it) }
        tiltBeforeCall = null
    }

    /**
     * 건 통화가 연결됐는지·끝났는지 본다. Temi는 통화 상태를 두 가지로 알린다: 예전 방식(CallState: STARTED·ENDED·DECLINED)과
     * 새 방식(CallEventModel: 걸기/받기, 시작/끝). 2026-12-20 통화에서는 요양사가 받아 통화했는데 예전 방식 신호가 하나도 오지 않아
     * 40초 뒤 '안 받음'으로 보고했다. 그래서 둘 다 듣고, 어느 쪽이든 먼저 온 신호를 쓴다. 오는 신호는 모두 로그에 남긴다.
     */
    private inner class CallWatch(val staffId: Int, val name: String, sessionId: String) :
        OnTelepresenceStatusChangedListener(sessionId), OnTelepresenceEventChangedListener {
        private var reported = false
        private val timeout = Runnable { finish(false) }

        fun watch() {
            robot.addOnTelepresenceStatusChangedListener(this)
            robot.addOnTelepresenceEventChangedListener(this)
            main.postDelayed(timeout, CALL_TIMEOUT_MS)
        }

        override fun onTelepresenceStatusChanged(callState: CallState) {
            Log.i(TAG, "call status: ${callState.state} ($callState)")
            main.post {
                when (callState.state) {
                    CallState.State.STARTED -> started()
                    CallState.State.DECLINED, CallState.State.ENDED -> ended()
                    null -> Unit
                }
            }
        }

        override fun onTelepresenceEventChanged(callEventModel: CallEventModel) {
            Log.i(TAG, "call event: type=${callEventModel.type} state=${callEventModel.state} " +
                "session=${callEventModel.sessionId}")
            if (callEventModel.type != CallEventModel.TYPE_OUTGOING) return
            main.post {
                when (callEventModel.state) {
                    CallEventModel.STATE_STARTED -> started()
                    CallEventModel.STATE_ENDED -> ended()
                }
            }
        }

        private fun started() {
            lookDown()  // 통화 화면이 뜨며 고개가 바뀌었을 수 있어 연결된 뒤에도 내린다
            finish(true)
        }

        private fun ended() {
            if (!reported) finish(false)
            stopWatching()
            restoreTiltAfterCall()
            events.onCall(null, null)
        }

        private fun stopWatching() {
            robot.removeOnTelepresenceStatusChangedListener(this)
            robot.removeOnTelepresenceEventChangedListener(this)
        }

        fun finish(answered: Boolean) {
            if (reported) return
            reported = true
            main.removeCallbacks(timeout)
            if (!answered) {
                stopWatching()
                restoreTiltAfterCall()
                events.onCall(null, null)
            } else {
                events.onCall(name, "answered")
            }
            send("video_call.result", JSONObject().put("staff_id", staffId).put("answered", answered), null)
        }
    }

    companion object {
        private const val TAG = "RobotGateway"
        private const val CALL_TIMEOUT_MS = 40_000L
        private const val CALL_TILT_DEG = -30  // SDK가 허용하는 가장 아래(50~-30)
        private const val MAP_PERMISSION_REQUEST = 1
        private const val TURN_LOG_RAD = 0.26f
    }
}
