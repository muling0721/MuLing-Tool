package com.ncmdump.app

import android.content.Context
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import java.io.File

object FfmpegHelper {

    val audioFormats = listOf("mp3", "wav", "aac", "flac", "ogg", "m4a", "opus", "wma")
    private val losslessFormats = setOf("wav", "flac")

    /** 原生库是否可用；不可用时返回具体原因（哪个库加载失败、报了什么） */
    private var probed = false
    private var probeResult: String? = null

    private fun nativeError(context: Context?): String? {
        if (!probed) {
            probed = true
            preloadCppRuntime(context)
            probeResult = probeNative()
        }
        return probeResult
    }

    /**
     * ffmpeg 的库引用了 libc++_shared 的符号但没写进 DT_NEEDED，
     * 用 System.loadLibrary 加载的库符号不共享，需要先 RTLD_GLOBAL 预加载。
     */
    private fun preloadCppRuntime(context: Context?) {
        val dir = context?.applicationInfo?.nativeLibraryDir ?: return
        val path = File(dir, "libc++_shared.so")
        if (!path.exists()) return
        runCatching { NcmCrypt.nativeGlobalLoad(path.absolutePath) }
    }

    private fun probeNative(): String? {
        val first = runCatching { com.arthenica.ffmpegkit.FFmpegKitConfig.getFFmpegVersion() }
            .exceptionOrNull() ?: return null

        // 逐个加载，定位真正失败的那个库
        val libs = listOf(
            "ffmpegkit_abidetect", "c++_shared", "avutil", "swresample",
            "avcodec", "avformat", "avfilter", "avdevice", "swscale", "ffmpegkit"
        )
        val detail = StringBuilder()
        for (lib in libs) {
            runCatching { System.loadLibrary(lib) }.onFailure { e ->
                detail.append(lib).append(": ").append(e.message ?: e.javaClass.simpleName).append("\n")
            }
        }
        return buildString {
            append(first.message ?: first.javaClass.simpleName)
            if (detail.isNotEmpty()) append("\n").append(detail.toString().trimEnd())
        }
    }

    /** 探测结果写到文件，方便排查 */
    fun writeDiagnostics(context: Context) {
        runCatching {
            File(context.filesDir, "ffmpeg_probe.txt").writeText(nativeError(context) ?: "ok")
        }
    }

    /** 加载不了就直接回报错误，别让异常把进程带走 */
    private inline fun withNative(context: Context?, callback: (Boolean, String?) -> Unit, block: () -> Unit) {
        val error = nativeError(context)
        if (error != null) {
            callback(false, "FFmpeg 不可用：$error")
            return
        }
        try {
            block()
        } catch (t: Throwable) {
            callback(false, t.message ?: "FFmpeg 执行失败")
        }
    }

    private fun getOutputDir(context: Context): File = OutputDir.get(context)

    fun convertAudio(
        context: Context,
        inputUri: Uri,
        outputFormat: String,
        bitrate: String = "192k",
        callback: (Boolean, String?) -> Unit
    ) {
        val inputPath = FileUtils.getPathFromUri(context, inputUri) ?: run {
            callback(false, "无法获取文件路径")
            return
        }
        val inputFile = File(inputPath)
        val outputName = inputFile.nameWithoutExtension + ".$outputFormat"
        val outputFile = File(getOutputDir(context), outputName)

        val cmd = buildString {
            append("-y -i ").append(quotePath(inputPath))
            if (outputFormat !in losslessFormats) {
                append(" -b:a ").append(bitrate)
            }
            append(" ").append(quotePath(outputFile.absolutePath))
        }

        withNative(context, callback) {
            FFmpegKit.executeAsync(cmd) { session ->
                val ok = runCatching { session.returnCode.isValueSuccess }.getOrDefault(false)
                if (ok) {
                    callback(true, outputFile.absolutePath)
                } else {
                    callback(false, session.output ?: "未知错误")
                }
            }
        }
    }

    fun trimAudio(
        context: Context,
        inputUri: Uri,
        startTime: String,
        duration: String,
        outputFormat: String = "mp3",
        callback: (Boolean, String?) -> Unit
    ) {
        val inputPath = FileUtils.getPathFromUri(context, inputUri) ?: run {
            callback(false, "无法获取文件路径")
            return
        }
        val inputFile = File(inputPath)
        val outputName = "${inputFile.nameWithoutExtension}_trim.$outputFormat"
        val outputFile = File(getOutputDir(context), outputName)

        val cmd = "-y -ss $startTime -t $duration -i ${quotePath(inputPath)} ${quotePath(outputFile.absolutePath)}"

        FFmpegKit.executeAsync(cmd) { session ->
            if (session.returnCode.isValueSuccess) {
                callback(true, outputFile.absolutePath)
            } else {
                callback(false, session.output ?: "未知错误")
            }
        }
    }

    fun mergeAudio(
        context: Context,
        inputUris: List<Uri>,
        outputFormat: String = "mp3",
        callback: (Boolean, String?) -> Unit
    ) {
        if (inputUris.size < 2) {
            callback(false, "至少需要两个音频文件")
            return
        }

        val listFile = File(context.cacheDir, "concat_list.txt")
        val sb = StringBuilder()
        val paths = mutableListOf<String>()
        for (uri in inputUris) {
            val path = FileUtils.getPathFromUri(context, uri)
            if (path != null) {
                paths.add(path)
                sb.append("file '").append(path.replace("'", "'\\''")).append("'\n")
            }
        }
        listFile.writeText(sb.toString())

        if (paths.size < 2) {
            callback(false, "无法获取文件路径")
            return
        }

        val outputName = "merged_${System.currentTimeMillis()}.$outputFormat"
        val outputFile = File(getOutputDir(context), outputName)

        val cmd = "-y -f concat -safe 0 -i ${quotePath(listFile.absolutePath)} -c copy ${quotePath(outputFile.absolutePath)}"

        FFmpegKit.executeAsync(cmd) { session ->
            if (session.returnCode.isValueSuccess) {
                listFile.delete()
                callback(true, outputFile.absolutePath)
            } else {
                // copy失败时重新编码
                val cmd2 = "-y -f concat -safe 0 -i ${quotePath(listFile.absolutePath)} ${quotePath(outputFile.absolutePath)}"
                FFmpegKit.executeAsync(cmd2) { session2 ->
                    listFile.delete()
                    if (session2.returnCode.isValueSuccess) {
                        callback(true, outputFile.absolutePath)
                    } else {
                        callback(false, session2.output ?: "未知错误")
                    }
                }
            }
        }
    }

    private fun quotePath(path: String): String {
        return if (path.contains(" ")) "\"$path\"" else path
    }

    fun cancelAll() {
        FFmpegKit.cancel()
    }
}
