package com.fakeclaude

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

class PrivateRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: Callback?) {
        callback?.error(SpeechRecognizer.ERROR_CLIENT)
    }
    override fun onCancel(callback: Callback?) {}
    override fun onStopListening(callback: Callback?) {}
}
