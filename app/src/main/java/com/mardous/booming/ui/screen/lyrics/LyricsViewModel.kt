package com.mardous.booming.ui.screen.lyrics

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.liveData
import androidx.lifecycle.viewModelScope
import com.mardous.booming.core.model.lyrics.LyricsViewSettings
import com.mardous.booming.core.model.lyrics.LyricsViewSettings.BackgroundEffect
import com.mardous.booming.core.model.lyrics.LyricsViewSettings.Key
import com.mardous.booming.data.local.lyrics.LyricsSyncOffsetStore
import com.mardous.booming.data.model.Song
import com.mardous.booming.data.model.lyrics.LyricsSource
import com.mardous.booming.data.model.lyrics.ParsedLyrics
import com.mardous.booming.data.model.lyrics.RawLyrics
import com.mardous.booming.data.remote.lyrics.LyricsProviderParams
import com.mardous.booming.data.remote.lyrics.api.LyricsProvider
import com.mardous.booming.data.repository.LyricsRepository
import com.mardous.booming.extensions.files.belongsTo
import com.mardous.booming.extensions.media.isArtistNameUnknown
import com.mardous.booming.extensions.utilities.sanitize
import com.mardous.booming.ui.theme.resolveAppFontFamily
import com.mardous.booming.ui.theme.resolveAppFontWeight
import com.mardous.booming.util.APP_FONT
import com.mardous.booming.util.AppFont
import com.mardous.booming.util.BOLD_UI_TEXT
import com.mardous.booming.util.FileTypeVerifier
import com.mardous.booming.util.FileUtil
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.mardous.booming.core.model.lyrics.LyricsViewSettings.Mode as LyricsViewMode

/**
 * @author Christians M. A. (mardous)
 */
class LyricsViewModel(
    application: Application,
    private val preferences: SharedPreferences,
    private val repository: LyricsRepository
) : AndroidViewModel(application), OnSharedPreferenceChangeListener {

    private val _lyricsUiState = MutableStateFlow<LyricsUiState>(LyricsUiState.Empty(-1))
    val lyricsUiState = _lyricsUiState.asStateFlow()

    private val syncOffsetStore = LyricsSyncOffsetStore(application)
    private var currentSongKey: String? = null

    private val _lyricsSyncOffsetMs = MutableStateFlow(0L)
    val lyricsSyncOffsetMs = _lyricsSyncOffsetMs.asStateFlow()

    private val _lyricsEditorUiState = MutableStateFlow<LyricsEditorUiState>(LyricsEditorUiState.Disposed)
    val lyricsEditorUiState = _lyricsEditorUiState.asStateFlow()

    private val _saveEvent = Channel<LyricsEditorResult>(Channel.BUFFERED)
    val saveEvent = _saveEvent.receiveAsFlow()

    private val _downloadEvent = Channel<RawLyrics.Remote>(Channel.BUFFERED)
    val downloadEvent = _downloadEvent.receiveAsFlow()

    private val _permissionRequestEvent = Channel<List<Uri>>(Channel.BUFFERED)
    val permissionRequestEvent = _permissionRequestEvent.receiveAsFlow()

    private val _playerLyricsViewSettings = MutableStateFlow(createViewSettings(LyricsViewMode.Player))
    val playerLyricsViewSettings = _playerLyricsViewSettings.asStateFlow()

    private val _fullLyricsViewSettings = MutableStateFlow(createViewSettings(LyricsViewMode.Full))
    val fullLyricsViewSettings = _fullLyricsViewSettings.asStateFlow()

    private var lyricsJob: Job? = null

    init {
        preferences.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onCleared() {
        lyricsJob?.cancel()
        preferences.unregisterOnSharedPreferenceChangeListener(this)
    }

    fun getSearchUrl(song: Song): String {
        val query = if (song.isArtistNameUnknown()) song.title
        else "${song.artistName} ${song.title}"
        return "https://lrclib.net/search/${Uri.encode(query)}"
    }

    fun loadEditorContent(song: Song) = viewModelScope.launch(IO) {
        _lyricsEditorUiState.value = LyricsEditorUiState.Visible(isLoading = true)
        val lyrics = getEditorLyricsBySources(song, LyricsSource.entries)
        _lyricsEditorUiState.value = LyricsEditorUiState.Visible(
            isLoading = false,
            lyrics = lyrics
        )
    }

    fun disposeEditorContent() = viewModelScope.launch(IO) {
        _lyricsEditorUiState.value = LyricsEditorUiState.Disposed
    }

    fun saveLyrics(song: Song, newLyrics: Map<LyricsSource, String>) = viewModelScope.launch(IO) {
        val uiState = _lyricsEditorUiState.updateAndGet {
            if (it is LyricsEditorUiState.Visible) {
                it.copy(isLoading = true)
            } else it
        }
        if (uiState is LyricsEditorUiState.Visible) {
            val event = when (val result = repository.saveLyrics(song, uiState.lyrics, newLyrics)) {
                null -> LyricsEditorResult.NoChanges
                else -> if (result) LyricsEditorResult.Success else LyricsEditorResult.Failed
            }

            _saveEvent.send(event)

            if (event == LyricsEditorResult.Success) {
                // Lyrics need to be updated to avoid unnecessary save operations
                val newLyrics = getEditorLyricsBySources(song, newLyrics.keys.toList())
                _lyricsEditorUiState.value = uiState.copy(isLoading = false, lyrics = newLyrics)

                // Update current song lyrics if necessary
                if (song.id == lyricsUiState.value.id) {
                    updateSong(song)
                }
            } else {
                _lyricsEditorUiState.value = uiState.copy(isLoading = false)
            }
        }
    }

    fun downloadLyrics(song: Song, title: String, artist: String, providers: List<LyricsProvider>) =
        viewModelScope.launch(IO) {
            val uiState = _lyricsEditorUiState.updateAndGet {
                if (it is LyricsEditorUiState.Visible) {
                    it.copy(isLoading = true)
                } else it
            }
            if (uiState is LyricsEditorUiState.Visible) {
                val providerParams = LyricsProviderParams(
                    providers = providers,
                    ignoreWifiSetting = true,
                    ignoreProviderSetting = true
                )
                val onlineLyrics = repository.downloadLyrics(song, title, artist, providerParams)
                if (onlineLyrics != null) {
                    _downloadEvent.send(onlineLyrics)
                } else {
                    _downloadEvent.send(RawLyrics.Remote())
                }
                _lyricsEditorUiState.value = uiState.copy(isLoading = false)
            }
        }

    fun preparePermissionRequest(song: Song) = viewModelScope.launch(IO) {
        _permissionRequestEvent.send(repository.writableUris(song))
    }

    fun deleteLyrics() = viewModelScope.launch(IO) {
        repository.deleteAllLyrics()
    }

    fun importCustomFont(context: Context, uri: Uri) = liveData(IO) {
        try {
            val defaultName = "custom_font_${System.currentTimeMillis()}.ttf"
            val fontsDir = FileUtil.fontsDirectory() ?: return@liveData
            val rawFileName = context.contentResolver.query(uri, null, null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex != -1) cursor.getString(nameIndex) else null
                    } else null
                } ?: defaultName

            // Sanitize the filename to prevent path traversal
            val fileName = File(rawFileName).name.sanitize()
                .ifBlank { defaultName }

            // 1. Initial extension check
            var isValid = fileName.lowercase().endsWith(".ttf") || fileName.lowercase().endsWith(".otf")

            // 2. Magic-byte check before choosing any destination path or writing
            if (isValid) {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    isValid = with(FileTypeVerifier) { input.isFontFile() }
                }
            }

            if (!isValid) {
                emit(false)
                return@liveData
            }

            // 3. Resolve destination and verify containment
            val outFile = File(fontsDir, fileName)
            if (!outFile.belongsTo(fontsDir)) {
                emit(false)
                return@liveData
            }

            // 4. Perform the actual import
            context.contentResolver.openInputStream(uri)?.use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            preferences.edit(commit = true) {
                putBoolean(Key.USE_CUSTOM_FONT, true)
                putString(Key.SELECTED_CUSTOM_FONT, outFile.absolutePath)
            }

            emit(outFile.length() > 0)
        } catch (e: Exception) {
            Log.e("LyricsViewModel", "Failed to import custom font", e)
            emit(false)
        }
    }

    fun nudgeLyricsOffset(deltaMs: Long) {
        val key = currentSongKey ?: return
        val next = LyricsSyncOffsetStore.clamp(_lyricsSyncOffsetMs.value + deltaMs)
        _lyricsSyncOffsetMs.value = syncOffsetStore.setOffset(key, next)
    }

    fun resetLyricsOffset() {
        val key = currentSongKey ?: return
        _lyricsSyncOffsetMs.value = syncOffsetStore.setOffset(key, 0L)
    }

    fun updateSong(song: Song) {
        lyricsJob?.cancel()
        currentSongKey = LyricsSyncOffsetStore.keyFor(song)
        _lyricsSyncOffsetMs.value = syncOffsetStore.getOffset(song)
        lyricsJob = viewModelScope.launch {
            if (song == Song.emptySong) {
                _lyricsUiState.value = LyricsUiState.Empty(song.id)
            } else {
                _lyricsUiState.value = LyricsUiState.Loading(song.id)

                val lyricsState = getBestLyrics(song)
                if (isActive) {
                    _lyricsUiState.value = lyricsState
                }
            }
        }
    }

    private suspend fun getEditorLyricsBySources(
        song: Song,
        sources: List<LyricsSource>
    ) = sources.associateWith { source ->
        when (source) {
            LyricsSource.Downloaded -> repository.storedLyrics(song, false)
            LyricsSource.Embedded -> repository.embeddedLyrics(song)
            LyricsSource.File -> repository.fileLyrics(song)
        }
    }

    /**
     * Enforces local lyrics priority:
     * 1. Embedded synced lyrics (short-circuits without reading sidecar files)
     * 2. Loose sidecar synced lyrics (.lrc / .srt / .ttml)
     * 3. Embedded plain (unsynced) lyrics
     * 4. Loose sidecar plain lyrics
     * Fallback: stored/downloaded lyrics (preserving existing online auto-fetch).
     */
    private suspend fun getBestLyrics(song: Song): LyricsUiState = withContext(IO) {
        var embeddedPlain: String? = null
        var filePlain: String? = null

        val embeddedRaw = repository.embeddedLyrics(song)
        if (embeddedRaw != null) {
            when (val parsed = repository.parseRawLyrics(song, embeddedRaw)) {
                is ParsedLyrics.Instrumental -> return@withContext LyricsUiState.Instrumental(song.id)
                is ParsedLyrics.Synced -> return@withContext LyricsUiState.Synced(song.id, parsed.lyrics)
                is ParsedLyrics.Plain -> embeddedPlain = parsed.lyrics
                is ParsedLyrics.Empty -> {
                    Log.d("LyricsViewModel", "No lyrics found for song ${song.data} in source Embedded")
                }
            }
        }

        val fileRaw = repository.fileLyrics(song)
        if (fileRaw != null) {
            when (val parsed = repository.parseRawLyrics(song, fileRaw)) {
                is ParsedLyrics.Instrumental -> return@withContext LyricsUiState.Instrumental(song.id)
                is ParsedLyrics.Synced -> return@withContext LyricsUiState.Synced(song.id, parsed.lyrics)
                is ParsedLyrics.Plain -> filePlain = parsed.lyrics
                is ParsedLyrics.Empty -> {
                    Log.d("LyricsViewModel", "No lyrics found for song ${song.data} in source File")
                }
            }
        }

        if (!embeddedPlain.isNullOrEmpty()) {
            return@withContext LyricsUiState.Plain(song.id, embeddedPlain)
        }
        if (!filePlain.isNullOrEmpty()) {
            return@withContext LyricsUiState.Plain(song.id, filePlain)
        }

        val storedRaw = repository.storedLyrics(song, true)
        if (storedRaw != null) {
            when (val parsed = repository.parseRawLyrics(song, storedRaw)) {
                is ParsedLyrics.Instrumental -> return@withContext LyricsUiState.Instrumental(song.id)
                is ParsedLyrics.Synced -> return@withContext LyricsUiState.Synced(song.id, parsed.lyrics)
                is ParsedLyrics.Plain -> if (parsed.lyrics.isNotEmpty()) {
                    return@withContext LyricsUiState.Plain(song.id, parsed.lyrics)
                }
                is ParsedLyrics.Empty -> {
                    Log.d("LyricsViewModel", "No lyrics found for song ${song.data} in source Downloaded")
                }
            }
        }

        return@withContext LyricsUiState.Empty(song.id)
    }

    private fun createViewSettings(mode: LyricsViewMode): LyricsViewSettings {
        val background: BackgroundEffect =
            if (!mode.isFull) {
                BackgroundEffect.None
            } else when (preferences.getString(Key.BACKGROUND_EFFECT, null)) {
                "gradient" -> BackgroundEffect.Gradient
                "blur" -> BackgroundEffect.Blur
                else -> BackgroundEffect.None
            }
        val enableSyllableLyrics = preferences.getBoolean(Key.ENABLE_SYLLABLE_LYRICS, false)
        val enableKaraokeStyle = preferences.getBoolean(Key.ENABLE_KARAOKE_STYLE, false)
        val progressiveColoring = preferences.getBoolean(Key.PROGRESSIVE_COLORING, false)
        val showTranslation = preferences.getBoolean(Key.SHOW_TRANSLATION, true)
        val showTransliteration = preferences.getBoolean(Key.SHOW_TRANSLITERATION, false)
        val resumeOnSeek = preferences.getBoolean(Key.RESUME_ON_SEEK, false)
        val blurEffect = !background.isNone && preferences.getBoolean(Key.BLUR_EFFECT, false)
        val shadowEffect = !background.isNone && preferences.getBoolean(Key.SHADOW_EFFECT, false)
        val appFont = preferences.getString(APP_FONT, AppFont.ROBOTO) ?: AppFont.ROBOTO
        val boldUi = preferences.getBoolean(BOLD_UI_TEXT, false)
        val appFontFamily = resolveAppFontFamily(appFont)
        val fontFamily: FontFamily = if (preferences.getBoolean(Key.USE_CUSTOM_FONT, false)) {
            try {
                preferences.getString(Key.SELECTED_CUSTOM_FONT, null)
                    ?.let { FontFamily(Typeface.createFromFile(it)) }
                    ?: appFontFamily
            } catch (_: Exception) {
                preferences.edit {
                    remove(Key.SELECTED_CUSTOM_FONT)
                }
                appFontFamily
            }
        } else {
            appFontFamily
        }
        val lineSpacing = preferences.getInt(Key.LINE_SPACING, 40)
        val syncedFontSize = if (mode == LyricsViewMode.Player) {
            preferences.getInt(Key.SYNCED_FONT_SIZE_PLAYER, 20)
        } else {
            preferences.getInt(Key.SYNCED_FONT_SIZE_FULL, 24)
        }
        val unsyncedFontSize = if (mode == LyricsViewMode.Player) {
            preferences.getInt(Key.UNSYNCED_FONT_SIZE_PLAYER, 16)
        } else {
            preferences.getInt(Key.UNSYNCED_FONT_SIZE_FULL, 20)
        }
        val syncedBoldFont = preferences.getBoolean(Key.SYNCED_BOLD_FONT, false)
        val syncedBaseWeight = if (syncedBoldFont) FontWeight.Bold else FontWeight.Normal
        val syncedStyle = TextStyle(
            fontFamily = fontFamily,
            fontSize = syncedFontSize.sp,
            fontWeight = resolveAppFontWeight(syncedBaseWeight, appFont, boldUi),
            lineHeight = (1f + (lineSpacing / 100f)).em
        )
        val unsyncedBoldFont = preferences.getBoolean(Key.UNSYNCED_BOLD_FONT, false)
        val unsyncedBaseWeight = if (unsyncedBoldFont) FontWeight.Bold else FontWeight.Normal
        val unsyncedStyle = TextStyle(
            fontFamily = fontFamily,
            fontSize = unsyncedFontSize.sp,
            fontWeight = resolveAppFontWeight(unsyncedBaseWeight, appFont, boldUi),
            lineHeight = (1f + (lineSpacing / 100f)).em
        )
        return LyricsViewSettings(
            mode = mode,
            isCenterCurrentLine = preferences.getBoolean(Key.CENTER_CURRENT_LINE, false),
            isCenterHorizontally = preferences.getBoolean(Key.CENTER_HORIZONTALLY, false),
            enableSyllableLyrics = enableSyllableLyrics,
            enableKaraokeStyle = enableKaraokeStyle,
            progressiveColoring = progressiveColoring,
            backgroundEffect = background,
            blurEffect = blurEffect,
            shadowEffect = shadowEffect,
            showTranslation = showTranslation,
            showTransliteration = showTransliteration,
            resumeOnSeek = resumeOnSeek,
            syncedStyle = syncedStyle,
            unsyncedStyle = unsyncedStyle,
            lineSpacing = ((lineSpacing / 2) + 8).coerceIn(8, 48)
        )
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            APP_FONT,
            BOLD_UI_TEXT,
            Key.ENABLE_SYLLABLE_LYRICS,
            Key.ENABLE_KARAOKE_STYLE,
            Key.CENTER_CURRENT_LINE,
            Key.CENTER_HORIZONTALLY,
            Key.USE_CUSTOM_FONT,
            Key.SELECTED_CUSTOM_FONT,
            Key.LINE_SPACING,
            Key.PROGRESSIVE_COLORING,
            Key.SHOW_TRANSLATION,
            Key.SHOW_TRANSLITERATION,
            Key.RESUME_ON_SEEK,
            Key.BACKGROUND_EFFECT,
            Key.BLUR_EFFECT,
            Key.SHADOW_EFFECT,
            Key.SYNCED_BOLD_FONT,
            Key.UNSYNCED_BOLD_FONT -> {
                _playerLyricsViewSettings.value = createViewSettings(LyricsViewMode.Player)
                _fullLyricsViewSettings.value = createViewSettings(LyricsViewMode.Full)
            }
            Key.SYNCED_FONT_SIZE_PLAYER,
            Key.UNSYNCED_FONT_SIZE_PLAYER -> {
                _playerLyricsViewSettings.value = createViewSettings(LyricsViewMode.Player)
            }
            Key.SYNCED_FONT_SIZE_FULL,
            Key.UNSYNCED_FONT_SIZE_FULL -> {
                _fullLyricsViewSettings.value = createViewSettings(LyricsViewMode.Full)
            }
        }
    }
}