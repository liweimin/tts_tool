package com.liweimin.ttsreader.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.service.FloatingTriggerService

/**
 * 透明无感的中转授权页（独立 task + singleInstance）：
 * - 当手机锁屏导致系统切断 MediaProjection、用户解锁后主动轻点贴边小耳片时触发；
 * - 直接在微信 / ChatGPT 等当前应用上方弹出系统 1 秒「开始」确认窗，不会把主界面带到前台；
 * - 用户点「开始」后立即将新会话回传给 FloatingTriggerService 并自动进入框选，无动画退出。
 */
class ProjectionRenewActivity : ComponentActivity() {

    private var launched = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AppLogger.i(TAG, "In-place MediaProjection renewal granted; resuming capture.")
            FloatingTriggerService.renewAndCapture(applicationContext, result.resultCode, data)
        } else {
            AppLogger.i(TAG, "In-place MediaProjection renewal cancelled by user.")
            FloatingTriggerService.clearRenewInProgress()
        }
        finishSilently()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitionAnimations()
        if (!launched) {
            launched = true
            launchProjectionConsent()
        }
    }

    private fun launchProjectionConsent() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (manager == null) {
            FloatingTriggerService.clearRenewInProgress()
            finishSilently()
            return
        }
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        try {
            projectionLauncher.launch(captureIntent)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to launch MediaProjection renewal dialog", e)
            FloatingTriggerService.clearRenewInProgress()
            finishSilently()
        }
    }

    private fun finishSilently() {
        finish()
        disableTransitionAnimations()
    }

    private fun disableTransitionAnimations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val TAG = "ProjectionRenew"

        fun createIntent(context: Context): Intent {
            return Intent(context, ProjectionRenewActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
        }
    }
}
