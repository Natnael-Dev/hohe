package app.hohe.keyboard.ime.panels

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hohe.keyboard.BuildConfig
import app.hohe.keyboard.R
import app.hohe.keyboard.core.theme.KeyboardTheme
import app.hohe.keyboard.ime.gif.GiphyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val PREFS = "hohe_gif"
private const val KEY_CONSENT = "consent"
private const val SEARCH_DEBOUNCE_MS = 350L

private fun Int.c() = Color(this)

/**
 * GIF tab inside the emoji panel. Off until the user opts in, because search words are sent to
 * GIPHY. Without a key in local.properties it shows a notice and makes no request.
 */
@Composable
fun GifTab(
    theme: KeyboardTheme,
    cb: PanelCallbacks,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var consented by remember { mutableStateOf(prefs.getBoolean(KEY_CONSENT, false)) }
    val apiKey = BuildConfig.GIPHY_API_KEY
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        when {
            apiKey.isBlank() -> Notice(theme, stringResourceText(context, R.string.gif_no_key))
            !consented ->
                ConsentCard(theme) {
                    prefs.edit().putBoolean(KEY_CONSENT, true).apply()
                    consented = true
                }
            else -> GifSearch(theme, apiKey, cb)
        }
    }
}

@Composable
private fun ConsentCard(
    theme: KeyboardTheme,
    onOn: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResourceText(LocalContext.current, R.string.gif_consent),
            color = theme.text.c(),
            fontSize = 14.sp,
            modifier = Modifier.fillMaxWidth().padding(8.dp),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 8.dp)
                .background(theme.accent.c(), RoundedCornerShape(10.dp))
                .clickable(onClick = onOn),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResourceText(LocalContext.current, R.string.gif_turn_on),
                color = theme.fnText.c(),
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun Notice(
    theme: KeyboardTheme,
    message: String,
) {
    Box(Modifier.fillMaxSize().padding(12.dp), contentAlignment = Alignment.Center) {
        Text(message, color = theme.hint.c(), fontSize = 14.sp)
    }
}

@Composable
private fun GifSearch(
    theme: KeyboardTheme,
    apiKey: String,
    cb: PanelCallbacks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<GiphyClient.Hit>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(query) {
        if (query.isBlank()) {
            results = emptyList()
            status = null
            return@LaunchedEffect
        }
        delay(SEARCH_DEBOUNCE_MS)
        val found = runCatching { withContext(Dispatchers.IO) { GiphyClient.search(apiKey, query) } }
        found
            .onSuccess {
                results = it
                status = if (it.isEmpty()) stringResourceText(context, R.string.gif_no_results) else null
            }.onFailure {
                results = emptyList()
                status = stringResourceText(context, R.string.gif_failed)
            }
    }

    Column(Modifier.fillMaxSize()) {
        Text(
            if (query.isEmpty()) stringResourceText(context, R.string.gif_search_hint) else query,
            color = theme.text.c(),
            fontSize = 15.sp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        )
        EmojiSearchKeys(theme) { key ->
            query =
                when (key) {
                    "⌫" -> query.dropLast(1)
                    "␣" -> if (query.isEmpty() || query.endsWith(" ")) query else "$query "
                    else -> query + key
                }
        }
        status?.let { Notice(theme, it) }
        LazyVerticalGrid(GridCells.Fixed(3), Modifier.weight(1f).fillMaxWidth()) {
            items(results, key = { it.id }) { hit ->
                GifThumb(hit, theme) {
                    scope.launch {
                        val file = runCatching { withContext(Dispatchers.IO) { saveGif(context, hit) } }
                        file
                            .onSuccess { cb.onGif(it) }
                            .onFailure { status = stringResourceText(context, R.string.gif_failed) }
                    }
                }
            }
        }
    }
}

@Composable
private fun GifThumb(
    hit: GiphyClient.Hit,
    theme: KeyboardTheme,
    onClick: () -> Unit,
) {
    val bitmap by produceState<ImageBitmap?>(null, hit.stillUrl) {
        value =
            withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = GiphyClient.fetch(hit.stillUrl)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
    }
    Box(
        Modifier
            .height(96.dp)
            .padding(3.dp)
            .background(theme.key.c(), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .semantics { contentDescription = "GIF" },
        contentAlignment = Alignment.Center,
    ) {
        bitmap?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().padding(0.dp),
            )
        }
    }
}

/** Saves the GIF under the app cache, where the GIF FileProvider can share it. */
private fun saveGif(
    context: Context,
    hit: GiphyClient.Hit,
): File {
    val dir = File(context.cacheDir, "gifs").apply { mkdirs() }
    val name = hit.id.filter { it.isLetterOrDigit() }.ifEmpty { "gif" }
    val file = File(dir, "$name.gif")
    file.writeBytes(GiphyClient.fetch(hit.gifUrl))
    return file
}

private fun stringResourceText(
    context: Context,
    id: Int,
): String = context.getString(id)
