package com.example.callrecorder

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/** حالات التطبيق التي تعرضها الواجهة. */
enum class RecState { IDLE, MONITORING, RECORDING_CALL, RECORDING_BLUETOOTH }

/**
 * حالة مشتركة بين الخدمة والواجهة (تعمل في نفس العملية).
 * postValue آمنة للاستدعاء من أي خيط.
 */
object RecordingState {
    private val _state = MutableLiveData(RecState.IDLE)
    val state: LiveData<RecState> = _state

    private val _message = MutableLiveData<String?>()
    val message: LiveData<String?> = _message

    fun setState(newState: RecState) {
        _state.postValue(newState)
    }

    fun postMessage(text: String) {
        _message.postValue(text)
    }

    /** تُستدعى من الخيط الرئيسي بعد عرض الرسالة. */
    fun consumeMessage() {
        _message.value = null
    }
}
