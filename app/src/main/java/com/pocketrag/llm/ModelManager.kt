package com.pocketrag.llm

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

private const val GB = 1024.0 * 1024.0 * 1024.0
private const val MB = 1024L * 1024L

data class ModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val paramsB: Double,
    val minRamGb: Double,
    val note: String
)

data class DeviceStats(
    val totalRamGb: Double,
    val availRamGb: Double,
    val totalStorageGb: Double,
    val freeStorageGb: Double,
    val freeStorageBytes: Long,
    val cpuCores: Int,
    val abi: String
)

sealed interface DownloadState {
    data class Progress(val downloaded: Long, val total: Long) : DownloadState {
        val fraction: Float
            get() = if (total <= 0L) 0f else (downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f)
    }

    data class Done(val file: File) : DownloadState
    data class Failed(val message: String) : DownloadState
}

class ModelManager(private val context: Context) {

    /**
     * Curated GGUF models (Q4_K_M). Sizes are the exact server sizes so the
     * downloader can show progress and validate the finished file.
     */
    val models = listOf(
        ModelSpec(
            id = "qwen-0.5b",
            displayName = "Qwen2.5 0.5B Instruct",
            fileName = "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf",
            url = "https://huggingface.co/bartowski/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf",
            sizeBytes = 397_808_192L,
            paramsB = 0.5,
            minRamGb = 1.5,
            note = "Smallest and fastest. Best for 2 GB budget phones."
        ),
        ModelSpec(
            id = "gemma-1b",
            displayName = "Gemma 3 1B IT",
            fileName = "google_gemma-3-1b-it-Q4_K_M.gguf",
            url = "https://huggingface.co/bartowski/google_gemma-3-1b-it-GGUF/resolve/main/google_gemma-3-1b-it-Q4_K_M.gguf",
            sizeBytes = 806_058_496L,
            paramsB = 1.0,
            minRamGb = 2.5,
            note = "Best quality per MB. Good all-rounder for 3-4 GB phones."
        ),
        ModelSpec(
            id = "qwen-1.5b",
            displayName = "Qwen2.5 1.5B Instruct",
            fileName = "Qwen2.5-1.5B-Instruct-Q4_K_M.gguf",
            url = "https://huggingface.co/bartowski/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-1.5B-Instruct-Q4_K_M.gguf",
            sizeBytes = 986_048_768L,
            paramsB = 1.5,
            minRamGb = 4.0,
            note = "Noticeably better answers. Fits most 6 GB phones."
        ),
        ModelSpec(
            id = "llama-3b",
            displayName = "Llama 3.2 3B Instruct",
            fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            url = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            sizeBytes = 2_019_377_696L,
            paramsB = 3.0,
            minRamGb = 6.5,
            note = "Best answers. Needs a flagship phone with 8 GB+ RAM."
        )
    )

    fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun localModelFile(spec: ModelSpec): File = File(modelsDir(), spec.fileName)

    fun isDownloaded(spec: ModelSpec): Boolean {
        val file = localModelFile(spec)
        // Sizes are exact Hugging Face server sizes; a truncated/corrupt .gguf
        // must not count as downloaded just because it is mostly there.
        return file.isFile && file.length() == spec.sizeBytes
    }

    fun downloadedModels(): List<ModelSpec> = models.filter { isDownloaded(it) }

    fun delete(spec: ModelSpec) {
        localModelFile(spec).delete()
        File(modelsDir(), spec.fileName + ".part").delete()
    }

    fun deviceStats(): DeviceStats {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val stat = StatFs(context.filesDir.absolutePath)
        val totalStorage = stat.blockCountLong * stat.blockSizeLong
        val freeStorage = stat.availableBlocksLong * stat.blockSizeLong
        return DeviceStats(
            totalRamGb = round1(mem.totalMem / GB),
            availRamGb = round1(mem.availMem / GB),
            totalStorageGb = round1(totalStorage / GB),
            freeStorageGb = round1(freeStorage / GB),
            freeStorageBytes = freeStorage,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        )
    }

    /**
     * Picks the largest model that fits the device's total RAM, while keeping
     * the choice sensible for the CPU core count. Never returns a model that
     * needs more RAM than the phone has (unless nothing fits at all).
     */
    fun recommend(stats: DeviceStats): ModelSpec {
        val ramPool = models.filter { it.minRamGb <= stats.totalRamGb }
        if (ramPool.isEmpty()) {
            // Nothing officially fits; suggest the smallest as a last resort.
            return models.minByOrNull { it.sizeBytes }!!
        }
        val cpuCap = when {
            stats.cpuCores <= 4 -> 1.5
            stats.cpuCores <= 6 -> 2.0
            else -> 4.0
        }
        val cpuPool = ramPool.filter { it.paramsB <= cpuCap }.ifEmpty { ramPool }
        val storagePool = cpuPool.filter { it.sizeBytes + 150L * MB <= stats.freeStorageBytes }
        return (storagePool.ifEmpty { cpuPool }).maxByOrNull { it.paramsB }
            ?: models.minByOrNull { it.sizeBytes }!!
    }

    fun download(spec: ModelSpec): Flow<DownloadState> = flow {
        val dir = modelsDir()
        val target = File(dir, spec.fileName)
        val part = File(dir, spec.fileName + ".part")

        if (isDownloaded(spec)) {
            emit(DownloadState.Done(target))
            return@flow
        }
        if (dir.usableSpace < spec.sizeBytes + 100L * MB) {
            emit(DownloadState.Failed("Not enough free storage. Free up ${formatMb(spec.sizeBytes)} and try again."))
            return@flow
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(spec.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketRAG/1.0 (Android)")
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                emit(DownloadState.Failed("Download failed (HTTP $code). Check your connection."))
                return@flow
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: spec.sizeBytes
            var copied = 0L
            var lastEmit = 0L

            conn.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (copied - lastEmit >= 512 * 1024 || copied == total) {
                            emit(DownloadState.Progress(copied, total))
                            lastEmit = copied
                        }
                    }
                    output.flush()
                }
            }

            if (part.length() != spec.sizeBytes) {
                val reason = if (part.length() < spec.sizeBytes) {
                    "Download was incomplete. Try again."
                } else {
                    "Downloaded file size did not match the expected model size. Try again."
                }
                part.delete()
                emit(DownloadState.Failed(reason))
                return@flow
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.delete()
                emit(DownloadState.Failed("Could not save the model file."))
                return@flow
            }
            emit(DownloadState.Done(target))
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: Exception) {
            part.delete()
            emit(DownloadState.Failed(e.message ?: "Download failed. Check your connection."))
        } finally {
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun round1(value: Double): Double = (value * 10).roundToInt() / 10.0

    private fun formatMb(bytes: Long): String = "${(bytes / MB)} MB"
}
