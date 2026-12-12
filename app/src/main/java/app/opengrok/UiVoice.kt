package app.opengrok

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Lightweight native voice-to-text trigger for composers.
 * Uses Android's built-in speech recognition sheet (no extra SDK or microphone boilerplate).
 */
@Composable
fun VoiceInputButton(
    onText: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** v0.9.0: start listening as soon as this is true (the Quick Settings tile). */
    autoStart: Boolean = false,
    onAutoStarted: () -> Unit = {}
) {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrBlank()) {
                onText(spoken)
            }
        }
    }

    fun start() {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    // v0.7.0 (F23): EXTRA_LANGUAGE is a BCP-47 *string*; a Locale object was ignored.
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "直接说出你的任务，Bix 帮你转文字…")
                }
                // Resolvable only with the <queries> entry in the manifest on Android 11+.
                val available = intent.resolveActivity(ctx.packageManager) != null
                val failure = if (!available) "missing" else try {
                    launcher.launch(intent)
                    null
                } catch (_: ActivityNotFoundException) {
                    "missing"
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
                when (failure) {
                    null -> {}
                    "missing" -> Toast.makeText(ctx, "Bix 没找到语音识别服务:请安装或启用系统的语音输入(如 Google 语音服务)", Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(ctx, "语音输入启动失败:$failure", Toast.LENGTH_SHORT).show()
                }
            }
    androidx.compose.runtime.LaunchedEffect(autoStart) {
        if (autoStart) {
            onAutoStarted()
            kotlinx.coroutines.delay(250)
            start()
        }
    }

    Box(
        modifier = modifier
            .size(44.dp)
            .hivePress { start() }
            .clip(androidx.compose.foundation.shape.CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(Ic.Mic, "语音输入", tint = HiveColors.ink2, modifier = Modifier.size(22.dp))
    }
}
