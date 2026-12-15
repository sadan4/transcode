package zip.sadan.transcode.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.withStyle
import zip.sadan.transcode.fs.PosixPath

/**
 * Single-line path field that suggests a folder for the last typed segment via [complete]. A
 * completion that extends the text shows inline in grey; one that changes the typed segment shows
 * as a hint. Tab accepts either, Right arrow accepts the inline kind. [completionKey] recomputes
 * the suggestion when something other than the text changes it.
 */
@Composable
fun PathField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    complete: suspend (String) -> String?,
    modifier: Modifier = Modifier,
    completionKey: Any? = null,
    label: (@Composable () -> Unit)? = null,
    onEnter: (() -> Unit)? = null,
) {
    // The completed path with the text it was computed for; typing into the suggestion keeps the
    // rest of it showing.
    var suggestion by remember { mutableStateOf<Pair<String, String>?>(null) }
    val currentComplete by rememberUpdatedState(complete)
    LaunchedEffect(value.text, completionKey) {
        val text = value.text
        suggestion = currentComplete(text)?.let { text to it }
    }
    val completed =
        suggestion
            ?.takeIf { [base, full] ->
                value.selection.collapsed &&
                    value.selection.end == value.text.length &&
                    full != value.text &&
                    (
                        value.text == base ||
                            (value.text.startsWith(base) && full.startsWith(value.text))
                    )
            }?.second
    val inline = completed?.takeIf { it.startsWith(value.text) }
    val ghost =
        inline?.removePrefix(value.text) ?: completed?.let { "  → " + PosixPath.name(it) + "/" }
    val ghostColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        label = label,
        visualTransformation =
            if (ghost == null) VisualTransformation.None else GhostText(ghost, ghostColor),
        modifier =
            modifier.onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    it.key == Key.Enter && onEnter != null -> {
                        onEnter()
                        true
                    }

                    completed != null &&
                        (it.key == Key.Tab || (it.key == Key.DirectionRight && inline != null)) -> {
                        onValueChange(TextFieldValue(completed, TextRange(completed.length)))
                        true
                    }

                    else -> {
                        false
                    }
                }
            },
    )
}

/** Shows [ghost] after the typed text in [color]; the cursor cannot move into it. */
private class GhostText(
    private val ghost: String,
    private val color: Color,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val shown =
            buildAnnotatedString {
                append(text)
                withStyle(SpanStyle(color = color)) { append(ghost) }
            }
        return TransformedText(
            shown,
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int) = offset

                override fun transformedToOriginal(offset: Int) = offset.coerceAtMost(text.length)
            },
        )
    }
}
