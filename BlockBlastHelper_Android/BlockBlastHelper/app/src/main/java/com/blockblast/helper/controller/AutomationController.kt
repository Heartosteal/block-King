package com.blockblast.helper.controller

import com.blockblast.helper.model.HelperMode
import com.blockblast.helper.model.SolveResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AutomationState(
    val mode: HelperMode = HelperMode.IDLE,
    val targetScore: Int? = null,
    val currentScore: Int = 0,
    val remainingTimeMs: Long? = null,
    val lastResult: SolveResult? = null,
    val dragOffsetMultiplier: Float = 1.10f,
    val isAutoCalibrated: Boolean = false,
    val statusMessage: String = "대기 중"
)

/**
 * 추천 모드, 자동 실행 모드, 목표 점수, 실행 시간 제한 및
 * 드래그 실패 시 손가락 오프셋 자가 보정 학습을 통합 제어.
 */
class AutomationController {

    private val _state = MutableStateFlow(AutomationState())
    val state: StateFlow<AutomationState> = _state.asStateFlow()

    private var timerDeadlineMs: Long? = null

    // 드래그 실패 시 순차적으로 탐색할 손가락 들림 보상 배수 후보군
    private val offsetCandidates = listOf(1.10f, 1.30f, 0.90f, 1.50f, 0.70f, 1.70f, 0.50f)
    private var candidateIndex = 0
    private var consecutiveFailures = 0

    fun setMode(mode: HelperMode) {
        if (mode != HelperMode.AUTO_PLAY) {
            timerDeadlineMs = null
        }
        val msg = when (mode) {
            HelperMode.IDLE -> "대기 중"
            HelperMode.RECOMMEND -> "추천 모드 실행 중"
            HelperMode.AUTO_PLAY -> "자동 배치 실행 중"
        }
        _state.value = _state.value.copy(mode = mode, statusMessage = msg)
    }

    fun setTargetScore(score: Int?) {
        _state.value = _state.value.copy(
            targetScore = score,
            statusMessage = if (score != null) "목표 점수: ${score}점 설정됨" else "목표 점수 해제됨"
        )
    }

    fun setTargetDurationSeconds(seconds: Int?) {
        if (seconds == null || seconds <= 0) {
            timerDeadlineMs = null
            _state.value = _state.value.copy(remainingTimeMs = null)
            return
        }
        val durationMs = seconds * 1000L
        timerDeadlineMs = System.currentTimeMillis() + durationMs
        _state.value = _state.value.copy(
            remainingTimeMs = durationMs,
            statusMessage = "실행 시간: ${seconds}초 설정됨"
        )
    }

    fun markAutoCalibrated(calibrated: Boolean) {
        if (_state.value.isAutoCalibrated != calibrated) {
            _state.value = _state.value.copy(isAutoCalibrated = calibrated)
        }
    }

    /**
     * 자동 드래그 직후 실제 배치 성공 여부를 받아 오프셋을 실시간 학습·보정한다.
     */
    fun onDragOutcome(succeeded: Boolean) {
        if (succeeded) {
            consecutiveFailures = 0
        } else {
            consecutiveFailures++
            candidateIndex = (candidateIndex + 1) % offsetCandidates.size
            val nextOffset = offsetCandidates[candidateIndex]
            _state.value = _state.value.copy(
                dragOffsetMultiplier = nextOffset,
                statusMessage = "드래그 실패 감지 → 오프셋 자동 보정 (${String.format("%.2f", nextOffset)}x)"
            )
        }
    }

    fun updateCurrentScore(score: Int?) {
        if (score == null) return
        val current = _state.value
        val target = current.targetScore
        if (current.mode == HelperMode.AUTO_PLAY && target != null && score >= target) {
            _state.value = current.copy(
                mode = HelperMode.IDLE,
                currentScore = score,
                statusMessage = "목표 점수(${target}점) 달성으로 자동 정지"
            )
        } else {
            _state.value = current.copy(currentScore = score)
        }
    }

    fun tickTimerAndCheckStop(): Boolean {
        val deadline = timerDeadlineMs ?: return false
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0L) {
            timerDeadlineMs = null
            _state.value = _state.value.copy(
                mode = HelperMode.IDLE,
                remainingTimeMs = 0L,
                statusMessage = "설정한 실행 시간 종료로 자동 정지"
            )
            return true
        }
        _state.value = _state.value.copy(remainingTimeMs = remaining)
        return false
    }

    fun updateSolveResult(result: SolveResult?) {
        val current = _state.value
        val modeTag = if (result?.isCrisisMode == true) " [생존 우선]" else ""
        val calTag = if (current.isAutoCalibrated) " [자동보정]" else ""
        val msg = when {
            current.mode == HelperMode.IDLE -> current.statusMessage
            result == null -> "인식 대기 중..."
            else -> "${current.mode.name}$modeTag$calTag (${result.steps.size}수)"
        }
        _state.value = current.copy(lastResult = result, statusMessage = msg)
    }
}
