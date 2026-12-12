package com.leafdrop.ai.data

import android.Manifest
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import androidx.core.content.FileProvider
import com.leafdrop.ai.BuildConfig
import com.leafdrop.ai.core.BUILTIN_CASES
import com.leafdrop.ai.core.ContactAngleEngine
import com.leafdrop.ai.core.FormulationDataset
import com.leafdrop.ai.core.PhysicalPair
import com.leafdrop.ai.core.loadBuiltinDataset
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/** All methods that access storage must be called on an I/O dispatcher. */
class LocalRepository(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val stateDir = File(appContext.filesDir, "leafdrop_state")

    fun loadActiveCaseKey(): String? = readState(activeCaseFile, {}, String::trim)?.takeIf { it in BUILTIN_CASES }

    fun saveActiveCaseKey(caseKey: String) {
        require(caseKey in BUILTIN_CASES) { "未识别配方案例。" }
        writeStateAtomically(activeCaseFile, caseKey)
    }

    fun loadCustomDataset(caseKey: String, onCorruption: (String) -> Unit = {}): FormulationDataset? =
        readState(datasetFile(caseKey), onCorruption) { json ->
            decodeDatasetJson(json).also { dataset ->
                requireMatchesCase(dataset, caseKey)
            }
        }

    fun saveDataset(dataset: FormulationDataset) {
        requireMatchesCase(dataset, dataset.caseKey)
        writeStateAtomically(datasetFile(dataset.caseKey), encodeDatasetJson(dataset))
    }

    fun resetDataset(caseKey: String): FormulationDataset {
        Files.deleteIfExists(datasetFile(caseKey).toPath())
        return loadBuiltinDataset(caseKey)
    }

    fun loadPhysicalPairs(onCorruption: (String) -> Unit = {}): List<PhysicalPair> =
        readState(physicalPairsFile, onCorruption, ::decodePhysicalPairsJson)
            ?: ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS

    fun savePhysicalPairs(pairs: List<PhysicalPair>) {
        writeStateAtomically(physicalPairsFile, encodePhysicalPairsJson(pairs))
    }

    fun importDataset(uri: Uri, expectedCaseKey: String? = null): FormulationDataset =
        readDataset(uri, expectedCaseKey).also(::saveDataset)

    fun readDataset(uri: Uri, expectedCaseKey: String? = null): FormulationDataset {
        val bytes = try {
            resolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("无法打开所选 CSV 文件。")
        } catch (error: IOException) {
            throw IOException("无法读取所选 CSV 文件，请重新选择。", error)
        } catch (error: SecurityException) {
            throw IOException("无法读取所选 CSV 文件，请重新授权访问。", error)
        }
        return decodeDatasetCsv(bytes, expectedCaseKey)
    }

    fun writeDocument(uri: Uri, bytes: ByteArray) {
        resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
            ?: throw IOException("无法写入所选位置，请重新选择保存位置。")
    }

    fun createShareIntent(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        chooserTitle: String = "分享 LeafDrop AI 文件",
    ): Intent {
        validateFileName(fileName)
        val root = ensureDirectory(File(appContext.cacheDir, "exports"))
        val folder = Files.createTempDirectory(root.toPath(), "share-").toFile()
        val export = File(folder, fileName)
        val uri = try {
            export.writeBytes(bytes)
            FileProvider.getUriForFile(appContext, "${BuildConfig.APPLICATION_ID}.fileprovider", export)
        } catch (error: Exception) {
            export.delete()
            folder.delete()
            throw error
        }
        val target = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(resolver, fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(target, chooserTitle)
    }

    fun saveAnnotatedImageToGallery(fileName: String, pngBytes: ByteArray): Uri {
        validateFileName(fileName)
        require(fileName.endsWith(".png", ignoreCase = true)) { "标注图文件名须以 .png 结尾。" }
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val legacyFile = if (modern) null else reserveLegacyImage(fileName)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, legacyFile?.name ?: fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (modern) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LeafDropAI")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                put(MediaStore.Images.Media.DATA, checkNotNull(legacyFile).absolutePath)
            }
        }
        var inserted: Uri? = null
        try {
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在系统相册创建图片。")
            inserted = uri
            writeDocument(uri, pngBytes)
            if (modern) {
                val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                if (resolver.update(uri, ready, null, null) <= 0) {
                    throw IOException("无法发布到系统相册。")
                }
            }
            return uri
        } catch (error: Exception) {
            inserted?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
            legacyFile?.delete()
            throw error
        }
    }

    private val physicalPairsFile get() = File(stateDir, "physical_pairs.json")
    private val activeCaseFile get() = File(stateDir, "active_case.txt")

    private fun datasetFile(caseKey: String): File {
        require(caseKey in BUILTIN_CASES) { "未识别配方案例。" }
        return File(stateDir, "dataset_$caseKey.json")
    }

    private fun requireMatchesCase(dataset: FormulationDataset, caseKey: String) {
        val reference = requireNotNull(BUILTIN_CASES[caseKey]) { "未识别配方案例。" }
        val case = dataset.case
        val matchingFeatures = case.featureCols == reference.featureCols &&
            case.featureSpecs.zip(reference.featureSpecs).all { (saved, original) -> saved::class == original::class }
        require(case.key == reference.key && matchingFeatures && case.categoricalCol == reference.categoricalCol &&
            case.primaryRetentionCol == reference.primaryRetentionCol && case.allObjectives == reference.allObjectives &&
            case.objectiveCols == reference.objectiveCols && case.maximize == reference.maximize &&
            case.objectiveDirections == reference.objectiveDirections && case.fieldLabels.keys.containsAll(reference.fieldLabels.keys)
        ) { "保存的配方数据与当前案例字段不匹配。" }
    }

    private fun <T> readState(file: File, onCorruption: (String) -> Unit, decode: (String) -> T): T? {
        if (!file.exists()) return null
        return try {
            Files.newBufferedReader(file.toPath(), Charsets.UTF_8).use { decode(it.readText()) }
        } catch (error: IOException) {
            onCorruption("无法读取本地存档，已载入内置数据。")
            null
        } catch (error: IllegalArgumentException) {
            onCorruption("${error.message.orEmpty()} 已载入内置数据。")
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun reserveLegacyImage(fileName: String): File {
        if (appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("请先授予存储权限，或通过分享标注图保存到其他位置。")
        }
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val folder = ensureDirectory(File(pictures, "LeafDropAI"))
        val requested = File(folder, fileName)
        if (requested.createNewFile()) return requested
        val unique = File(folder, "${requested.nameWithoutExtension}-${UUID.randomUUID()}.png")
        if (!unique.createNewFile()) throw IOException("无法创建相册图片文件。")
        return unique
    }
}

private fun validateFileName(fileName: String) {
    require(fileName.isNotBlank() && fileName !in listOf(".", "..") &&
        fileName.none { it == '/' || it == '\\' || Character.isISOControl(it) }) { "文件名无效。" }
}

private fun ensureDirectory(folder: File): File {
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("无法创建保存目录。")
    return folder
}

internal fun writeStateAtomically(file: File, text: String) {
    val directory = ensureDirectory(checkNotNull(file.parentFile))
    val temporary = File.createTempFile("leafdrop-", ".tmp", directory)
    try {
        FileOutputStream(temporary).use { stream ->
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        Os.rename(temporary.absolutePath, file.absolutePath)
    } finally {
        temporary.delete()
    }
}
