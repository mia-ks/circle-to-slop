package com.example.engine

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import com.example.data.OcrScriptMode
import com.example.data.SupportedTargetLanguages
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.text.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

data class RecognizedTextWord(
    val globalIndex: Int,
    val lineIndex: Int,
    val blockId: Int,
    val text: String,
    val boundingBox: Rect
)

data class RecognizedTextLine(
    val text: String,
    val boundingBox: Rect,
    val lineIndex: Int = 0,
    val blockId: Int = 0,
    val words: List<RecognizedTextWord> = emptyList()
)

data class InlineTextBlock(
    val id: Int,
    val text: String,
    val boundingBox: Rect,
    val lineCount: Int,
    val averageLineHeightPx: Float,
    val detectedLanguageCode: String?,
    val backgroundColorArgb: Int,
    val foregroundColorArgb: Int,
    val sourceLines: List<String> = emptyList(),
    val tiltZDeg: Float = 0f,
    val tiltXDeg: Float = 0f,
    val tiltYDeg: Float = 0f,
    val quadWidthPx: Float = 0f,
    val quadHeightPx: Float = 0f
)

data class ScreenOcrAnalysis(
    val lines: List<RecognizedTextLine> = emptyList(),
    val words: List<RecognizedTextWord> = emptyList(),
    val blocks: List<InlineTextBlock> = emptyList(),
    val dominantLanguageCode: String? = null
)

sealed interface InlineBlockStatus {
    data object Translating : InlineBlockStatus
    data class Translated(val text: String, val sourceLangName: String) : InlineBlockStatus
    data object SameLanguage : InlineBlockStatus
    data class Error(val message: String) : InlineBlockStatus
}

data class InlineScreenTranslationState(
    val targetLangCode: String = "en",
    val isDownloadingPacks: Boolean = false,
    val missingPacksLabel: String = "",
    val downloadProgress: Float = 0f,
    val isTranslating: Boolean = false,
    val blockStates: Map<Int, InlineBlockStatus> = emptyMap(),
    val errorMessage: String? = null
)

data class OcrRegionResult(
    val extractedText: String,
    val lineCount: Int,
    val detectedLanguageCode: String?,
    val detectedLanguageName: String?
)

enum class ModelPackStatus {
    NOT_DOWNLOADED,
    DOWNLOADING,
    DOWNLOADED,
    ERROR
}

sealed interface TranslationState {
    data object Idle : TranslationState
    data class DownloadingModel(
        val languagePairLabel: String,
        val missingPacksLabel: String,
        val engineLabel: String = "Google ML Kit Offline",
        val progress: Float = 0f
    ) : TranslationState
    data object Translating : TranslationState
    data class Success(val translatedText: String, val sourceLangName: String, val targetLangName: String) : TranslationState
    data class SameLanguage(val languageName: String) : TranslationState
    data class Error(
        val message: String,
        val canFallbackToGoogleTranslate: Boolean = true
    ) : TranslationState
}

object OcrAndLensEngine {
    private const val TAG = "OcrAndLensEngine"

    private val languageIdentifier by lazy {
        LanguageIdentification.getClient()
    }

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeDownloads = ConcurrentHashMap<String, Deferred<Result<Unit>>>()
    private val liveTranslationCache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 400
    }

    internal fun buildTranslationCacheKey(sourceLang: String, targetLang: String, text: String): String =
        "$sourceLang|$targetLang|${text.trim()}"

    internal fun getCachedTranslation(sourceLang: String, targetLang: String, text: String): String? =
        synchronized(liveTranslationCache) {
            liveTranslationCache[buildTranslationCacheKey(sourceLang, targetLang, text)]
        }

    internal fun putCachedTranslation(sourceLang: String, targetLang: String, text: String, translated: String) {
        if (translated.isBlank()) return
        synchronized(liveTranslationCache) {
            liveTranslationCache[buildTranslationCacheKey(sourceLang, targetLang, text)] = translated
        }
    }

    fun clearLiveTranslationCache() {
        synchronized(liveTranslationCache) {
            liveTranslationCache.clear()
        }
    }

    private val _packStatusFlow = MutableStateFlow<Map<String, ModelPackStatus>>(
        SupportedTargetLanguages.associate { it.code to ModelPackStatus.NOT_DOWNLOADED }
    )
    val packStatusFlow: StateFlow<Map<String, ModelPackStatus>> = _packStatusFlow.asStateFlow()

    private val _packErrorFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val packErrorFlow: StateFlow<Map<String, String>> = _packErrorFlow.asStateFlow()

    private val _packProgressFlow = MutableStateFlow<Map<String, Float>>(emptyMap())
    val packProgressFlow: StateFlow<Map<String, Float>> = _packProgressFlow.asStateFlow()

    fun prewarmLatin(context: Context) {
        try {
            com.google.mlkit.common.sdkinternal.MlKitContext.initializeIfNeeded(context.applicationContext)
            languageIdentifier
            refreshDownloadedPacksAsync()
            MoEOcrRouter.prewarmLatinOnly(context.applicationContext)
        } catch (e: Throwable) {
            Log.w(TAG, "ML Kit Latin prewarm skipped: ${e.message}")
        }
    }

    fun prewarmMoEOnInvoke(context: Context, delayMs: Long = 0L) {
        try {
            com.google.mlkit.common.sdkinternal.MlKitContext.initializeIfNeeded(context.applicationContext)
            MoEOcrRouter.prewarmMoEOnInvoke(context.applicationContext, delayMs)
        } catch (e: Throwable) {
            Log.w(TAG, "MoE invoke prewarm skipped: ${e.message}")
        }
    }

    suspend fun awaitLatinWarmup(context: Context) {
        try {
            com.google.mlkit.common.sdkinternal.MlKitContext.initializeIfNeeded(context.applicationContext)
            MoEOcrRouter.awaitLatinWarmup(context.applicationContext)
        } catch (e: Throwable) {
            Log.w(TAG, "Latin await warmup skipped: ${e.message}")
        }
    }

    suspend fun awaitMoEWarmup(context: Context, delayMs: Long = 0L) {
        try {
            com.google.mlkit.common.sdkinternal.MlKitContext.initializeIfNeeded(context.applicationContext)
            MoEOcrRouter.awaitMoEWarmup(context.applicationContext, delayMs)
        } catch (e: Throwable) {
            Log.w(TAG, "MoE await warmup skipped: ${e.message}")
        }
    }

    fun prewarm(context: Context) {
        prewarmLatin(context)
    }

    fun refreshDownloadedPacksAsync() {
        engineScope.launch {
            refreshDownloadedPacks()
        }
    }

    suspend fun refreshDownloadedPacks() = withContext(Dispatchers.IO) {
        try {
            val modelManager = RemoteModelManager.getInstance()
            val downloaded = modelManager.getDownloadedModels(TranslateRemoteModel::class.java).awaitTask()
            val downloadedCodes = downloaded.map { it.language.lowercase(Locale.ROOT) }.toSet()

            _packStatusFlow.update { current ->
                val allKeys = (SupportedTargetLanguages.map { it.code } + downloadedCodes + current.keys).toSet()
                allKeys.associateWith { code ->
                    val existing = current[code]
                    when {
                        code in downloadedCodes -> ModelPackStatus.DOWNLOADED
                        existing == ModelPackStatus.DOWNLOADING -> ModelPackStatus.DOWNLOADING
                        existing == ModelPackStatus.ERROR -> ModelPackStatus.ERROR
                        else -> ModelPackStatus.NOT_DOWNLOADED
                    }
                }
            }
            _packProgressFlow.update { cur ->
                val next = cur.toMutableMap()
                downloadedCodes.forEach { next[it] = 1f }
                next
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query downloaded ML Kit packs: ${e.message}")
        }
    }

    fun startPackDownload(langCode: String) {
        engineScope.launch {
            ensureLanguagePackDownloaded(langCode)
        }
    }

    suspend fun ensureLanguagePackDownloaded(langCode: String): Result<Unit> {
        val mlTag = resolveMlKitTag(langCode)
            ?: return Result.failure(IllegalArgumentException("Unsupported ML Kit language: $langCode"))

        val modelManager = try {
            RemoteModelManager.getInstance()
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "ML Kit model manager unavailable"
            _packStatusFlow.update { it + (mlTag to ModelPackStatus.ERROR) }
            _packErrorFlow.update { it + (mlTag to msg) }
            _packProgressFlow.update { it - mlTag }
            return Result.failure(e)
        }

        val model = TranslateRemoteModel.Builder(mlTag).build()
        val alreadyDownloaded = try {
            modelManager.isModelDownloaded(model).awaitTask()
        } catch (_: Exception) {
            false
        }
        if (alreadyDownloaded) {
            _packStatusFlow.update { it + (mlTag to ModelPackStatus.DOWNLOADED) }
            _packErrorFlow.update { it - mlTag }
            _packProgressFlow.update { it + (mlTag to 1f) }
            return Result.success(Unit)
        }

        // Reuse any already-running download for this language even across overlay open/close
        val existingDeferred = activeDownloads[mlTag]
        if (existingDeferred != null && existingDeferred.isActive) {
            return existingDeferred.await()
        }

        val deferred = engineScope.async {
            _packStatusFlow.update { it + (mlTag to ModelPackStatus.DOWNLOADING) }
            _packErrorFlow.update { it - mlTag }
            _packProgressFlow.update { it + (mlTag to 0.06f) }

            val ticker = launch {
                val startMs = System.currentTimeMillis()
                while (isActive) {
                    delay(220L)
                    val elapsedSec = (System.currentTimeMillis() - startMs) / 1000.0
                    val est = (0.06 + (1.0 - exp(-elapsedSec / 3.4)) * 0.86)
                        .toFloat()
                        .coerceIn(0.06f, 0.92f)
                    _packProgressFlow.update { cur ->
                        cur + (mlTag to max(cur[mlTag] ?: 0f, est))
                    }
                }
            }

            try {
                val conditions = DownloadConditions.Builder().build()
                modelManager.download(model, conditions).awaitTask()
                _packStatusFlow.update { it + (mlTag to ModelPackStatus.DOWNLOADED) }
                _packErrorFlow.update { it - mlTag }
                _packProgressFlow.update { it + (mlTag to 1f) }
                Result.success(Unit)
            } catch (e: Exception) {
                Log.e(TAG, "Failed downloading ML Kit pack for $mlTag", e)
                val friendly = e.localizedMessage ?: "Download failed (check internet or Google Play Services)"
                _packStatusFlow.update { it + (mlTag to ModelPackStatus.ERROR) }
                _packErrorFlow.update { it + (mlTag to friendly) }
                _packProgressFlow.update { it - mlTag }
                Result.failure(e)
            } finally {
                ticker.cancel()
                activeDownloads.remove(mlTag)
            }
        }
        activeDownloads[mlTag] = deferred
        return deferred.await()
    }

    fun deleteLanguagePack(langCode: String) {
        val mlTag = resolveMlKitTag(langCode) ?: return
        engineScope.launch {
            try {
                val model = TranslateRemoteModel.Builder(mlTag).build()
                RemoteModelManager.getInstance().deleteDownloadedModel(model).awaitTask()
                _packStatusFlow.update { it + (mlTag to ModelPackStatus.NOT_DOWNLOADED) }
                _packErrorFlow.update { it - mlTag }
                _packProgressFlow.update { it - mlTag }
            } catch (e: Exception) {
                Log.e(TAG, "Failed deleting ML Kit pack for $mlTag", e)
            }
        }
    }

    private fun resolveMlKitTag(langCode: String): String? {
        val raw = langCode.trim()
        val cleaned = if (raw.equals("iw", ignoreCase = true) || raw.startsWith("iw-", ignoreCase = true)) {
            "he"
        } else {
            raw
        }
        return TranslateLanguage.fromLanguageTag(cleaned)
            ?: TranslateLanguage.fromLanguageTag(cleaned.substringBefore("-"))
    }

    suspend fun recognizeFullScreenLines(
        context: Context,
        bitmap: Bitmap,
        scriptMode: OcrScriptMode
    ): List<RecognizedTextLine> = analyzeFullScreen(context, bitmap, scriptMode).lines

    /**
     * Ultra-fast first-pass Latin scan (~80-160ms): returns selectable words & lines immediately
     * using only the prewarmed Latin model without running MoE or blocking on LanguageID.
     */
    suspend fun analyzeFullScreenFastLatin(
        bitmap: Bitmap
    ): ScreenOcrAnalysis = withContext(Dispatchers.Default) {
        try {
            val candidates = MoEOcrRouter.recognizeFastLatin(bitmap)
            buildScreenAnalysisFromCandidates(
                bitmap = bitmap,
                candidates = candidates,
                enrichLanguagesAndColors = false
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Fast Latin full-screen OCR failed", e)
            ScreenOcrAnalysis()
        }
    }

    /**
     * Progressive screen OCR:
     * Emits Stage 1 (fast ML Kit word/line geometry without blocking on LanguageID/pixel sampling)
     * in ~100–250ms, then emits Stage 2 once any extra Tesseract scripts finish merging.
     */
    suspend fun analyzeFullScreenProgressive(
        context: Context,
        bitmap: Bitmap,
        scriptMode: OcrScriptMode,
        onUpdate: suspend (analysis: ScreenOcrAnalysis, isFinal: Boolean) -> Unit
    ) = withContext(Dispatchers.Default) {
        try {
            MoEOcrRouter.recognizeWithMoEProgressive(context, bitmap, scriptMode) { candidates, isFinal ->
                val fastAnalysis = buildScreenAnalysisFromCandidates(
                    bitmap = bitmap,
                    candidates = candidates,
                    enrichLanguagesAndColors = false
                )
                onUpdate(fastAnalysis, isFinal)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Progressive full-screen OCR failed", e)
            onUpdate(ScreenOcrAnalysis(), true)
        }
    }

    suspend fun analyzeFullScreen(
        context: Context,
        bitmap: Bitmap,
        scriptMode: OcrScriptMode
    ): ScreenOcrAnalysis = withContext(Dispatchers.Default) {
        try {
            val candidates = MoEOcrRouter.recognizeWithMoE(context, bitmap, scriptMode)
            buildScreenAnalysisFromCandidates(
                bitmap = bitmap,
                candidates = candidates,
                enrichLanguagesAndColors = false
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Full-screen OCR analysis failed", e)
            ScreenOcrAnalysis()
        }
    }

    /**
     * Computes perimeter-matched card colors and parallel language tags only when Inline Translate runs.
     */
    suspend fun enrichAnalysisForInlineTranslate(
        bitmap: Bitmap,
        analysis: ScreenOcrAnalysis
    ): ScreenOcrAnalysis = withContext(Dispatchers.Default) {
        if (analysis.blocks.isEmpty()) return@withContext analysis

        val langResults = kotlinx.coroutines.coroutineScope {
            analysis.blocks.map { block ->
                async(Dispatchers.Default) {
                    val cleanedForLang = cleanTextForLanguageId(block.text)
                    val existing = block.detectedLanguageCode
                    val lang = existing
                        ?: fastScriptLangHint(cleanedForLang)
                        ?: if (cleanedForLang.length >= 3) detectLanguageCode(cleanedForLang) else null
                    val colors = sampleBlockColors(bitmap, block.boundingBox)
                    Triple(block.id, lang, colors)
                }
            }.map { it.await() }
        }.associateBy { it.first }

        val fullScreenSample = analysis.blocks.take(8).joinToString(" ") { cleanTextForLanguageId(it.text) }.trim()
        val dominantLang = analysis.dominantLanguageCode
            ?: fastScriptLangHint(fullScreenSample)
            ?: if (fullScreenSample.isNotBlank()) detectLanguageCode(fullScreenSample) else null

        val updatedBlocks = analysis.blocks.map { block ->
            val info = langResults[block.id]
            val resolvedLang = info?.second ?: dominantLang
            val colors = info?.third
            block.copy(
                detectedLanguageCode = resolvedLang,
                backgroundColorArgb = colors?.first ?: block.backgroundColorArgb,
                foregroundColorArgb = colors?.second ?: block.foregroundColorArgb
            )
        }
        analysis.copy(blocks = updatedBlocks, dominantLanguageCode = dominantLang)
    }

    suspend fun translateBlocksInline(
        blocks: List<InlineTextBlock>,
        targetLangCode: String,
        dominantLangHint: String?,
        useCache: Boolean = false,
        onState: (InlineScreenTranslationState) -> Unit
    ) {
        val mlTarget = resolveMlKitTag(targetLangCode)
        if (mlTarget == null) {
            onState(
                InlineScreenTranslationState(
                    targetLangCode = targetLangCode,
                    errorMessage = "Unsupported target language ($targetLangCode) for offline ML Kit."
                )
            )
            return
        }
        if (blocks.isEmpty()) {
            onState(InlineScreenTranslationState(targetLangCode = targetLangCode))
            return
        }

        val currentStates = mutableMapOf<Int, InlineBlockStatus>()
        val sourcePerBlock = mutableMapOf<Int, String>()
        val uniqueMissingSources = linkedSetOf<String>()

        // Resolve source language per block in parallel (using 0ms script heuristics on quote-cleaned text first)
        val detectedTags = kotlinx.coroutines.coroutineScope {
            blocks.map { block ->
                async(Dispatchers.Default) {
                    val cleaned = cleanTextForLanguageId(block.text)
                    val tag = if (!cleaned.any { it.isLetter() }) {
                        null
                    } else {
                        block.detectedLanguageCode
                            ?: fastScriptLangHint(cleaned)
                            ?: detectLanguageCode(cleaned)
                            ?: dominantLangHint
                    }
                    block.id to tag
                }
            }.map { it.await() }.toMap()
        }

        for (block in blocks) {
            if (!block.text.any { it.isLetter() }) {
                currentStates[block.id] = InlineBlockStatus.SameLanguage
                continue
            }
            val rawTag = detectedTags[block.id] ?: dominantLangHint
            val mlSource = rawTag?.let { resolveMlKitTag(it) }
            when {
                mlSource == null -> {
                    currentStates[block.id] = InlineBlockStatus.SameLanguage
                }
                mlSource == mlTarget -> {
                    currentStates[block.id] = InlineBlockStatus.SameLanguage
                }
                else -> {
                    val cached = if (useCache) getCachedTranslation(mlSource, mlTarget, block.text) else null
                    if (cached != null) {
                        currentStates[block.id] = InlineBlockStatus.Translated(
                            text = cached,
                            sourceLangName = formatLanguageName(mlSource)
                        )
                    } else {
                        sourcePerBlock[block.id] = mlSource
                        currentStates[block.id] = InlineBlockStatus.Translating
                        uniqueMissingSources.add(mlSource)
                    }
                }
            }
        }

        if (sourcePerBlock.isEmpty()) {
            onState(
                InlineScreenTranslationState(
                    targetLangCode = targetLangCode,
                    blockStates = currentStates.toMap()
                )
            )
            return
        }

        // Check which ML Kit packs need downloading
        val modelManager = try {
            RemoteModelManager.getInstance()
        } catch (e: Exception) {
            onState(
                InlineScreenTranslationState(
                    targetLangCode = targetLangCode,
                    errorMessage = e.localizedMessage ?: "ML Kit unavailable"
                )
            )
            return
        }

        val allNeededTags = (uniqueMissingSources + mlTarget).distinct()
        val availabilityChecks = coroutineScope {
            allNeededTags.map { tag ->
                async(Dispatchers.IO) {
                    val downloaded = try {
                        modelManager.isModelDownloaded(TranslateRemoteModel.Builder(tag).build()).awaitTask()
                    } catch (_: Exception) {
                        false
                    }
                    tag to downloaded
                }
            }.awaitAll()
        }
        val missingTags = availabilityChecks.filter { !it.second }.map { it.first }
        availabilityChecks.filter { it.second }.forEach { (tag, _) ->
            _packStatusFlow.update { it + (tag to ModelPackStatus.DOWNLOADED) }
            _packProgressFlow.update { it + (tag to 1f) }
        }

        if (missingTags.isNotEmpty()) {
            val missingLabel = missingTags.joinToString(", ") { formatLanguageName(it) }
            onState(
                InlineScreenTranslationState(
                    targetLangCode = targetLangCode,
                    isDownloadingPacks = true,
                    missingPacksLabel = missingLabel,
                    downloadProgress = 0.05f,
                    isTranslating = true,
                    blockStates = currentStates.toMap()
                )
            )

            val downloadResults = coroutineScope {
                val watcher = launch {
                    while (isActive) {
                        val pMap = _packProgressFlow.value
                        val avg = missingTags.map { (pMap[it] ?: 0.05f).coerceIn(0f, 1f) }.average().toFloat()
                        onState(
                            InlineScreenTranslationState(
                                targetLangCode = targetLangCode,
                                isDownloadingPacks = true,
                                missingPacksLabel = missingLabel,
                                downloadProgress = avg.coerceIn(0.04f, 0.99f),
                                isTranslating = true,
                                blockStates = currentStates.toMap()
                            )
                        )
                        delay(180L)
                    }
                }
                try {
                    missingTags.map { tag ->
                        async { tag to ensureLanguagePackDownloaded(tag) }
                    }.awaitAll()
                } finally {
                    watcher.cancel()
                }
            }

            val firstFailure = downloadResults.firstOrNull { it.second.isFailure }
            if (firstFailure != null) {
                val reason = firstFailure.second.exceptionOrNull()?.localizedMessage
                    ?: "network or Play Services unavailable"
                onState(
                    InlineScreenTranslationState(
                        targetLangCode = targetLangCode,
                        isDownloadingPacks = false,
                        downloadProgress = 0f,
                        isTranslating = false,
                        blockStates = currentStates.toMap(),
                        errorMessage = "Could not download ${formatLanguageName(firstFailure.first)} offline pack ($reason)."
                    )
                )
                return
            }
        }

        onState(
            InlineScreenTranslationState(
                targetLangCode = targetLangCode,
                isDownloadingPacks = false,
                downloadProgress = 1f,
                isTranslating = true,
                blockStates = currentStates.toMap()
            )
        )

        // Reuse one Translator instance per unique source language for speed and low memory
        val translators = mutableMapOf<String, com.google.mlkit.nl.translate.Translator>()
        try {
            for ((blockId, mlSource) in sourcePerBlock) {
                val block = blocks.firstOrNull { it.id == blockId } ?: continue
                val translator = translators.getOrPut(mlSource) {
                    Translation.getClient(
                        TranslatorOptions.Builder()
                            .setSourceLanguage(mlSource)
                            .setTargetLanguage(mlTarget)
                            .build()
                    )
                }
                try {
                    val translated = translatePreservingQuoteLines(
                        translator = translator,
                        rawText = block.text,
                        sourceLines = block.sourceLines
                    ).ifBlank { block.text }
                    if (useCache) {
                        putCachedTranslation(mlSource, mlTarget, block.text, translated)
                    }
                    currentStates[blockId] = InlineBlockStatus.Translated(
                        text = translated,
                        sourceLangName = formatLanguageName(mlSource)
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    currentStates[blockId] = InlineBlockStatus.Error(
                        e.localizedMessage ?: "Translation failed"
                    )
                }
                onState(
                    InlineScreenTranslationState(
                        targetLangCode = targetLangCode,
                        isDownloadingPacks = false,
                        isTranslating = true,
                        blockStates = currentStates.toMap()
                    )
                )
            }
            onState(
                InlineScreenTranslationState(
                    targetLangCode = targetLangCode,
                    isDownloadingPacks = false,
                    isTranslating = false,
                    blockStates = currentStates.toMap()
                )
            )
        } finally {
            translators.values.forEach {
                try {
                    it.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun extractRegionOcr(
        context: Context,
        cropBitmap: Bitmap,
        cropRectInScreen: Rect,
        fullScreenLines: List<RecognizedTextLine>,
        scriptMode: OcrScriptMode,
        useMoE: Boolean = false
    ): OcrRegionResult = withContext(Dispatchers.Default) {
        // 1. Run fast Latin OCR (or full MoE when requested/explicit non-Latin script selected)
        val workingBitmap = if (cropBitmap.width < 540 || cropBitmap.height < 220) {
            val scale = 2.0f
            Bitmap.createScaledBitmap(
                cropBitmap,
                (cropBitmap.width * scale).toInt().coerceAtLeast(1),
                (cropBitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            cropBitmap
        }

        val runFullMoE = useMoE || (scriptMode != OcrScriptMode.LATIN && scriptMode != OcrScriptMode.AUTO_MOE)
        val directCandidates = try {
            if (runFullMoE) {
                MoEOcrRouter.recognizeWithMoE(context, workingBitmap, scriptMode)
            } else {
                MoEOcrRouter.recognizeFastLatin(workingBitmap)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cropped OCR failed", e)
            emptyList()
        } finally {
            if (workingBitmap !== cropBitmap) {
                workingBitmap.recycle()
            }
        }

        // 2. Also collect lines from the full screen whose center lies inside cropRectInScreen
        val intersectedLines = fullScreenLines
            .filter { line ->
                val cx = line.boundingBox.centerX()
                val cy = line.boundingBox.centerY()
                cropRectInScreen.contains(cx, cy) || overlapRatio(line.boundingBox, cropRectInScreen) >= 0.45f
            }

        val combinedText: String
        val totalLineCount: Int
        if (directCandidates.isNotEmpty()) {
            val groupedParagraphs = groupCandidatesIntoParagraphs(directCandidates)
            totalLineCount = directCandidates.size
            combinedText = groupedParagraphs.joinToString("\n\n") { group ->
                val bounds = Rect(group.first().boundingBox)
                for (i in 1 until group.size) bounds.union(group[i].boundingBox)
                joinLinesUsingGeometry(group, bounds)
            }.trim()
        } else {
            totalLineCount = intersectedLines.size
            combinedText = if (intersectedLines.isEmpty()) {
                ""
            } else {
                val asCandidates = intersectedLines.map { line ->
                    CandidateOcrLine(
                        expert = OcrExpertKind.MLKIT_LATIN,
                        text = line.text,
                        boundingBox = line.boundingBox,
                        words = emptyList()
                    )
                }
                val groupedParagraphs = groupCandidatesIntoParagraphs(asCandidates)
                groupedParagraphs.joinToString("\n\n") { group ->
                    val bounds = Rect(group.first().boundingBox)
                    for (i in 1 until group.size) bounds.union(group[i].boundingBox)
                    joinLinesUsingGeometry(group, bounds)
                }.trim()
            }
        }

        val detectedCode = if (combinedText.isNotBlank()) {
            detectLanguageCode(combinedText)
        } else {
            null
        }
        val detectedName = detectedCode?.let { formatLanguageName(it) }

        OcrRegionResult(
            extractedText = combinedText,
            lineCount = totalLineCount,
            detectedLanguageCode = detectedCode,
            detectedLanguageName = detectedName
        )
    }

    suspend fun detectLanguageCode(text: String): String? = withContext(Dispatchers.Default) {
        val cleaned = cleanTextForLanguageId(text)
        if (cleaned.isBlank()) return@withContext null
        fastScriptLangHint(cleaned)?.let { return@withContext it }
        try {
            val tag = languageIdentifier.identifyLanguage(cleaned).awaitTask()
            if (tag == "und") null else if (tag.equals("iw", ignoreCase = true)) "he" else tag
        } catch (e: Exception) {
            Log.e(TAG, "Language ID failed", e)
            null
        }
    }

    suspend fun translateText(
        text: String,
        sourceLangCodeHint: String?,
        targetLangCode: String,
        onState: (TranslationState) -> Unit
    ) {
        if (text.isBlank()) {
            onState(TranslationState.Idle)
            return
        }

        val resolvedSourceTag = sourceLangCodeHint ?: detectLanguageCode(text) ?: "en"
        val mlSource = resolveMlKitTag(resolvedSourceTag)
        val mlTarget = resolveMlKitTag(targetLangCode)

        if (mlSource == null || mlTarget == null) {
            onState(
                TranslationState.Error(
                    message = "Language pair ($resolvedSourceTag -> $targetLangCode) is not supported offline by ML Kit.",
                    canFallbackToGoogleTranslate = true
                )
            )
            return
        }

        val sourceLabel = formatLanguageName(mlSource)
        val targetLabel = formatLanguageName(mlTarget)

        if (mlSource == mlTarget) {
            onState(TranslationState.SameLanguage(sourceLabel))
            return
        }

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(mlSource)
            .setTargetLanguage(mlTarget)
            .build()
        val translator = Translation.getClient(options)

        try {
            val modelManager = RemoteModelManager.getInstance()
            val sourceDownloaded = modelManager.isModelDownloaded(
                TranslateRemoteModel.Builder(mlSource).build()
            ).awaitTask()
            val targetDownloaded = modelManager.isModelDownloaded(
                TranslateRemoteModel.Builder(mlTarget).build()
            ).awaitTask()

            _packStatusFlow.update { current ->
                current + mapOf(
                    mlSource to if (sourceDownloaded) ModelPackStatus.DOWNLOADED else (current[mlSource] ?: ModelPackStatus.NOT_DOWNLOADED),
                    mlTarget to if (targetDownloaded) ModelPackStatus.DOWNLOADED else (current[mlTarget] ?: ModelPackStatus.NOT_DOWNLOADED)
                )
            }

            if (!sourceDownloaded || !targetDownloaded) {
                val missingEntries = buildList {
                    if (!sourceDownloaded) add(mlSource to sourceLabel)
                    if (!targetDownloaded) add(mlTarget to targetLabel)
                }
                val missingQueueLabel = missingEntries.joinToString(", ") { it.second }
                onState(
                    TranslationState.DownloadingModel(
                        languagePairLabel = "$sourceLabel -> $targetLabel",
                        missingPacksLabel = missingQueueLabel,
                        progress = 0.05f
                    )
                )
                val downloadResults = coroutineScope {
                    val watcher = launch {
                        while (isActive) {
                            val pMap = _packProgressFlow.value
                            val avg = missingEntries.map { (tag, _) -> (pMap[tag] ?: 0.05f).coerceIn(0f, 1f) }.average().toFloat()
                            onState(
                                TranslationState.DownloadingModel(
                                    languagePairLabel = "$sourceLabel -> $targetLabel",
                                    missingPacksLabel = missingQueueLabel,
                                    progress = avg.coerceIn(0.04f, 0.99f)
                                )
                            )
                            delay(180L)
                        }
                    }
                    try {
                        missingEntries.map { (tag, label) ->
                            async { label to ensureLanguagePackDownloaded(tag) }
                        }.awaitAll()
                    } finally {
                        watcher.cancel()
                    }
                }
                val failed = downloadResults.firstOrNull { it.second.isFailure }
                if (failed != null) {
                    val reason = failed.second.exceptionOrNull()?.localizedMessage ?: "network or Play Services unavailable"
                    onState(
                        TranslationState.Error(
                            message = "Could not download ${failed.first} offline pack ($reason).",
                            canFallbackToGoogleTranslate = true
                        )
                    )
                    return
                }
            }

            onState(TranslationState.Translating)
            val translated = translatePreservingQuoteLines(
                translator = translator,
                rawText = text,
                sourceLines = text.split('\n')
            )
            onState(
                TranslationState.Success(
                    translatedText = translated,
                    sourceLangName = sourceLabel,
                    targetLangName = targetLabel
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Translation failed", e)
            onState(
                TranslationState.Error(
                    message = e.localizedMessage ?: "Offline ML Kit translation failed.",
                    canFallbackToGoogleTranslate = true
                )
            )
        } finally {
            translator.close()
        }
    }

    fun launchGoogleLensLookup(context: Context, croppedBitmap: Bitmap): Boolean {
        return try {
            val cropsDir = File(context.cacheDir, "lens_crops").apply { mkdirs() }
            val cropFile = File(cropsDir, "quickcircle_lens_crop.png")
            FileOutputStream(cropFile).use { out ->
                croppedBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                cropFile
            )

            val pm = context.packageManager
            val baseIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Prefer dedicated Google Lens or Google Search app if installed
            val preferredPackages = listOf(
                "com.google.ar.lens",
                "com.google.android.googlequicksearchbox"
            )
            for (pkg in preferredPackages) {
                val targeted = Intent(baseIntent).setPackage(pkg)
                if (targeted.resolveActivity(pm) != null) {
                    context.startActivity(targeted)
                    return true
                }
            }

            // Fallback to system share sheet for any installed Lens / visual search app
            val chooser = Intent.createChooser(baseIntent, "Lookup selection with…").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch Lens lookup", e)
            false
        }
    }

    fun buildWebSearchIntents(context: Context, query: String): List<Intent> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val intents = mutableListOf<Intent>()

        // 1. Prefer Google App in-place / pop-up search sheet via ACTION_WEB_SEARCH
        intents.add(
            Intent(Intent.ACTION_WEB_SEARCH).apply {
                putExtra(android.app.SearchManager.QUERY, trimmed)
                setPackage(GOOGLE_QUICK_SEARCH_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        // 2. Generic system ACTION_WEB_SEARCH (in-app / pop-up search handler)
        intents.add(
            Intent(Intent.ACTION_WEB_SEARCH).apply {
                putExtra(android.app.SearchManager.QUERY, trimmed)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        // 3. Fallback to browser Google Search URL
        val url = "https://www.google.com/search?q=${Uri.encode(trimmed)}"
        val browserPkg = try {
            resolvePreferredBrowserPackage(context)
        } catch (_: Exception) {
            null
        }
        if (browserPkg != null) {
            intents.add(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    setPackage(browserPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        intents.add(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        return intents
    }

    fun launchWebSearch(context: Context, query: String): Boolean {
        val candidates = buildWebSearchIntents(context, query)
        if (candidates.isEmpty()) return false
        val pm = context.packageManager
        for (intent in candidates) {
            try {
                if (intent.resolveActivity(pm) != null) {
                    context.startActivity(intent)
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Web search candidate failed (${intent.action}/${intent.`package`}): ${e.message}")
            }
        }
        return try {
            context.startActivity(candidates.last())
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open web search", e)
            false
        }
    }

    fun isGoogleTranslateAppInstalled(context: Context): Boolean {
        val pm = context.packageManager
        val viewCheck = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://translate.google.com/?sl=auto&tl=en&text=test&op=translate")
        ).setPackage(GOOGLE_TRANSLATE_PACKAGE)
        if (viewCheck.resolveActivity(pm) != null) return true

        val sendCheck = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(GOOGLE_TRANSLATE_PACKAGE)
        }
        return sendCheck.resolveActivity(pm) != null
    }

    fun buildGoogleTranslateWebUri(
        text: String,
        targetLangCode: String,
        sourceLangCodeHint: String? = null
    ): Uri {
        val safeText = text.trim().take(1800)
        val sl = normalizeTranslateWebLang(sourceLangCodeHint, fallback = "auto")
        val tl = normalizeTranslateWebLang(targetLangCode, fallback = "en")
        return Uri.Builder()
            .scheme("https")
            .authority("translate.google.com")
            .path("/")
            .appendQueryParameter("sl", sl)
            .appendQueryParameter("tl", tl)
            .appendQueryParameter("text", safeText)
            .appendQueryParameter("op", "translate")
            .build()
    }

    private fun normalizeTranslateWebLang(code: String?, fallback: String): String {
        val clean = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isBlank() || clean == "und" || clean == "auto") return fallback
        return when (clean) {
            "zh", "zh-hans", "zh-cn" -> "zh-CN"
            "zh-hant", "zh-tw", "zh-hk" -> "zh-TW"
            else -> clean.substringBefore("-")
        }
    }

    fun buildGoogleTranslateIntents(
        context: Context,
        text: String,
        targetLangCode: String,
        sourceLangCodeHint: String? = null
    ): List<Intent> {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return emptyList()

        val cleanSourceHint = sourceLangCodeHint
            ?: fastScriptLangHint(cleanTextForLanguageId(trimmed))

        val translateUri = buildGoogleTranslateWebUri(
            text = trimmed,
            targetLangCode = targetLangCode,
            sourceLangCodeHint = cleanSourceHint
        )

        val candidates = mutableListOf<Intent>()
        val browserCandidates = resolveCandidateBrowserPackages(context)

        // 1. Prefer Custom Tab inside a Chromium/browser container with SEND_TO_EXTERNAL_HANDLER = false
        // so Android Verified App Links NEVER hijack translate.google.com into the native Translate app
        // (which drops ?sl=&tl=&text= and opens empty with default params).
        for (browserPkg in browserCandidates) {
            val customTabsExtras = android.os.Bundle().apply {
                putBinder("android.support.customtabs.extra.SESSION", null)
                putBoolean("android.support.customtabs.extra.SEND_TO_EXTERNAL_HANDLER", false)
                putInt("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
            }
            candidates.add(
                Intent(Intent.ACTION_VIEW, translateUri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    setPackage(browserPkg)
                    putExtras(customTabsExtras)
                    putExtra("android.support.customtabs.extra.SEND_TO_EXTERNAL_HANDLER", false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
        }

        // 2. If no browser resolves on device, fall back to ACTION_SEND (preserves text in Translate's input box;
        // never use ACTION_PROCESS_TEXT with NEW_TASK because Translate drops EXTRA_PROCESS_TEXT from background services).
        candidates.add(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, trimmed)
                setPackage(GOOGLE_TRANSLATE_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )

        val sl = normalizeTranslateWebLang(cleanSourceHint, fallback = "auto")
        val tl = normalizeTranslateWebLang(targetLangCode, fallback = "en")
        val mobileTranslateUri = Uri.Builder()
            .scheme("https")
            .authority("translate.google.com")
            .path("/m/translate")
            .appendQueryParameter("q", trimmed.take(1800))
            .appendQueryParameter("sl", sl)
            .appendQueryParameter("tl", tl)
            .build()
        candidates.add(
            Intent(Intent.ACTION_VIEW, mobileTranslateUri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        candidates.add(
            Intent(Intent.ACTION_VIEW, translateUri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        return candidates
    }

    @Suppress("DEPRECATION")
    private fun resolveCandidateBrowserPackages(context: Context): List<String> {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/"))
            .addCategory(Intent.CATEGORY_BROWSABLE)

        fun isBrowserPkg(pkg: String?): Boolean {
            return !pkg.isNullOrBlank() &&
                pkg != "android" &&
                pkg != GOOGLE_TRANSLATE_PACKAGE &&
                pkg != GOOGLE_QUICK_SEARCH_PACKAGE &&
                !pkg.contains("resolver", ignoreCase = true)
        }

        val resolved = LinkedHashSet<String>()

        val defaultMatch = pm.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        if (isBrowserPkg(defaultMatch) && defaultMatch != null) {
            // Put Chromium-family browsers ahead of Firefox if both exist only when Firefox would bounce;
            // otherwise keep defaultMatch first if it's known Chromium, or add after Chromium Custom Tab providers.
            if (defaultMatch in CHROMIUM_CUSTOM_TAB_BROWSERS) {
                resolved.add(defaultMatch)
            }
        }

        val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            android.content.pm.PackageManager.MATCH_ALL
        } else {
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        }
        val queryMatches = pm.queryIntentActivities(probe, flags)
            .mapNotNull { it.activityInfo?.packageName }
            .filter { isBrowserPkg(it) }

        for (pkg in CHROMIUM_CUSTOM_TAB_BROWSERS) {
            if (pkg in queryMatches) resolved.add(pkg)
        }
        if (isBrowserPkg(defaultMatch) && defaultMatch != null) {
            resolved.add(defaultMatch)
        }
        for (pkg in KNOWN_BROWSER_PACKAGES) {
            if (pkg in queryMatches) resolved.add(pkg)
        }
        resolved.addAll(queryMatches)

        if (resolved.isEmpty()) {
            for (pkg in KNOWN_BROWSER_PACKAGES) {
                val targetedProbe = Intent(probe).setPackage(pkg)
                if (targetedProbe.resolveActivity(pm) != null) {
                    resolved.add(pkg)
                }
            }
        }
        return resolved.toList()
    }

    @Suppress("DEPRECATION")
    private fun resolvePreferredBrowserPackage(context: Context): String? {
        return resolveCandidateBrowserPackages(context).firstOrNull()
    }

    fun launchGoogleTranslateFallback(
        context: Context,
        text: String,
        targetLangCode: String,
        sourceLangCodeHint: String? = null
    ): Boolean {
        val candidates = buildGoogleTranslateIntents(
            context = context,
            text = text,
            targetLangCode = targetLangCode,
            sourceLangCodeHint = sourceLangCodeHint
        )
        if (candidates.isEmpty()) return false

        val pm = context.packageManager
        for (intent in candidates) {
            try {
                if (intent.resolveActivity(pm) != null) {
                    context.startActivity(intent)
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Translate candidate failed (${intent.action}/${intent.`package`}): ${e.message}")
            }
        }
        return try {
            context.startActivity(candidates.first())
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Google Translate", e)
            false
        }
    }

    fun launchWebTranslate(
        context: Context,
        text: String,
        targetLangCode: String,
        sourceLangCodeHint: String? = null
    ): Boolean = launchGoogleTranslateFallback(
        context = context,
        text = text,
        targetLangCode = targetLangCode,
        sourceLangCodeHint = sourceLangCodeHint
    )

    private const val GOOGLE_QUICK_SEARCH_PACKAGE = "com.google.android.googlequicksearchbox"
    private val CHROMIUM_CUSTOM_TAB_BROWSERS = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.brave.browser",
        "com.sec.android.app.sbrowser",
        "com.microsoft.emmx",
        "com.vivaldi.browser",
        "org.cromite.cromite",
        "app.vanadium.browser",
        "com.kiwibrowser.browser",
        "com.opera.browser",
        "com.opera.gx"
    )
    private val KNOWN_BROWSER_PACKAGES = CHROMIUM_CUSTOM_TAB_BROWSERS + listOf(
        "org.mozilla.firefox",
        "org.mozilla.fenix",
        "com.duckduckgo.mobile.android",
        "com.mi.globalbrowser",
        "com.heytap.browser"
    )

    private const val GOOGLE_TRANSLATE_PACKAGE = "com.google.android.apps.translate"

    fun formatLanguageName(code: String): String {
        val clean = code.substringBefore("-").lowercase(Locale.ROOT)
        return SupportedTargetLanguages.firstOrNull { it.code == clean }?.label
            ?: Locale.forLanguageTag(clean).getDisplayLanguage(Locale.ENGLISH)
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
                .ifBlank { clean.uppercase(Locale.ROOT) }
    }

    internal fun fastScriptLangHint(text: String): String? {
        var hebrew = 0
        var greek = 0
        var thai = 0
        var kana = 0
        var hangul = 0
        var arabic = 0
        var devanagari = 0
        var han = 0
        var cyrillic = 0
        var latin = 0
        for (ch in text) {
            val c = ch.code
            when {
                c in 0x0590..0x05FF || c in 0xFB1D..0xFB4F -> hebrew++
                c in 0x0370..0x03FF || c in 0x1F00..0x1FFF -> greek++
                c in 0x0E00..0x0E7F -> thai++
                c in 0x3040..0x30FF -> kana++
                c in 0xAC00..0xD7AF -> hangul++
                c in 0x0600..0x06FF || c in 0x0750..0x077F -> arabic++
                c in 0x0900..0x097F -> devanagari++
                c in 0x4E00..0x9FFF || c in 0x3400..0x4DBF -> han++
                c in 0x0400..0x04FF -> cyrillic++
                ch.isLetter() && (c in 0x0041..0x024F || c in 0x1E00..0x1EFF) -> latin++
            }
        }
        return when {
            hebrew > 0 && hebrew >= maxOf(arabic, kana, hangul, devanagari) -> "he"
            arabic > 0 && arabic >= maxOf(hebrew, kana, hangul, devanagari) -> "ar"
            greek > 0 && latin == 0 -> "el"
            thai > 0 -> "th"
            kana > 0 -> "ja"
            hangul > 0 -> "ko"
            devanagari > 0 -> "hi"
            han > 0 && latin == 0 -> "zh"
            cyrillic > 0 && text.length <= 5 -> "ru"
            else -> null
        }
    }

    private suspend fun buildScreenAnalysisFromCandidates(
        bitmap: Bitmap,
        candidates: List<CandidateOcrLine>,
        enrichLanguagesAndColors: Boolean = true
    ): ScreenOcrAnalysis {
        if (candidates.isEmpty()) return ScreenOcrAnalysis()

        // Group lines into cohesive visual paragraphs across columns so multi-column cards
        // never shred paragraphs into isolated single-line translations.
        val visualGroups = groupCandidatesIntoParagraphs(candidates)

        val linesOut = mutableListOf<RecognizedTextLine>()
        val wordsOut = mutableListOf<RecognizedTextWord>()
        val blocksOut = mutableListOf<InlineTextBlock>()

        var nextLineIdx = 0
        var nextWordIdx = 0

        for ((blockId, groupLines) in visualGroups.withIndex()) {
            val blockBounds = Rect(groupLines.first().boundingBox)
            var heightSum = 0f
            var uninflatedLineHeightSum = 0f
            val joinedPieces = mutableListOf<String>()

            for (candLine in groupLines) {
                val lineBox = candLine.boundingBox
                blockBounds.union(lineBox)
                val localQuadH = if (candLine.quadHeightPx > 0f) candLine.quadHeightPx else lineBox.height().toFloat()
                heightSum += lineBox.height().toFloat()
                uninflatedLineHeightSum += localQuadH
                joinedPieces.add(candLine.text.trim())

                val lineWords = mutableListOf<RecognizedTextWord>()
                for (w in candLine.words) {
                    val word = RecognizedTextWord(
                        globalIndex = nextWordIdx++,
                        lineIndex = nextLineIdx,
                        blockId = blockId,
                        text = w.text,
                        boundingBox = w.boundingBox
                    )
                    lineWords.add(word)
                    wordsOut.add(word)
                }

                linesOut.add(
                    RecognizedTextLine(
                        text = candLine.text,
                        boundingBox = lineBox,
                        lineIndex = nextLineIdx,
                        blockId = blockId,
                        words = lineWords
                    )
                )
                nextLineIdx++
            }

            val avgTiltZ = groupLines.map { it.tiltZDeg }.average().toFloat()
            val avgTiltX = groupLines.map { it.tiltXDeg }.average().toFloat()
            val avgTiltY = groupLines.map { it.tiltYDeg }.average().toFloat()
            val hasTilt = abs(avgTiltZ) >= 2.0f || abs(avgTiltX) >= 3.0f || abs(avgTiltY) >= 3.0f
            val quadWidth = if (hasTilt) {
                groupLines.maxOfOrNull { if (it.quadWidthPx > 0f) it.quadWidthPx else it.boundingBox.width().toFloat() }
                    ?: blockBounds.width().toFloat()
            } else {
                blockBounds.width().toFloat()
            }
            val quadHeight = if (hasTilt) {
                if (groupLines.size == 1) {
                    groupLines[0].quadHeightPx.takeIf { it > 0f } ?: blockBounds.height().toFloat()
                } else {
                    (uninflatedLineHeightSum * 1.18f).coerceAtLeast(16f)
                }
            } else {
                blockBounds.height().toFloat()
            }

            val blockText = joinLinesUsingGeometry(groupLines, blockBounds)
            val cleanedForLang = cleanTextForLanguageId(blockText)
            val langTag = if (enrichLanguagesAndColors && cleanedForLang.length >= 3) {
                fastScriptLangHint(cleanedForLang) ?: detectLanguageCode(cleanedForLang)
            } else {
                fastScriptLangHint(cleanedForLang)
            }
            val (bgArgb, fgArgb) = if (enrichLanguagesAndColors) {
                sampleBlockColors(bitmap, blockBounds)
            } else {
                0xFF141419.toInt() to 0xFFF8FAFC.toInt()
            }
            blocksOut.add(
                InlineTextBlock(
                    id = blockId,
                    text = blockText,
                    boundingBox = blockBounds,
                    lineCount = groupLines.size,
                    averageLineHeightPx = ((if (hasTilt) uninflatedLineHeightSum else heightSum) / groupLines.size.coerceAtLeast(1)).coerceAtLeast(12f),
                    detectedLanguageCode = langTag,
                    backgroundColorArgb = bgArgb,
                    foregroundColorArgb = fgArgb,
                    sourceLines = joinedPieces.toList(),
                    tiltZDeg = if (abs(avgTiltZ) >= 2.0f) avgTiltZ else 0f,
                    tiltXDeg = if (abs(avgTiltX) >= 3.0f) avgTiltX else 0f,
                    tiltYDeg = if (abs(avgTiltY) >= 3.0f) avgTiltY else 0f,
                    quadWidthPx = quadWidth,
                    quadHeightPx = quadHeight
                )
            )
        }

        val dominantLang = if (enrichLanguagesAndColors) {
            val fullScreenSample = blocksOut.take(8).joinToString(" ") { cleanTextForLanguageId(it.text) }.trim()
            if (fullScreenSample.isNotBlank()) {
                fastScriptLangHint(fullScreenSample) ?: detectLanguageCode(fullScreenSample)
            } else {
                null
            }
        } else {
            null
        }

        val finalBlocks = if (dominantLang != null) {
            blocksOut.map { b ->
                if (b.detectedLanguageCode == null) b.copy(detectedLanguageCode = dominantLang) else b
            }
        } else {
            blocksOut
        }

        return ScreenOcrAnalysis(
            lines = linesOut,
            words = wordsOut,
            blocks = finalBlocks,
            dominantLanguageCode = dominantLang
        )
    }

    internal data class MultilineTranslationSegment(
        val prefix: String,
        val body: String,
        val separatorBefore: String
    )

    internal fun groupCandidatesIntoParagraphs(candidates: List<CandidateOcrLine>): List<List<CandidateOcrLine>> {
        if (candidates.isEmpty()) return emptyList()
        val ordered = candidates.sortedWith(
            compareBy<CandidateOcrLine> { it.boundingBox.top / 16 }
                .thenBy { it.boundingBox.left }
        )

        data class OpenGroup(
            val lines: MutableList<CandidateOcrLine>,
            val bounds: Rect
        )

        val groups = mutableListOf<OpenGroup>()
        for (line in ordered) {
            val rect = line.boundingBox
            val curH = rect.height().toFloat().coerceAtLeast(8f)
            var bestGroupIdx = -1
            var bestScore = Float.MAX_VALUE

            for (idx in groups.indices.reversed()) {
                val g = groups[idx]
                val prevLine = g.lines.last()
                val prevRect = prevLine.boundingBox
                val avgH = g.lines.map { it.boundingBox.height() }.average().toFloat().coerceAtLeast(8f)
                val vGap = (rect.top - prevRect.bottom).toFloat()

                // Must step downward below prevLine (same horizontal row pairs stay separate)
                if (rect.centerY() <= prevRect.centerY() + avgH * 0.35f) continue
                if (vGap < -avgH * 0.30f || vGap > avgH * 1.18f) continue

                val sizeRatio = curH / avgH
                if (sizeRatio !in 0.65f..1.55f) continue
                if (prevLine.expert != line.expert) continue
                if (abs(prevLine.tiltZDeg - line.tiltZDeg) > 10f ||
                    abs(prevLine.tiltXDeg - line.tiltXDeg) > 12f
                ) continue

                val hOverlap = minOf(rect.right, g.bounds.right) - maxOf(rect.left, g.bounds.left)
                val minWidth = minOf(rect.width(), g.bounds.width()).coerceAtLeast(1)
                val overlapRatio = hOverlap.toFloat() / minWidth
                val leftAligned = abs(rect.left - g.bounds.left) <= avgH * 2.4f
                val rightAligned = abs(rect.right - g.bounds.right) <= avgH * 2.4f
                val centerAligned = abs(rect.centerX() - g.bounds.centerX()) <= avgH * 2.4f

                val columnAligned = overlapRatio >= 0.60f ||
                    (overlapRatio >= 0.25f && (leftAligned || rightAligned || centerAligned))
                if (!columnAligned) continue

                val alignPenalty = minOf(
                    abs(rect.left - g.bounds.left),
                    abs(rect.centerX() - g.bounds.centerX()),
                    abs(rect.right - g.bounds.right)
                ) * 0.25f
                val score = abs(vGap) + alignPenalty
                if (score < bestScore) {
                    bestScore = score
                    bestGroupIdx = idx
                }
            }

            if (bestGroupIdx >= 0) {
                val target = groups[bestGroupIdx]
                target.lines.add(line)
                target.bounds.union(rect)
            } else {
                groups.add(OpenGroup(mutableListOf(line), Rect(rect)))
            }
        }

        return groups
            .sortedWith(
                compareBy<OpenGroup> { it.bounds.top / 32 }
                    .thenBy { it.bounds.left }
            )
            .map { it.lines }
    }

    internal fun joinLinesUsingGeometry(groupLines: List<CandidateOcrLine>, blockBounds: Rect): String {
        if (groupLines.isEmpty()) return ""
        val trimmedPieces = groupLines.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (trimmedPieces.isEmpty()) return ""
        if (trimmedPieces.size == 1) return trimmedPieces[0]

        val widths = groupLines
            .filter { it.text.trim().isNotEmpty() }
            .map { it.boundingBox.width().coerceAtLeast(1) }
        val blockW = blockBounds.width().coerceAtLeast(widths.maxOrNull() ?: 1)
        val segments = segmentMultilineForTranslation(
            rawText = trimmedPieces.joinToString("\n"),
            sourceLines = trimmedPieces,
            lineWidthsPx = widths,
            blockWidthPx = blockW
        )
        return buildString {
            for (seg in segments) {
                if (isNotEmpty()) append(seg.separatorBefore)
                append(seg.prefix)
                append(seg.body)
            }
        }
    }

    fun cleanTextForLanguageId(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.lineSequence()
            .map { line ->
                line.trim()
                    .replace(Regex("^[>›•\\-*]+\\s*"), "")
                    .replace(Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("@[\\w.]+"), "")
                    .replace(Regex("\\b\\d{1,2}:\\d{2}(?:\\s?[AaPp][Mm])?\\b"), "")
                    .trim()
            }
            .filter { it.any { ch -> ch.isLetter() } }
            .joinToString(" ")
            .trim()
    }

    fun splitPrefixForTranslation(line: String): Pair<String, String> {
        val trimmed = line.trim()
        val match = Regex("^([>›]+|[•\\-*]|\\d+[.)])\\s*(.*)$").find(trimmed)
        if (match != null) {
            val marker = match.groupValues[1]
            val body = match.groupValues[2].trim()
            if (body.isNotEmpty()) {
                return "$marker " to body
            }
        }
        return "" to trimmed
    }

    private fun isQuoteMarkerLine(trimmed: String): Boolean =
        trimmed.startsWith(">") || trimmed.startsWith("›")

    private fun isListItemLine(trimmed: String): Boolean =
        isQuoteMarkerLine(trimmed) ||
            trimmed.startsWith("•") ||
            trimmed.startsWith("- ") ||
            trimmed.startsWith("* ") ||
            Regex("^\\d+[.)]\\s+.*").matches(trimmed)

    private fun isHyphenatedWrap(prev: String, cur: String): Boolean {
        if (prev.length < 3 || cur.length < 2) return false
        if (prev.last() != '-') return false
        val beforeHyphen = prev[prev.length - 2]
        val firstNext = cur[0]
        return beforeHyphen.isLetter() && beforeHyphen.code <= 0x024F &&
            firstNext.isLetter() && firstNext.isLowerCase()
    }

    private fun isSentenceTerminalChar(ch: Char): Boolean =
        ch == '.' || ch == '!' || ch == '?' || ch == '。' || ch == '！' || ch == '？' || ch == '…'

    private fun isContinuationTrailingChar(ch: Char): Boolean =
        ch == ',' || ch == '、' || ch == '，' || ch == ';' || ch == '；' ||
            ch == '—' || ch == '–' || ch == '(' || ch == '[' || ch == '«' || ch == '/'

    private fun hasCjkOrThai(text: String): Boolean = text.any { ch ->
        val c = ch.code
        isCjkChar(ch) || c in 0x0E00..0x0E7F
    }

    private fun shouldUnwrapLinePair(
        prevBody: String,
        curRawTrimmed: String,
        colWidthChars: Int,
        prevWidthPx: Int?,
        blockWidthPx: Int?
    ): Boolean {
        if (prevBody.isBlank() || curRawTrimmed.isBlank()) return false
        if (isListItemLine(curRawTrimmed)) return false
        if (isQuoteMarkerLine(prevBody)) return false

        val (_, curBody) = splitPrefixForTranslation(curRawTrimmed)
        if (curBody.isBlank()) return false
        if (isHyphenatedWrap(prevBody, curBody)) return true

        val firstCur = curBody.first()
        val lastPrev = prevBody.last()

        // Continuing mid-word/clause onto lowercase or punctuation
        if (firstCur.isLetter() && firstCur.isLowerCase() && !prevBody.endsWith(":")) return true
        if (lastPrev in charArrayOf(',', '、', '，', ';', '；', '—', '–', '(', '[', '«', '/')) return true
        if (prevBody.endsWith(" -")) return true

        // Explicit heading/prompt ending with colon stays separate unless continuation lowercase handled above
        if (lastPrev == ':') return false

        // Two short menu/button labels (e.g. "Save changes\nCancel", "Open Daily\n9:00 AM") stay separate
        val prevWords = prevBody.split(Regex("\\s+")).size
        val curWords = curBody.split(Regex("\\s+")).size
        if (colWidthChars <= 20 && prevWords <= 2 && curWords <= 2 && !isSentenceTerminalChar(lastPrev) && !hasCjkOrThai(prevBody)) {
            return false
        }

        val geomFullRatio = if (prevWidthPx != null && blockWidthPx != null && blockWidthPx > 0) {
            prevWidthPx.toFloat() / blockWidthPx.toFloat()
        } else {
            null
        }

        if (hasCjkOrThai(prevBody) || hasCjkOrThai(curBody)) {
            if (isSentenceTerminalChar(lastPrev)) {
                return (geomFullRatio != null && geomFullRatio >= 0.74f) ||
                    prevBody.length >= (colWidthChars * 0.78f)
            }
            return (geomFullRatio != null && geomFullRatio >= 0.65f) ||
                prevBody.length >= 6 && prevBody.length >= (colWidthChars * 0.65f)
        }

        val nextFirstTokenLen = curBody.takeWhile { !it.isWhitespace() }.length
        val wouldHaveOverflowedCol = (prevBody.length + 1 + nextFirstTokenLen) >= (colWidthChars - 2)
        val lineLooksFilled = (geomFullRatio != null && geomFullRatio >= 0.68f) ||
            (prevBody.length >= (colWidthChars * 0.68f) && wouldHaveOverflowedCol)

        if (isSentenceTerminalChar(lastPrev)) {
            // Keep sentence boundary together in paragraph only if prev line filled near the right margin
            return lineLooksFilled
        }

        return lineLooksFilled || (prevBody.length >= 26 && wouldHaveOverflowedCol)
    }

    internal fun segmentMultilineForTranslation(
        rawText: String,
        sourceLines: List<String> = emptyList(),
        lineWidthsPx: List<Int> = emptyList(),
        blockWidthPx: Int = 0
    ): List<MultilineTranslationSegment> {
        val rawLines = if (sourceLines.isNotEmpty() && lineWidthsPx.size == sourceLines.size) {
            sourceLines
        } else {
            rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        }
        if (rawLines.isEmpty()) return emptyList()

        // Split into blank-line chunks first so paragraph gaps are always respected
        val chunks = mutableListOf<List<Pair<String, Int?>>>()
        var currentChunk = mutableListOf<Pair<String, Int?>>()
        for (i in rawLines.indices) {
            val trimmed = rawLines[i].trim()
            val w = if (lineWidthsPx.size == rawLines.size) lineWidthsPx[i] else null
            if (trimmed.isEmpty()) {
                if (currentChunk.isNotEmpty()) {
                    chunks.add(currentChunk)
                    currentChunk = mutableListOf()
                }
            } else {
                currentChunk.add(trimmed to w)
            }
        }
        if (currentChunk.isNotEmpty()) chunks.add(currentChunk)
        if (chunks.isEmpty()) return emptyList()

        val result = mutableListOf<MultilineTranslationSegment>()
        for ((chunkIdx, chunk) in chunks.withIndex()) {
            val colWidthChars = chunk.maxOf { (line, _) -> splitPrefixForTranslation(line).second.length }.coerceAtLeast(1)
            val effectiveBlockPx = if (blockWidthPx > 0) blockWidthPx else chunk.mapNotNull { it.second }.maxOrNull() ?: 0

            var pendingPrefix = ""
            var pendingBody = StringBuilder()
            var prevLineWidthPx: Int? = null

            fun flushSegment(separator: String) {
                val b = pendingBody.toString().trim()
                if (b.isNotEmpty() || pendingPrefix.isNotEmpty()) {
                    result.add(
                        MultilineTranslationSegment(
                            prefix = pendingPrefix,
                            body = b,
                            separatorBefore = if (result.isEmpty()) "" else separator
                        )
                    )
                }
                pendingPrefix = ""
                pendingBody = StringBuilder()
            }

            var nextSeparator = if (chunkIdx == 0) "" else "\n\n"
            for ((line, wPx) in chunk) {
                if (pendingBody.isEmpty()) {
                    val (pfx, body) = splitPrefixForTranslation(line)
                    pendingPrefix = pfx
                    pendingBody.append(body)
                    prevLineWidthPx = wPx
                } else {
                    val prevStr = pendingBody.toString()
                    val lastSegmentLine = prevStr.substringAfterLast('\n')
                    val unwrap = shouldUnwrapLinePair(
                        prevBody = if (pendingPrefix.isNotEmpty()) "$pendingPrefix$lastSegmentLine" else lastSegmentLine,
                        curRawTrimmed = line,
                        colWidthChars = colWidthChars,
                        prevWidthPx = prevLineWidthPx,
                        blockWidthPx = effectiveBlockPx
                    )
                    if (unwrap) {
                        val (_, curBody) = splitPrefixForTranslation(line)
                        if (isHyphenatedWrap(prevStr, curBody)) {
                            pendingBody.deleteCharAt(pendingBody.length - 1)
                            pendingBody.append(curBody)
                        } else {
                            val prevLast = prevStr.last()
                            val curFirst = curBody.first()
                            if (!(isCjkChar(prevLast) && isCjkChar(curFirst))) {
                                pendingBody.append(' ')
                            }
                            pendingBody.append(curBody)
                        }
                        prevLineWidthPx = wPx
                    } else {
                        flushSegment(nextSeparator)
                        nextSeparator = "\n"
                        val (pfx, body) = splitPrefixForTranslation(line)
                        pendingPrefix = pfx
                        pendingBody.append(body)
                        prevLineWidthPx = wPx
                    }
                }
            }
            flushSegment(nextSeparator)
        }
        return result
    }

    internal fun splitIntoTranslationChunks(text: String, maxChunkChars: Int = 220): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length <= maxChunkChars) return listOf(trimmed)

        val sentences = mutableListOf<String>()
        val cur = StringBuilder()
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            cur.append(ch)
            val isEndPunct = isSentenceTerminalChar(ch)
            val nextIsBoundary = i == trimmed.lastIndex ||
                trimmed[i + 1].isWhitespace() ||
                isCjkChar(ch)
            if (isEndPunct && nextIsBoundary && cur.length >= 18) {
                sentences.add(cur.toString().trim())
                cur.clear()
            }
        }
        if (cur.isNotBlank()) {
            sentences.add(cur.toString().trim())
        }
        if (sentences.size <= 1) return listOf(trimmed)

        val batches = mutableListOf<String>()
        val batch = StringBuilder()
        for (s in sentences) {
            if (batch.isEmpty()) {
                batch.append(s)
            } else if (batch.length + 1 + s.length <= maxChunkChars) {
                val sep = if (isCjkChar(batch[batch.length - 1]) && isCjkChar(s[0])) "" else " "
                batch.append(sep).append(s)
            } else {
                batches.add(batch.toString())
                batch.clear()
                batch.append(s)
            }
        }
        if (batch.isNotEmpty()) batches.add(batch.toString())
        return batches
    }

    fun shouldTranslateLineByLine(lines: List<String>): Boolean {
        val cleaned = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.size <= 1) return false
        val quoteOrBulletCount = cleaned.count { isListItemLine(it) }
        if (quoteOrBulletCount >= 2) return true
        val segments = segmentMultilineForTranslation(cleaned.joinToString("\n"), cleaned)
        return segments.size == cleaned.size
    }

    private suspend fun translatePreservingQuoteLines(
        translator: com.google.mlkit.nl.translate.Translator,
        rawText: String,
        sourceLines: List<String>
    ): String {
        val segments = segmentMultilineForTranslation(rawText = rawText, sourceLines = sourceLines)
        if (segments.isEmpty()) return rawText.trim()

        val sb = StringBuilder()
        for (seg in segments) {
            if (sb.isNotEmpty()) sb.append(seg.separatorBefore)
            if (seg.body.isBlank()) {
                sb.append(seg.prefix.trimEnd())
                continue
            }
            val chunks = splitIntoTranslationChunks(seg.body)
            val translatedChunks = ArrayList<String>(chunks.size)
            for (chunk in chunks) {
                val piece = translator.translate(chunk).awaitTask().trim()
                translatedChunks.add(piece.ifBlank { chunk })
            }
            val combinedBody = buildString {
                for (piece in translatedChunks) {
                    if (isNotEmpty()) {
                        val p = this[length - 1]
                        val n = piece[0]
                        if (!(isCjkChar(p) && isCjkChar(n))) append(' ')
                    }
                    append(piece)
                }
            }.ifBlank { seg.body }
            if (seg.prefix.isNotEmpty()) {
                sb.append(seg.prefix).append(combinedBody)
            } else {
                sb.append(combinedBody)
            }
        }
        return sb.toString().trim()
    }

    private fun joinLinesIntelligently(lines: List<String>): String {
        if (lines.isEmpty()) return ""
        val cleaned = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        val segments = segmentMultilineForTranslation(cleaned.joinToString("\n"), cleaned)
        return buildString {
            for (seg in segments) {
                if (isNotEmpty()) append(seg.separatorBefore)
                append(seg.prefix)
                append(seg.body)
            }
        }
    }

    private fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return code in 0x3040..0x30FF || // Hiragana & Katakana
            code in 0x4E00..0x9FFF ||    // CJK Unified Ideographs
            code in 0x3400..0x4DBF ||
            code in 0xAC00..0xD7AF       // Hangul
    }

    private fun sampleBlockColors(bitmap: Bitmap, rect: Rect): Pair<Int, Int> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 2 || h <= 2) return 0xFF141419.toInt() to 0xFFF8FAFC.toInt()

        val l = rect.left.coerceIn(0, w - 1)
        val t = rect.top.coerceIn(0, h - 1)
        val r = rect.right.coerceIn(l, w - 1)
        val b = rect.bottom.coerceIn(t, h - 1)

        val borderOut = 3
        val topY = (t - borderOut).coerceIn(0, h - 1)
        val botY = (b + borderOut).coerceIn(0, h - 1)
        val leftX = (l - borderOut).coerceIn(0, w - 1)
        val rightX = (r + borderOut).coerceIn(0, w - 1)
        val midX = ((l + r) / 2).coerceIn(0, w - 1)
        val midY = ((t + b) / 2).coerceIn(0, h - 1)
        val q1X = (l + (r - l) / 4).coerceIn(0, w - 1)
        val q3X = (l + (r - l) * 3 / 4).coerceIn(0, w - 1)

        val bgCoords = listOf(
            leftX to topY, q1X to topY, midX to topY, q3X to topY, rightX to topY,
            leftX to botY, q1X to botY, midX to botY, q3X to botY, rightX to botY,
            leftX to midY, rightX to midY
        )
        val rs = IntArray(bgCoords.size)
        val gs = IntArray(bgCoords.size)
        val bs = IntArray(bgCoords.size)
        for (i in bgCoords.indices) {
            val px = bitmap.getPixel(bgCoords[i].first, bgCoords[i].second)
            rs[i] = AndroidColor.red(px)
            gs[i] = AndroidColor.green(px)
            bs[i] = AndroidColor.blue(px)
        }
        rs.sort()
        gs.sort()
        bs.sort()
        val mid = bgCoords.size / 2
        val bgColor = AndroidColor.rgb(rs[mid], gs[mid], bs[mid])

        // Pick high-contrast foreground color by sampling interior pixels vs WCAG fallback
        var bestFg = bgColor
        var bestContrast = 1.0
        for (row in 1..3) {
            val sy = (t + (b - t) * row / 4).coerceIn(0, h - 1)
            for (col in 1..4) {
                val sx = (l + (r - l) * col / 5).coerceIn(0, w - 1)
                val px = AndroidColor.rgb(
                    AndroidColor.red(bitmap.getPixel(sx, sy)),
                    AndroidColor.green(bitmap.getPixel(sx, sy)),
                    AndroidColor.blue(bitmap.getPixel(sx, sy))
                )
                val c = ColorUtils.calculateContrast(px, bgColor)
                if (c > bestContrast) {
                    bestContrast = c
                    bestFg = px
                }
            }
        }

        val finalFg = if (bestContrast >= 4.5) {
            bestFg
        } else {
            val whiteContrast = ColorUtils.calculateContrast(0xFFF8FAFC.toInt(), bgColor)
            val darkContrast = ColorUtils.calculateContrast(0xFF0E1015.toInt(), bgColor)
            if (whiteContrast >= darkContrast) 0xFFF8FAFC.toInt() else 0xFF0E1015.toInt()
        }

        return bgColor to finalFg
    }

    private fun extractLinesFromMlKitResult(visionText: Text): List<RecognizedTextLine> {
        val lines = mutableListOf<RecognizedTextLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (line.text.isNotBlank()) {
                    lines.add(RecognizedTextLine(text = line.text, boundingBox = box))
                }
            }
        }
        return lines
    }

    private fun overlapRatio(a: Rect, b: Rect): Float {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val intersectionArea = (right - left) * (bottom - top).toFloat()
        val aArea = (a.width() * a.height()).coerceAtLeast(1).toFloat()
        return intersectionArea / aArea
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { exception ->
            if (cont.isActive) cont.resumeWithException(exception)
        }
        addOnCanceledListener {
            cont.cancel()
        }
    }
}
