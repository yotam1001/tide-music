package tide.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path
import tide.Settings
import tide.SettingsStore

/** Settings in one JSON file. Changes show at once and reach the disk in order, newest winning. */
class SettingsStoreImpl(
    files: FileSystem,
    path: Path,
    scope: CoroutineScope,
    writer: CoroutineDispatcher = Dispatchers.Default,
) : SettingsStore {
    private val file = JsonFile(files, path, Settings.serializer(), salvage = true)
    private val current = MutableStateFlow((file.read() ?: Settings()).sane())
    override val settings: StateFlow<Settings> = current.asStateFlow()

    init {
        val saved = current.value
        scope.launch(writer) {
            var last = saved
            current.collect { if (it != last && file.write(it)) last = it }
        }
    }

    override fun update(change: (Settings) -> Settings) = current.update { change(it).sane() }
}

/** Keeps values from a damaged file or a future version inside what the players accept. */
private fun Settings.sane() = copy(
    audio = audio.copy(
        crossfadeSeconds = audio.crossfadeSeconds.coerceIn(0, 12),
        equalizerBands = List(10) { i -> audio.equalizerBands.getOrNull(i)?.takeIf { it.isFinite() }?.coerceIn(-12f, 12f) ?: 0f },
        speed = audio.speed.takeIf { it.isFinite() }?.coerceIn(0.25f, 3f) ?: 1f,
    ),
    cacheLimitMb = cacheLimitMb.coerceIn(0, 64 * 1024),
)
