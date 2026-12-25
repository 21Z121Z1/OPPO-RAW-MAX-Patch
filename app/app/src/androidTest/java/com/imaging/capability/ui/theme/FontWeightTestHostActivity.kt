package com.imaging.capability.ui.theme

import android.os.Bundle
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.CopyOnWriteArrayList

/** Test-only host activity (declared only in androidTest manifest). */
class FontWeightTestHostActivity : ComponentActivity() {
    val layoutHistory = CopyOnWriteArrayList<TextLayoutResult>()
    @Volatile var nativeTv: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SampleContent() }
    }

    @Composable
    private fun SampleContent() {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = SAMPLE_TEXT,
                style = CouiType.bodyM,
                onTextLayout = { layoutHistory.add(it) },
            )
            AndroidView(
                factory = { ctx ->
                    TextView(ctx).apply {
                        textSize = 16f
                        text = SAMPLE_TEXT
                        CouiFonts.styleNativeTextView(this, weight = 400, lineHeightSp = 24f)
                    }.also { nativeTv = it }
                },
            )
        }
    }

    companion object {
        const val SAMPLE_TEXT = "字体跟随 Typography 1234"
    }
}
