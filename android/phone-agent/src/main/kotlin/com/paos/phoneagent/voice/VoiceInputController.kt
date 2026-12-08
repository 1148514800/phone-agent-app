package com.paos.phoneagent.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class VoiceRecognitionBackend {
    ON_DEVICE,
    ONLINE_SERVICE,
    UNAVAILABLE
}

enum class VoiceInputPhase {
    IDLE,
    LISTENING,
    PROCESSING
}

enum class VoiceNoticeCode {
    PERMISSION_DENIED,
    SERVICE_UNAVAILABLE,
    RECOGNITION_ERROR,
    NO_SPEECH_MATCH
}

data class VoiceInputUiState(
    val phase: VoiceInputPhase = VoiceInputPhase.IDLE,
    val backend: VoiceRecognitionBackend = VoiceRecognitionBackend.UNAVAILABLE,
    val partialTranscript: String = "",
    val pendingOnlineConsent: Boolean = false,
    val noticeCode: VoiceNoticeCode? = null
) {
    val isActive: Boolean get() = phase != VoiceInputPhase.IDLE
}

/**
 * Pluggable speech recognition engine interface enabling clean Android SpeechRecognizer integration
 * and deterministic automated testing (Phase 3.4 Section 7).
 */
interface SpeechRecognitionEngine {
    fun detectBackend(): VoiceRecognitionBackend
    fun startListening(
        languageTag: String,
        preferOnDevice: Boolean,
        onReady: () -> Unit,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (VoiceNoticeCode) -> Unit
    )
    fun stopListening()
    fun cancel()
    fun release()
}

/**
 * Android system [SpeechRecognizer] implementation:
 * - Prefers on-device recognition when available (API 31+ `isOnDeviceRecognitionAvailable`).
 * - Never saves raw audio files.
 * - Never listens in the background; starts strictly on explicit user tap.
 */
class AndroidSpeechRecognitionEngine(
    private val context: Context
) : SpeechRecognitionEngine {
    private var recognizer: SpeechRecognizer? = null

    override fun detectBackend(): VoiceRecognitionBackend {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx) }.getOrDefault(false)) {
                return VoiceRecognitionBackend.ON_DEVICE
            }
        }
        return if (runCatching { SpeechRecognizer.isRecognitionAvailable(appCtx) }.getOrDefault(false)) {
            VoiceRecognitionBackend.ONLINE_SERVICE
        } else {
            VoiceRecognitionBackend.UNAVAILABLE
        }
    }

    override fun startListening(
        languageTag: String,
        preferOnDevice: Boolean,
        onReady: () -> Unit,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (VoiceNoticeCode) -> Unit
    ) {
        release()
        val appCtx = context.applicationContext
        val created = try {
            if (preferOnDevice) {
                // Phase 3.5 Section 2.3: NEVER silently fall back to online recognition when user only authorized on-device!
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx)
                ) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx)
                } else {
                    onError(VoiceNoticeCode.SERVICE_UNAVAILABLE)
                    return
                }
            } else if (SpeechRecognizer.isRecognitionAvailable(appCtx)) {
                SpeechRecognizer.createSpeechRecognizer(appCtx)
            } else {
                onError(VoiceNoticeCode.SERVICE_UNAVAILABLE)
                return
            }
        } catch (_: Exception) {
            onError(VoiceNoticeCode.SERVICE_UNAVAILABLE)
            return
        }

        recognizer = created
        created.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = onReady()
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onPartialResults(partialResults: Bundle?) {
                val best = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!best.isNullOrBlank()) {
                    onPartial(best)
                }
            }

            override fun onResults(results: Bundle?) {
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                if (best.isNullOrEmpty()) {
                    onError(VoiceNoticeCode.NO_SPEECH_MATCH)
                } else {
                    onFinalResult(best)
                }
            }

            override fun onError(error: Int) {
                val code = when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> VoiceNoticeCode.PERMISSION_DENIED
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceNoticeCode.NO_SPEECH_MATCH
                    else -> VoiceNoticeCode.RECOGNITION_ERROR
                }
                onError(code)
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            if (preferOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }
        try {
            created.startListening(intent)
        } catch (_: Exception) {
            onError(VoiceNoticeCode.RECOGNITION_ERROR)
        }
    }

    override fun stopListening() {
        runCatching { recognizer?.stopListening() }
    }

    override fun cancel() {
        runCatching { recognizer?.cancel() }
    }

    override fun release() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }
}

/**
 * Stateful Voice Input coordinator enforcing Phase 3.4 Section 7 privacy & UX rules:
 * - Starts strictly on user tap (never background listening).
 * - Prefers on-device recognition; requires explicit user consent before invoking an online speech service.
 * - Populates transcript ONLY into the editable composer input (NEVER auto-submits tasks!).
 * - Gracefully degrades to text input when speech recognition is unavailable or permission is denied.
 */
class VoiceInputController(
    private val engine: SpeechRecognitionEngine,
    private val onTranscriptReady: (String) -> Unit
) {
    private val _state = MutableStateFlow(VoiceInputUiState(backend = engine.detectBackend()))
    val state: StateFlow<VoiceInputUiState> = _state.asStateFlow()

    private var onlineServiceConsented: Boolean = false
    private var pendingLanguageTag: String = Locale.getDefault().toLanguageTag()
    private val sessionGeneration = AtomicLong(0L)

    fun refreshAvailability() {
        _state.value = _state.value.copy(backend = engine.detectBackend())
    }

    /**
     * Called AFTER RECORD_AUDIO permission has been granted and user tapped the microphone button.
     */
    fun onMicrophoneClickedWithPermission(languageTag: String) {
        if (_state.value.isActive) {
            cancel()
            return
        }
        pendingLanguageTag = languageTag
        val backend = engine.detectBackend()
        when (backend) {
            VoiceRecognitionBackend.UNAVAILABLE -> {
                _state.value = VoiceInputUiState(
                    phase = VoiceInputPhase.IDLE,
                    backend = backend,
                    noticeCode = VoiceNoticeCode.SERVICE_UNAVAILABLE
                )
            }
            VoiceRecognitionBackend.ONLINE_SERVICE -> {
                if (!onlineServiceConsented) {
                    _state.value = VoiceInputUiState(
                        phase = VoiceInputPhase.IDLE,
                        backend = backend,
                        pendingOnlineConsent = true
                    )
                } else {
                    beginRecognition(languageTag, preferOnDevice = false, backend = backend)
                }
            }
            VoiceRecognitionBackend.ON_DEVICE -> {
                beginRecognition(languageTag, preferOnDevice = true, backend = backend)
            }
        }
    }

    fun resolveOnlineConsent(agreed: Boolean) {
        val backend = _state.value.backend
        if (!agreed) {
            _state.value = _state.value.copy(pendingOnlineConsent = false, noticeCode = null)
            return
        }
        onlineServiceConsented = true
        _state.value = _state.value.copy(pendingOnlineConsent = false)
        beginRecognition(pendingLanguageTag, preferOnDevice = false, backend = backend)
    }

    fun onPermissionDenied() {
        sessionGeneration.incrementAndGet()
        engine.cancel()
        _state.value = _state.value.copy(
            phase = VoiceInputPhase.IDLE,
            partialTranscript = "",
            pendingOnlineConsent = false,
            noticeCode = VoiceNoticeCode.PERMISSION_DENIED
        )
    }

    fun clearNotice() {
        _state.value = _state.value.copy(noticeCode = null)
    }

    fun stopAndFinish() {
        if (!_state.value.isActive) return
        _state.value = _state.value.copy(phase = VoiceInputPhase.PROCESSING)
        engine.stopListening()
    }

    /**
     * Immediately cancels active recording/recognition and invalidates the current session generation
     * so any late asynchronous callbacks from the speech engine are dropped without touching the composer.
     */
    fun cancel() {
        sessionGeneration.incrementAndGet()
        engine.cancel()
        _state.value = _state.value.copy(
            phase = VoiceInputPhase.IDLE,
            partialTranscript = "",
            pendingOnlineConsent = false,
            noticeCode = null
        )
    }

    fun release() {
        sessionGeneration.incrementAndGet()
        engine.release()
    }

    private fun beginRecognition(languageTag: String, preferOnDevice: Boolean, backend: VoiceRecognitionBackend) {
        if (!preferOnDevice && !onlineServiceConsented) {
            _state.value = VoiceInputUiState(
                phase = VoiceInputPhase.IDLE,
                backend = VoiceRecognitionBackend.ONLINE_SERVICE,
                pendingOnlineConsent = true
            )
            return
        }
        val myGen = sessionGeneration.incrementAndGet()
        _state.value = VoiceInputUiState(
            phase = VoiceInputPhase.LISTENING,
            backend = backend,
            partialTranscript = "",
            pendingOnlineConsent = false,
            noticeCode = null
        )
        engine.startListening(
            languageTag = languageTag,
            preferOnDevice = preferOnDevice,
            onReady = {
                if (sessionGeneration.get() != myGen || !_state.value.isActive) return@startListening
                _state.value = _state.value.copy(phase = VoiceInputPhase.LISTENING)
            },
            onPartial = { partial ->
                if (sessionGeneration.get() != myGen || !_state.value.isActive) return@startListening
                _state.value = _state.value.copy(partialTranscript = partial)
            },
            onFinalResult = { finalText ->
                if (sessionGeneration.get() != myGen || !_state.value.isActive) return@startListening
                sessionGeneration.incrementAndGet()
                _state.value = _state.value.copy(
                    phase = VoiceInputPhase.IDLE,
                    partialTranscript = "",
                    noticeCode = null
                )
                // Strictly fill input box for user review & confirmation — NEVER auto-send!
                onTranscriptReady(finalText)
            },
            onError = { errCode ->
                if (sessionGeneration.get() != myGen || !_state.value.isActive) return@startListening
                sessionGeneration.incrementAndGet()
                if (preferOnDevice && errCode == VoiceNoticeCode.SERVICE_UNAVAILABLE) {
                    // On-device unavailable at runtime: NEVER auto-switch to online; re-detect & report cleanly.
                    val latestBackend = engine.detectBackend()
                    _state.value = _state.value.copy(
                        phase = VoiceInputPhase.IDLE,
                        backend = latestBackend,
                        partialTranscript = "",
                        pendingOnlineConsent = false,
                        noticeCode = VoiceNoticeCode.SERVICE_UNAVAILABLE
                    )
                    return@startListening
                }
                _state.value = _state.value.copy(
                    phase = VoiceInputPhase.IDLE,
                    partialTranscript = "",
                    noticeCode = errCode
                )
            }
        )
    }
}
