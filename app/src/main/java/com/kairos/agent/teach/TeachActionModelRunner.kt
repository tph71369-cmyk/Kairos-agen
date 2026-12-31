package com.kairos.agent.teach

import android.content.Context
import android.util.Base64
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale
import kotlin.math.exp

data class TeachModelInput(
    val goal: String,
    val packageName: String,
    val targetText: String = "",
    val contentDesc: String = "",
    val resourceId: String = "",
    val screenTexts: List<String> = emptyList(),
    val actionHint: String = ""
)

data class TeachModelPrediction(
    val actionType: String,
    val confidence: Float,
    val source: String, // "quantized_json", "tflite", "fallback_heuristic"
    val modelPath: String = "",
    val latencyMs: Long = 0L,
    val fallbackReason: String = "",
    val scores: Map<String, Float> = emptyMap()
)

data class LoadedModelInfo(
    val loaded: Boolean,
    val format: String, // "quantized_json", "tflite", "missing"
    val sourcePath: String,
    val version: String,
    val numFeatures: Int,
    val labels: List<String>,
    val note: String = ""
)

/**
 * Lightweight on-device Teach/Replay action router & classifier designed for 4 GB RAM devices
 * (e.g., Redmi Pad SE 4G).
 *
 * Loading priority (strictly capped at [AgentConfig.TEACH_PLANNER_TIMEOUT_MS] = 8 s):
 * 1. Local hot-updated TFLite model (`filesDir/models/kairos_teach_router.tflite`) when TFLite runtime is present.
 * 2. Local hot-updated quantized INT8 JSON model (`filesDir/models/kairos_teach_router.json`).
 * 3. Bundled asset TFLite model (`assets/models/kairos_teach_router.tflite`) when TFLite runtime is present.
 * 4. Bundled asset quantized INT8 JSON model (`assets/models/kairos_teach_router.json`).
 * 5. Deterministic rule-based fallback classifier (0 ms network, never stalls).
 *
 * Feature hashing uses FNV-1a 32-bit identically to `training/train_kairos_teach_router.py`.
 */
class TeachActionModelRunner(
    private val context: Context? = null,
    private val timeoutMs: Long = AgentConfig.TEACH_PLANNER_TIMEOUT_MS,
    private val minConfidence: Float = AgentConfig.TEACH_MODEL_MIN_CONFIDENCE
) {
    private val loadMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var quantizedModel: QuantizedRouterModel? = null

    @Volatile
    private var tfliteHandle: TfliteReflectiveHandle? = null

    @Volatile
    private var modelInfo: LoadedModelInfo = LoadedModelInfo(
        loaded = false,
        format = "missing",
        sourcePath = "",
        version = "",
        numFeatures = DEFAULT_NUM_FEATURES,
        labels = CANONICAL_LABELS
    )

    fun currentModelInfo(): LoadedModelInfo = modelInfo

    /**
     * Loads the model from local storage (`filesDir/models/`) or app assets (`assets/models/`)
     * within the strict timeout. Safe to call repeatedly; cached after first load unless [forceReload] is true.
     */
    suspend fun ensureLoaded(forceReload: Boolean = false): LoadedModelInfo {
        if (initialized && !forceReload) return modelInfo
        val start = System.currentTimeMillis()
        val loaded = withTimeoutOrNull(timeoutMs.coerceIn(500L, 15_000L)) {
            withContext(Dispatchers.IO) {
                loadMutex.withLock {
                    if (initialized && !forceReload) return@withLock modelInfo
                    val info = loadInternal()
                    modelInfo = info
                    initialized = true
                    info
                }
            }
        }
        if (loaded == null) {
            val elapsed = System.currentTimeMillis() - start
            val timeoutInfo = LoadedModelInfo(
                loaded = false,
                format = "missing",
                sourcePath = "",
                version = "",
                numFeatures = DEFAULT_NUM_FEATURES,
                labels = CANONICAL_LABELS,
                note = "Model load timed out after ${elapsed}ms; using deterministic fallback"
            )
            modelInfo = timeoutInfo
            initialized = true
            DebugLog.warn("TeachModel", timeoutInfo.note)
            return timeoutInfo
        }
        return loaded
    }

    /**
     * Predicts the best canonical Teach action (`tap`, `input_text`, `scroll`, `back`, `wait`,
     * `open_app`, `dismiss_dialog`, `copy_text`, `paste_into`) under a strict 8 s timeout.
     */
    suspend fun predict(input: TeachModelInput): TeachModelPrediction {
        val start = System.currentTimeMillis()
        val timedOut = withTimeoutOrNull(timeoutMs.coerceIn(500L, 15_000L)) {
            withContext(Dispatchers.Default) {
                ensureLoaded()
                // 1. Check blocking dialog fast-guard first so popups like "Update contacts?" never drift.
                if (TeachReplayer.findBlockingDialogDismissLabel(input.screenTexts) != null) {
                    return@withContext TeachModelPrediction(
                        actionType = "dismiss_dialog",
                        confidence = 0.99f,
                        source = "fallback_heuristic",
                        modelPath = modelInfo.sourcePath,
                        latencyMs = (System.currentTimeMillis() - start).coerceAtLeast(0L),
                        fallbackReason = "blocking_dialog_guard"
                    )
                }

                // 2. Try reflective TFLite interpreter when present.
                val tf = tfliteHandle
                if (tf != null) {
                    val tfPred = tf.run(input, System.currentTimeMillis() - start)
                    if (tfPred != null && tfPred.confidence >= minConfidence) {
                        return@withContext tfPred
                    }
                }

                // 3. Try INT8 quantized JSON router model (zero native deps, <1 ms).
                val qm = quantizedModel
                if (qm != null) {
                    val pred = qm.predict(input, System.currentTimeMillis() - start)
                    if (pred.confidence >= minConfidence) {
                        return@withContext pred
                    }
                    return@withContext fallbackHeuristic(
                        input = input,
                        startMs = start,
                        reason = "low_confidence(${"%.2f".format(Locale.US, pred.confidence)}<${"%.2f".format(Locale.US, minConfidence)})"
                    )
                }

                // 4. Deterministic fallback if no model file exists or load failed.
                fallbackHeuristic(
                    input = input,
                    startMs = start,
                    reason = modelInfo.note.ifBlank { "no_local_model" }
                )
            }
        }
        if (timedOut == null) {
            return fallbackHeuristic(
                input = input,
                startMs = start,
                reason = "inference_timeout_${timeoutMs}ms"
            )
        }
        return timedOut
    }

    /** Loads a quantized JSON model directly from text (used by unit tests & hot-reload). */
    fun loadFromJsonString(jsonText: String, sourcePath: String = "memory"): LoadedModelInfo {
        val parsed = QuantizedRouterModel.parse(jsonText, sourcePath)
        return if (parsed != null) {
            quantizedModel = parsed
            val info = LoadedModelInfo(
                loaded = true,
                format = "quantized_json",
                sourcePath = sourcePath,
                version = parsed.version,
                numFeatures = parsed.numFeatures,
                labels = parsed.labels,
                note = "Loaded quantized INT8 model (${parsed.labels.size} classes, ${parsed.numFeatures} features)"
            )
            modelInfo = info
            initialized = true
            info
        } else {
            val errInfo = LoadedModelInfo(
                loaded = false,
                format = "missing",
                sourcePath = sourcePath,
                version = "",
                numFeatures = DEFAULT_NUM_FEATURES,
                labels = CANONICAL_LABELS,
                note = "Invalid quantized model JSON"
            )
            modelInfo = errInfo
            initialized = true
            errInfo
        }
    }

    /** Saves an updated quantized model JSON into local app storage and reloads it immediately. */
    suspend fun installLocalModelJson(jsonText: String): Result<LoadedModelInfo> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext Result.failure(IllegalStateException("Context unavailable"))
        val parsed = QuantizedRouterModel.parse(jsonText, "validate")
            ?: return@withContext Result.failure(IllegalArgumentException("Malformed kairos_teach_router.json"))
        runCatching {
            val target = File(ctx.filesDir, AgentConfig.TEACH_MODEL_ASSET_PATH)
            target.parentFile?.mkdirs()
            target.writeText(jsonText, Charsets.UTF_8)
            loadMutex.withLock {
                quantizedModel = parsed.copy(sourcePath = target.absolutePath)
                val info = LoadedModelInfo(
                    loaded = true,
                    format = "quantized_json",
                    sourcePath = target.absolutePath,
                    version = parsed.version,
                    numFeatures = parsed.numFeatures,
                    labels = parsed.labels,
                    note = "Installed local model (${target.length()} bytes)"
                )
                modelInfo = info
                initialized = true
                DebugLog.info("TeachModel", info.note)
                info
            }
        }
    }

    fun close() {
        tfliteHandle?.close()
        tfliteHandle = null
        quantizedModel = null
        initialized = false
    }

    private fun loadInternal(): LoadedModelInfo {
        val ctx = context
            ?: return LoadedModelInfo(
                loaded = false,
                format = "missing",
                sourcePath = "",
                version = "",
                numFeatures = DEFAULT_NUM_FEATURES,
                labels = CANONICAL_LABELS,
                note = "No Android Context; using deterministic fallback"
            )

        // 1. Check local hot-updated TFLite model
        val localTflite = File(ctx.filesDir, AgentConfig.TEACH_MODEL_TFLITE_ASSET_PATH)
        if (localTflite.isFile && localTflite.length() > 0L) {
            val handle = TfliteReflectiveHandle.tryLoadFile(localTflite)
            if (handle != null) {
                tfliteHandle = handle
                return LoadedModelInfo(
                    loaded = true,
                    format = "tflite",
                    sourcePath = localTflite.absolutePath,
                    version = "tflite",
                    numFeatures = DEFAULT_NUM_FEATURES,
                    labels = CANONICAL_LABELS,
                    note = "Loaded TFLite interpreter from local storage"
                )
            }
        }

        // 2. Check local hot-updated quantized JSON model
        val localJson = File(ctx.filesDir, AgentConfig.TEACH_MODEL_ASSET_PATH)
        if (localJson.isFile && localJson.length() > 0L) {
            val text = runCatching { localJson.readText(Charsets.UTF_8) }.getOrNull()
            val parsed = text?.let { QuantizedRouterModel.parse(it, localJson.absolutePath) }
            if (parsed != null) {
                quantizedModel = parsed
                DebugLog.info("TeachModel", "Loaded local quantized model: ${localJson.absolutePath}")
                return LoadedModelInfo(
                    loaded = true,
                    format = "quantized_json",
                    sourcePath = localJson.absolutePath,
                    version = parsed.version,
                    numFeatures = parsed.numFeatures,
                    labels = parsed.labels,
                    note = "Loaded from filesDir"
                )
            }
        }

        // 3. Check bundled asset TFLite model (only activates if org.tensorflow.lite.Interpreter is on classpath)
        val assetTfliteBytes = runCatching {
            ctx.assets.open(AgentConfig.TEACH_MODEL_TFLITE_ASSET_PATH).use { it.readBytes() }
        }.getOrNull()
        if (assetTfliteBytes != null && assetTfliteBytes.isNotEmpty()) {
            val handle = TfliteReflectiveHandle.tryLoadBytes(assetTfliteBytes, "assets/${AgentConfig.TEACH_MODEL_TFLITE_ASSET_PATH}")
            if (handle != null) {
                tfliteHandle = handle
                return LoadedModelInfo(
                    loaded = true,
                    format = "tflite",
                    sourcePath = "assets/${AgentConfig.TEACH_MODEL_TFLITE_ASSET_PATH}",
                    version = "tflite",
                    numFeatures = DEFAULT_NUM_FEATURES,
                    labels = CANONICAL_LABELS,
                    note = "Loaded TFLite interpreter from assets"
                )
            }
        }

        // 4. Check bundled asset quantized JSON model
        val assetJson = runCatching {
            ctx.assets.open(AgentConfig.TEACH_MODEL_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        if (!assetJson.isNullOrBlank()) {
            val parsed = QuantizedRouterModel.parse(assetJson, "assets/${AgentConfig.TEACH_MODEL_ASSET_PATH}")
            if (parsed != null) {
                quantizedModel = parsed
                DebugLog.info("TeachModel", "Loaded bundled quantized model (${parsed.version}, ${parsed.labels.size} classes)")
                return LoadedModelInfo(
                    loaded = true,
                    format = "quantized_json",
                    sourcePath = "assets/${AgentConfig.TEACH_MODEL_ASSET_PATH}",
                    version = parsed.version,
                    numFeatures = parsed.numFeatures,
                    labels = parsed.labels,
                    note = "Loaded from assets"
                )
            }
        }

        val onnxExists = runCatching {
            ctx.assets.open(AgentConfig.TEACH_MODEL_ONNX_ASSET_PATH).use { it.available() > 0 }
        }.getOrDefault(false) || File(ctx.filesDir, AgentConfig.TEACH_MODEL_ONNX_ASSET_PATH).isFile
        val note = if (onnxExists) {
            "ONNX file detected but onnxruntime AAR not bundled; using deterministic fallback"
        } else {
            "No local model file found at ${AgentConfig.TEACH_MODEL_ASSET_PATH}; using deterministic fallback"
        }
        DebugLog.info("TeachModel", note)
        return LoadedModelInfo(
            loaded = false,
            format = "missing",
            sourcePath = "",
            version = "",
            numFeatures = DEFAULT_NUM_FEATURES,
            labels = CANONICAL_LABELS,
            note = note
        )
    }

    /**
     * Exact quantized INT8 hashed-feature linear + softmax classifier.
     * Supports dense INT8 weights encoded as Base64 signed bytes (`weights_int8_b64`) or JSON array.
     */
    data class QuantizedRouterModel(
        val version: String,
        val sourcePath: String,
        val numFeatures: Int,
        val labels: List<String>,
        val weightScale: Float,
        val weightZeroPoint: Int,
        /** Flattened row-major array of shape [numClasses * numFeatures]. */
        val weightsInt8: ByteArray,
        val biases: FloatArray
    ) {
        fun predict(input: TeachModelInput, elapsedBeforeMs: Long): TeachModelPrediction {
            val sparseFeatures = extractHashedFeatures(input, numFeatures)
            val numClasses = labels.size
            val logits = FloatArray(numClasses)
            var maxLogit = Float.NEGATIVE_INFINITY

            for (c in 0 until numClasses) {
                var sum = biases[c]
                val rowOffset = c * numFeatures
                for (entry in sparseFeatures) {
                    val q = weightsInt8[rowOffset + entry.key].toInt()
                    val w = (q - weightZeroPoint) * weightScale
                    sum += w * entry.value
                }
                logits[c] = sum
                if (sum > maxLogit) maxLogit = sum
            }

            var expSum = 0.0
            val probs = FloatArray(numClasses)
            for (c in 0 until numClasses) {
                val e = exp((logits[c] - maxLogit).toDouble())
                probs[c] = e.toFloat()
                expSum += e
            }
            val invSum = if (expSum > 0.0) (1.0 / expSum).toFloat() else 0f
            var bestIdx = 0
            var bestProb = -1f
            val scoreMap = linkedMapOf<String, Float>()
            for (c in 0 until numClasses) {
                val p = probs[c] * invSum
                scoreMap[labels[c]] = p
                if (p > bestProb) {
                    bestProb = p
                    bestIdx = c
                }
            }
            return TeachModelPrediction(
                actionType = labels[bestIdx],
                confidence = bestProb.coerceIn(0f, 1f),
                source = "quantized_json",
                modelPath = sourcePath,
                latencyMs = elapsedBeforeMs.coerceAtLeast(0L),
                scores = scoreMap
            )
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is QuantizedRouterModel) return false
            return version == other.version &&
                sourcePath == other.sourcePath &&
                numFeatures == other.numFeatures &&
                labels == other.labels &&
                weightScale == other.weightScale &&
                weightZeroPoint == other.weightZeroPoint &&
                weightsInt8.contentEquals(other.weightsInt8) &&
                biases.contentEquals(other.biases)
        }

        override fun hashCode(): Int {
            var result = version.hashCode()
            result = 31 * result + sourcePath.hashCode()
            result = 31 * result + numFeatures
            result = 31 * result + labels.hashCode()
            result = 31 * result + weightScale.hashCode()
            result = 31 * result + weightZeroPoint
            result = 31 * result + weightsInt8.contentHashCode()
            result = 31 * result + biases.contentHashCode()
            return result
        }

        companion object {
            fun parse(rawJson: String, sourcePath: String): QuantizedRouterModel? = runCatching {
                val obj = JSONObject(rawJson.trim())
                if (obj.optString("format") != MODEL_FORMAT_VERSION) return null
                val numFeatures = obj.optInt("num_features", DEFAULT_NUM_FEATURES)
                if (numFeatures !in 32..32_768) return null
                val labelsArr = obj.optJSONArray("labels") ?: return null
                val labels = buildList {
                    for (i in 0 until labelsArr.length()) {
                        val lbl = labelsArr.optString(i).trim()
                        if (lbl.isNotEmpty()) add(lbl)
                    }
                }
                if (labels.isEmpty()) return null
                val expectedWeights = labels.size * numFeatures
                val scale = obj.optDouble("weight_scale", 0.0).toFloat()
                if (scale <= 0f || scale.isNaN() || scale.isInfinite()) return null
                val zeroPoint = obj.optInt("weight_zero_point", 0)

                val weightsBytes: ByteArray = when {
                    obj.has("weights_int8_b64") && !obj.isNull("weights_int8_b64") -> {
                        val b64 = obj.getString("weights_int8_b64")
                        decodeBase64Compat(b64)
                    }
                    obj.has("weights_int8") && !obj.isNull("weights_int8") -> {
                        val arr = obj.getJSONArray("weights_int8")
                        ByteArray(arr.length()) { i -> arr.getInt(i).coerceIn(-128, 127).toByte() }
                    }
                    else -> return null
                }
                if (weightsBytes.size != expectedWeights) return null

                val biasArr = obj.optJSONArray("biases") ?: return null
                if (biasArr.length() != labels.size) return null
                val biases = FloatArray(labels.size) { i -> biasArr.getDouble(i).toFloat() }

                QuantizedRouterModel(
                    version = obj.optString("version", "1.0.0"),
                    sourcePath = sourcePath,
                    numFeatures = numFeatures,
                    labels = labels,
                    weightScale = scale,
                    weightZeroPoint = zeroPoint,
                    weightsInt8 = weightsBytes,
                    biases = biases
                )
            }.getOrNull()

            private fun decodeBase64Compat(b64: String): ByteArray = try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (_: Throwable) {
                java.util.Base64.getDecoder().decode(b64.trim())
            }
        }
    }

    /** Optional reflection wrapper for TensorFlow Lite Interpreter when the AAR is added later. */
    private class TfliteReflectiveHandle(
        private val interpreter: Any,
        private val sourcePath: String
    ) {
        fun run(input: TeachModelInput, elapsedBeforeMs: Long): TeachModelPrediction? = runCatching {
            val dense = FloatArray(DEFAULT_NUM_FEATURES)
            val sparse = extractHashedFeatures(input, DEFAULT_NUM_FEATURES)
            sparse.forEach { (idx, value) -> dense[idx] = value }
            val inputBatch = arrayOf(dense)
            val outputBatch = Array(1) { FloatArray(CANONICAL_LABELS.size) }
            val runMethod = interpreter.javaClass.getMethod("run", Any::class.java, Any::class.java)
            runMethod.invoke(interpreter, inputBatch, outputBatch)
            val probs = outputBatch[0]
            var bestIdx = 0
            var bestProb = -1f
            val scores = linkedMapOf<String, Float>()
            for (i in CANONICAL_LABELS.indices) {
                val p = probs.getOrElse(i) { 0f }
                scores[CANONICAL_LABELS[i]] = p
                if (p > bestProb) {
                    bestProb = p
                    bestIdx = i
                }
            }
            TeachModelPrediction(
                actionType = CANONICAL_LABELS[bestIdx],
                confidence = bestProb.coerceIn(0f, 1f),
                source = "tflite",
                modelPath = sourcePath,
                latencyMs = elapsedBeforeMs.coerceAtLeast(0L),
                scores = scores
            )
        }.getOrNull()

        fun close() {
            runCatching {
                interpreter.javaClass.getMethod("close").invoke(interpreter)
            }
        }

        companion object {
            private const val TFLITE_CLASS = "org.tensorflow.lite.Interpreter"

            fun tryLoadFile(file: File): TfliteReflectiveHandle? = runCatching {
                val cls = Class.forName(TFLITE_CLASS)
                val ctor = cls.getConstructor(ByteBuffer::class.java)
                val mapped = FileInputStream(file).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
                }
                TfliteReflectiveHandle(ctor.newInstance(mapped), file.absolutePath)
            }.getOrNull()

            fun tryLoadBytes(bytes: ByteArray, sourcePath: String): TfliteReflectiveHandle? = runCatching {
                val cls = Class.forName(TFLITE_CLASS)
                val ctor = cls.getConstructor(ByteBuffer::class.java)
                val direct = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
                direct.put(bytes)
                direct.flip()
                TfliteReflectiveHandle(ctor.newInstance(direct), sourcePath)
            }.getOrNull()
        }
    }

    companion object {
        const val MODEL_FORMAT_VERSION = "kairos_teach_router_int8_v1"
        const val DEFAULT_NUM_FEATURES = 2048

        val CANONICAL_LABELS: List<String> = listOf(
            "tap",
            "input_text",
            "scroll",
            "back",
            "wait",
            "open_app",
            "dismiss_dialog",
            "copy_text",
            "paste_into"
        )

        /**
         * FNV-1a 32-bit hash identical to Python `fnv1a_32(s)` in `training/train_kairos_teach_router.py`.
         */
        fun fnv1a32(text: String): Int {
            var hash = 0x811c9dc5.toInt()
            val bytes = text.toByteArray(Charsets.UTF_8)
            for (b in bytes) {
                hash = hash xor (b.toInt() and 0xFF)
                hash *= 0x01000193
            }
            return hash and 0x7FFFFFFF
        }

        /**
         * Deterministic sparse feature extractor matching Python training script 1:1.
         */
        fun extractHashedFeatures(input: TeachModelInput, numFeatures: Int = DEFAULT_NUM_FEATURES): Map<Int, Float> {
            val counts = linkedMapOf<Int, Float>()
            fun addToken(token: String, weight: Float = 1.0f) {
                val clean = token.trim().lowercase(Locale.US)
                if (clean.isEmpty()) return
                val idx = fnv1a32(clean) % numFeatures
                counts[idx] = (counts[idx] ?: 0f) + weight
            }

            if (input.packageName.isNotBlank()) {
                addToken("pkg:${input.packageName}", 2.0f)
            }
            if (input.actionHint.isNotBlank()) {
                addToken("act:${input.actionHint}", 2.2f)
            }
            if (input.resourceId.isNotBlank()) {
                val tail = input.resourceId.substringAfterLast("/")
                addToken("res:$tail", 2.0f)
            }

            val wordSplitter = Regex("""[^a-z0-9_]+""")
            fun addWords(prefix: String, text: String, weight: Float) {
                if (text.isBlank()) return
                text.lowercase(Locale.US)
                    .split(wordSplitter)
                    .filter { it.length >= 2 }
                    .take(24)
                    .forEach { w -> addToken("$prefix:$w", weight) }
            }

            addWords("g", input.goal, 1.5f)
            addWords("t", input.targetText, 1.8f)
            addWords("d", input.contentDesc, 1.6f)
            if (input.screenTexts.isNotEmpty()) {
                addWords("s", input.screenTexts.take(12).joinToString(" "), 0.7f)
            }

            val compact = "${input.targetText} ${input.contentDesc}".trim().lowercase(Locale.US)
            if (compact.length >= 3) {
                val capped = compact.take(48)
                for (i in 0..(capped.length - 3)) {
                    val gram = capped.substring(i, i + 3)
                    if (gram.isNotBlank()) addToken("c3:$gram", 0.35f)
                }
            }

            // L2-normalize so longer screen text does not overwhelm crisp field labels.
            var normSq = 0.0
            counts.values.forEach { v -> normSq += (v * v).toDouble() }
            if (normSq <= 0.0) return emptyMap()
            val invNorm = (1.0 / kotlin.math.sqrt(normSq)).toFloat()
            return counts.mapValues { (_, v) -> v * invNorm }
        }

        fun fallbackHeuristic(
            input: TeachModelInput,
            startMs: Long = System.currentTimeMillis(),
            reason: String = "heuristic"
        ): TeachModelPrediction {
            val combined = buildString {
                append(input.actionHint).append(' ')
                append(input.targetText).append(' ')
                append(input.contentDesc).append(' ')
                append(input.resourceId).append(' ')
                append(input.goal)
            }.lowercase(Locale.US)

            val predicted = when {
                TeachReplayer.findBlockingDialogDismissLabel(input.screenTexts) != null -> "dismiss_dialog"
                input.actionHint.equals("input_text", true) || input.actionHint.equals("type", true) ||
                    "search_src_text" in combined || "edit_text" in combined || "type " in combined || "enter " in combined -> "input_text"
                input.actionHint.equals("paste_into", true) || "paste" in combined -> "paste_into"
                input.actionHint.equals("copy_text", true) || "copy" in combined -> "copy_text"
                input.actionHint.equals("scroll", true) || "scroll" in combined || "swipe" in combined -> "scroll"
                input.actionHint.equals("back", true) || "press back" in combined || "go back" in combined -> "back"
                input.actionHint.equals("wait", true) || "wait" in combined -> "wait"
                input.actionHint.equals("open_app", true) || "open " in combined || "launch " in combined -> "open_app"
                else -> "tap"
            }

            return TeachModelPrediction(
                actionType = predicted,
                confidence = if (reason == "blocking_dialog_guard") 0.99f else 0.40f,
                source = "fallback_heuristic",
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                fallbackReason = reason
            )
        }
    }
}
