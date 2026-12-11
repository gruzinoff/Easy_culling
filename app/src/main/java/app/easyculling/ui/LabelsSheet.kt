package app.easyculling.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.easyculling.data.Photo

/** How many of the target photos carry a label. */
enum class TagState { NONE, SOME, ALL }

fun tagState(photos: List<Photo>, tag: String): TagState {
    if (photos.isEmpty()) return TagState.NONE
    val n = photos.count { tag in it.tagList }
    return when (n) {
        0 -> TagState.NONE
        photos.size -> TagState.ALL
        else -> TagState.SOME
    }
}

/**
 * Labels for one photo or many: the session's labels (tap to add/remove), labels used in earlier
 * sessions as suggestions, a field to create a new one, and the 5 colour labels.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LabelsSheet(
    photos: List<Photo>,
    sessionLabels: List<String>,
    suggestions: List<String>,
    onToggle: (tag: String, add: Boolean) -> Unit,
    onColor: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    fun create() {
        val t = text.trim()
        if (t.isNotEmpty()) onToggle(t, true)
        text = ""
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp),
        ) {
            Text(
                if (photos.size == 1) "Labels" else "Labels for ${photos.size} photos",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            if (sessionLabels.isEmpty()) {
                Text("No labels in this session yet. Create one below.", color = Color.Gray, fontSize = 13.sp)
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    sessionLabels.forEach { tag ->
                        val st = tagState(photos, tag)
                        LabelChoice(tag, st) { onToggle(tag, st != TagState.ALL) }
                    }
                }
                if (photos.size > 1) {
                    Text(
                        "Tap to add to all selected photos; tap a fully applied label to remove it from all.",
                        color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("New label") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { create() }),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { create() }, enabled = text.isNotBlank()) { Icon(Icons.Filled.Add, "Add label") }
            }

            val other = suggestions.filter { it !in sessionLabels }.take(20)
            if (other.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text("From earlier sessions", style = MaterialTheme.typography.titleSmall, color = Color.Gray)
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    other.forEach { tag ->
                        Text(
                            "+ $tag",
                            color = Color.LightGray, fontSize = 14.sp,
                            modifier = Modifier
                                .border(1.dp, Color.Gray, RoundedCornerShape(16.dp))
                                .clickable { onToggle(tag, true) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Text("Colour label", style = MaterialTheme.typography.titleSmall, color = Color.Gray)
            Spacer(Modifier.height(8.dp))
            val common = photos.map { it.label }.distinct().singleOrNull() ?: -1
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                for (id in 1..5) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .background(LabelColors[id - 1], CircleShape)
                            .border(if (common == id) 3.dp else 0.dp, Color.White, CircleShape)
                            .clickable { onColor(if (common == id) 0 else id) },
                    )
                }
                IconButton(onClick = { onColor(0) }, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Filled.Block, "No colour label", tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun LabelChoice(tag: String, state: TagState, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .background(if (state == TagState.ALL) Accent.copy(alpha = 0.25f) else Color.Transparent, shape)
            .border(1.5.dp, if (state == TagState.NONE) Color.Gray else Accent, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state) {
            TagState.ALL -> Icon(Icons.Filled.Check, null, tint = Accent, modifier = Modifier.size(16.dp))
            TagState.SOME -> Icon(Icons.Filled.Remove, "On some photos", tint = Accent, modifier = Modifier.size(16.dp))
            TagState.NONE -> {}
        }
        if (state != TagState.NONE) Spacer(Modifier.width(4.dp))
        Text(tag, fontSize = 14.sp, color = if (state == TagState.NONE) Color.LightGray else Color.White)
    }
}

/** A photo's labels as chips: semi-transparent fill, solid outline. Tap removes (when [onRemove] set). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagChips(tags: List<String>, modifier: Modifier = Modifier, onRemove: ((String) -> Unit)? = null) {
    if (tags.isEmpty()) return
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tags.forEach { t ->
            val shape = RoundedCornerShape(14.dp)
            Text(
                t,
                color = Color.White, fontSize = 13.sp,
                modifier = Modifier
                    .background(Color.White.copy(alpha = 0.18f), shape)
                    .border(1.dp, Color.White, shape)
                    .let { m -> if (onRemove != null) m.clickable { onRemove(t) } else m }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}
