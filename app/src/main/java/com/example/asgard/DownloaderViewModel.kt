package com.example.asgard

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Request as OkHttpRequest
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex

@Serializable
data class StreamRepresentation(
    val content: String,
    val format: String,
    val quality: String,
    val isVideo: Boolean
)

@Serializable
data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val isMp3: Boolean,
    val title: String = "",
    val fileName: String = "",
    val status: String = "Pending",
    val progress: Float = 0f,
    val downloadId: Long? = null,
    val parentFolder: String? = null,
    val isPlaylist: Boolean = false,
    val thumbnailUrl: String? = null,
    val duration: Long = 0,
    val uploader: String? = null,
    val availableStreams: List<StreamRepresentation> = emptyList(),
    val selectedStreamIndex: Int? = null,
    val isHistory: Boolean = false,
    val dateAdded: Long = System.currentTimeMillis()
)

class DownloaderViewModel : ViewModel() {
    private val _downloadQueue = MutableStateFlow<List<DownloadTask>>(emptyList())
    val downloadQueue: StateFlow<List<DownloadTask>> = _downloadQueue

    private val _previewTask = MutableStateFlow<DownloadTask?>(null)
    val previewTask: StateFlow<DownloadTask?> = _previewTask

    private val _downloadFolder = MutableStateFlow<String?>(null)
    val downloadFolder: StateFlow<String?> = _downloadFolder

    private val _wifiOnly = MutableStateFlow(false)
    val wifiOnly: StateFlow<Boolean> = _wifiOnly

    private val queueMutex = Mutex()
    private var queueFile: File? = null
    private var previewJob: Job? = null
    
    private val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

    fun init(context: Context) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _downloadFolder.value = prefs.getString("download_folder", null)
        _wifiOnly.value = prefs.getBoolean("wifi_only", false)
        
        queueFile = File(context.filesDir, "download_queue.json")
        loadQueue()
        
        processQueue(context)
    }

    private fun loadQueue() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (queueFile?.exists() == true) {
                    val json = queueFile?.readText() ?: return@launch
                    val queue = Json.decodeFromString<List<DownloadTask>>(json)
                    val cleanedQueue = queue.map { 
                        if (it.status == "Downloading..." || it.status == "Extracting..." || it.status == "Preparing...") {
                            it.copy(status = "Pending", progress = 0f, downloadId = null)
                        } else {
                            it
                        }
                    }
                    _downloadQueue.value = cleanedQueue
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun saveQueue() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = Json.encodeToString(_downloadQueue.value)
                queueFile?.writeText(json)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun setDownloadFolder(context: Context, uri: String?) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs.edit().putString("download_folder", uri).apply()
        _downloadFolder.value = uri
    }

    fun setWifiOnly(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("wifi_only", enabled).apply()
        _wifiOnly.value = enabled
    }

    fun fetchPreview(url: String, isMp3: Boolean) {
        previewJob?.cancel()
        _previewTask.value = null
        if (url.isBlank() || url.lines().size > 1) {
            return
        }

        previewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val service = try { NewPipe.getServiceByUrl(url) } catch (e: Exception) { ServiceList.YouTube }
                val linkType = try { service.getLinkTypeByUrl(url) } catch (e: Exception) { StreamingService.LinkType.STREAM }
                
                if (linkType == StreamingService.LinkType.PLAYLIST) {
                    _previewTask.value = DownloadTask(url = url, isMp3 = isMp3, isPlaylist = true, status = "Playlist Info Ready")
                    return@launch
                }

                val streamInfo = StreamInfo.getInfo(service, url)
                val audioStreams = streamInfo.audioStreams.map { 
                    StreamRepresentation(it.content ?: "", it.format?.suffix ?: "audio", "${it.bitrate / 1000}kbps", false)
                }
                val videoStreams = streamInfo.videoStreams.map { 
                    StreamRepresentation(it.content ?: "", it.format?.suffix ?: "video", it.resolution ?: "unknown", true)
                }
                
                val allStreams = if (isMp3) audioStreams else videoStreams + audioStreams

                _previewTask.value = DownloadTask(
                    url = url,
                    isMp3 = isMp3,
                    title = streamInfo.name,
                    thumbnailUrl = streamInfo.thumbnails.firstOrNull()?.url,
                    uploader = streamInfo.uploaderName,
                    availableStreams = allStreams,
                    status = "Preview Ready"
                )
            } catch (e: Exception) {
                _previewTask.value = null
            }
        }
    }

    fun clearPreview() {
        previewJob?.cancel()
        _previewTask.value = null
    }

    fun addToQueue(context: Context, url: String, isMp3: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val preview = _previewTask.value
            if (preview != null && preview.url == url && preview.isMp3 == isMp3) {
                val status = if (preview.isPlaylist) "Playlist Pending" else "Pending"
                _downloadQueue.update { it + preview.copy(id = UUID.randomUUID().toString(), status = status) }
                _previewTask.value = null
            } else {
                val urls = url.split("\n").map { it.trim() }.filter { it.isNotBlank() }
                val newTasks = urls.map { singleUrl ->
                    val service = try { NewPipe.getServiceByUrl(singleUrl) } catch (e: Exception) { ServiceList.YouTube }
                    val linkType = try { service.getLinkTypeByUrl(singleUrl) } catch (e: Exception) { StreamingService.LinkType.STREAM }
                    
                    val isPlaylist = linkType == StreamingService.LinkType.PLAYLIST
                    DownloadTask(
                        url = singleUrl, 
                        isMp3 = isMp3, 
                        isPlaylist = isPlaylist,
                        status = if (isPlaylist) "Playlist Pending" else "Pending"
                    )
                }
                _downloadQueue.update { it + newTasks }
            }
            saveQueue()
            startBackgroundService(context)
            processQueue(context)
        }
    }

    fun retryTask(context: Context, id: String) {
        updateTask(id) { it.copy(status = "Pending", progress = 0f, downloadId = null, selectedStreamIndex = null, availableStreams = emptyList()) }
        saveQueue()
        startBackgroundService(context)
        processQueue(context)
    }

    private fun startBackgroundService(context: Context) {
        viewModelScope.launch(Dispatchers.Main) {
            val intent = Intent(context, DownloadService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    fun removeTask(context: Context, id: String) {
        _downloadQueue.update { queue -> queue.filter { it.id != id } }
        saveQueue()
    }
    
    fun clearHistory() {
        _downloadQueue.update { queue -> queue.filter { !it.isHistory } }
        saveQueue()
    }

    fun selectStream(id: String, index: Int) {
        updateTask(id) { it.copy(selectedStreamIndex = index, status = "Pending") }
        saveQueue()
    }

    fun selectPreviewStream(index: Int) {
        _previewTask.value = _previewTask.value?.copy(selectedStreamIndex = index)
    }

    private fun processQueue(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!queueMutex.tryLock()) return@launch
            try {
                while (true) {
                    val nextTask = _downloadQueue.value.firstOrNull { 
                        (it.status == "Pending" || it.status == "Playlist Pending" || it.status == "Extracting...") && !it.isHistory 
                    } ?: break
                    
                    if (nextTask.isPlaylist) {
                        expandPlaylist(context, nextTask)
                        saveQueue()
                        continue
                    }

                    if (nextTask.availableStreams.isEmpty()) {
                        updateTaskStatus(nextTask.id, "Extracting...")
                        saveQueue()
                        
                        try {
                            val service = try { NewPipe.getServiceByUrl(nextTask.url) } catch (e: Exception) { ServiceList.YouTube }
                            val streamInfo = StreamInfo.getInfo(service, nextTask.url)
                            
                            val audioStreams = streamInfo.audioStreams.map { 
                                StreamRepresentation(it.content ?: "", it.format?.suffix ?: "audio", "${it.bitrate / 1000}kbps", false)
                            }
                            val videoStreams = streamInfo.videoStreams.map { 
                                StreamRepresentation(it.content ?: "", it.format?.suffix ?: "video", it.resolution ?: "unknown", true)
                            }
                            
                            val allStreams = if (nextTask.isMp3) audioStreams else videoStreams + audioStreams

                            updateTask(nextTask.id) { 
                                it.copy(
                                    title = streamInfo.name,
                                    thumbnailUrl = streamInfo.thumbnails.firstOrNull()?.url,
                                    duration = streamInfo.duration,
                                    uploader = streamInfo.uploaderName,
                                    availableStreams = allStreams,
                                    status = "Pending"
                                )
                            }
                            saveQueue()
                        } catch (e: Exception) {
                            updateTaskStatus(nextTask.id, "Error: ${e.localizedMessage}")
                            saveQueue()
                        }
                        continue
                    }

                    // Before starting download, immediately change status to avoid double processing
                    // (though Mutex already prevents multiple loops, this is extra safety)
                    updateTaskStatus(nextTask.id, "Preparing...")

                    val stream = if (nextTask.selectedStreamIndex != null) {
                        nextTask.availableStreams.getOrNull(nextTask.selectedStreamIndex)
                    } else {
                        if (nextTask.isMp3) {
                            nextTask.availableStreams.firstOrNull()
                        } else {
                            nextTask.availableStreams.filter { it.isVideo }.firstOrNull() 
                                ?: nextTask.availableStreams.firstOrNull()
                        }
                    }

                    if (stream != null) {
                        val extension = if (nextTask.isMp3) "mp3" else "mp4"
                        val fileName = sanitizeFileName("${nextTask.title}.$extension")
                        
                        fastDownload(context, nextTask.id, stream.content, fileName, nextTask.isMp3, nextTask.parentFolder)
                    } else {
                        updateTaskStatus(nextTask.id, "Error: No stream selected")
                        saveQueue()
                    }
                    delay(500) // Small delay between tasks
                }
            } finally {
                queueMutex.unlock()
            }
        }
    }

    private suspend fun refreshStreamUrl(taskId: String): String? {
        val task = _downloadQueue.value.firstOrNull { it.id == taskId } ?: return null
        return try {
            val service = try { NewPipe.getServiceByUrl(task.url) } catch (e: Exception) { ServiceList.YouTube }
            val streamInfo = StreamInfo.getInfo(service, task.url)
            
            val audioStreams = streamInfo.audioStreams.map { 
                StreamRepresentation(it.content ?: "", it.format?.suffix ?: "audio", "${it.bitrate / 1000}kbps", false)
            }
            val videoStreams = streamInfo.videoStreams.map { 
                StreamRepresentation(it.content ?: "", it.format?.suffix ?: "video", it.resolution ?: "unknown", true)
            }
            
            val allStreams = if (task.isMp3) audioStreams else videoStreams + audioStreams

            updateTask(taskId) { 
                it.copy(
                    title = streamInfo.name,
                    thumbnailUrl = streamInfo.thumbnails.firstOrNull()?.url,
                    duration = streamInfo.duration,
                    uploader = streamInfo.uploaderName,
                    availableStreams = allStreams
                )
            }
            saveQueue()

            val selectedStream = if (task.selectedStreamIndex != null) {
                allStreams.getOrNull(task.selectedStreamIndex)
            } else {
                if (task.isMp3) {
                    allStreams.firstOrNull()
                } else {
                    allStreams.filter { it.isVideo }.firstOrNull() ?: allStreams.firstOrNull()
                }
            }
            selectedStream?.content
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private suspend fun fastDownload(context: Context, taskId: String, initialStreamUrl: String, fileName: String, isMp3: Boolean, parentFolder: String?) {
        val app = context.applicationContext as AsgardApp
        val client = app.okHttpClient
        
        var createdFile: DocumentFile? = null
        var completedSuccessfully = false

        try {
            updateTaskStatus(taskId, "Preparing...")
            
            val baseFolderUriString = _downloadFolder.value ?: throw Exception("Set download folder in settings")
            val baseFolderUri = Uri.parse(baseFolderUriString)
            var targetFolder = DocumentFile.fromTreeUri(context, baseFolderUri) ?: throw Exception("Folder access lost")
            
            if (parentFolder != null) {
                targetFolder = targetFolder.findFile(parentFolder) 
                    ?: targetFolder.createDirectory(parentFolder) 
                    ?: throw Exception("Could not create folder: $parentFolder")
            }

            if (_downloadQueue.value.none { it.id == taskId }) {
                throw CancellationException("Task removed from queue")
            }

            targetFolder.findFile(fileName)?.delete()
            delay(100) // Small delay for SAF to register deletion
            
            val newFile = targetFolder.createFile(if (isMp3) "audio/mpeg" else "video/mp4", fileName) 
                ?: throw Exception("File creation failed")
            createdFile = newFile

            updateTaskStatus(taskId, "Downloading...")

            var currentStreamUrl = initialStreamUrl
            var currentPos = 0L
            var totalSize = -1L
            var downloadRetries = 0
            val maxDownloadRetries = 3
            var streamRefreshed = false

            context.contentResolver.openFileDescriptor(newFile.uri, "rwt")?.use { pfd ->
                FileOutputStream(pfd.fileDescriptor).channel.use { channel ->
                    while (downloadRetries < maxDownloadRetries && !completedSuccessfully) {
                        try {
                            if (_downloadQueue.value.none { it.id == taskId }) {
                                throw CancellationException("Task removed from queue")
                            }

                            val requestBuilder = OkHttpRequest.Builder()
                                .url(currentStreamUrl)
                                .addHeader("User-Agent", USER_AGENT)
                                .addHeader("Referer", "https://www.youtube.com/")
                                .addHeader("Accept", "*/*")
                                .addHeader("Accept-Encoding", "identity")
                                .addHeader("Connection", "keep-alive")

                            if (currentPos > 0) {
                                requestBuilder.addHeader("Range", "bytes=$currentPos-")
                            }

                            val response = client.newCall(requestBuilder.build()).execute()

                            if (response.code == 403 || response.code == 401) {
                                response.close()
                                if (!streamRefreshed) {
                                    streamRefreshed = true
                                    updateTaskStatus(taskId, "Refreshing stream...")
                                    val freshUrl = refreshStreamUrl(taskId)
                                    if (freshUrl != null) {
                                        currentStreamUrl = freshUrl
                                        downloadRetries = 0
                                        updateTaskStatus(taskId, "Downloading...")
                                        continue
                                    }
                                }
                                throw Exception("HTTP ${response.code}: Stream expired or 403 Forbidden")
                            }

                            if (!response.isSuccessful && response.code != 206) {
                                val code = response.code
                                response.close()
                                throw Exception("HTTP $code")
                            }

                            if (totalSize <= 0) {
                                val contentRange = response.header("Content-Range")
                                val headerTotal = contentRange?.substringAfterLast("/")?.toLongOrNull() ?: -1L
                                totalSize = if (headerTotal > 0) headerTotal else (response.body?.contentLength() ?: -1L)
                            }

                            val stream = response.body?.byteStream() ?: throw Exception("Empty body")
                            val buffer = ByteArray(65536)
                            var read: Int

                            channel.position(currentPos)

                            response.use {
                                while (stream.read(buffer).also { read = it } != -1) {
                                    if (_downloadQueue.value.none { it.id == taskId }) {
                                        throw CancellationException("Task removed from queue")
                                    }
                                    channel.write(ByteBuffer.wrap(buffer, 0, read), currentPos)
                                    currentPos += read
                                    if (totalSize > 0) {
                                        updateTask(taskId) { it.copy(progress = currentPos.toFloat() / totalSize) }
                                    }
                                }
                            }

                            completedSuccessfully = true

                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            
                            downloadRetries++
                            if (downloadRetries < maxDownloadRetries) {
                                delay(1500L * downloadRetries)
                                if (downloadRetries >= 2 && !streamRefreshed) {
                                    streamRefreshed = true
                                    val freshUrl = refreshStreamUrl(taskId)
                                    if (freshUrl != null) currentStreamUrl = freshUrl
                                }
                            } else {
                                throw e
                            }
                        }
                    }
                }
            }

            if (_downloadQueue.value.none { it.id == taskId }) {
                throw CancellationException("Task removed from queue")
            }

            if (!completedSuccessfully) {
                throw Exception("Download failed after $maxDownloadRetries attempts")
            }

            updateTask(taskId) { it.copy(status = "Completed", progress = 1f, isHistory = true) }
            saveQueue()
        } catch (e: Exception) {
            if (e !is CancellationException) {
                updateTaskStatus(taskId, "Error: ${e.localizedMessage ?: "Timeout or Network issue"}")
                saveQueue()
            }
        } finally {
            if (!completedSuccessfully && createdFile != null) {
                try {
                    createdFile.delete()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun sanitizeFileName(name: String): String {
        var sanitized = name.replace("[\\\\/:*?\"<>|]".toRegex(), "_")
        sanitized = sanitized.trim()
        while (sanitized.endsWith(".") || sanitized.endsWith(" ")) {
            sanitized = sanitized.substring(0, sanitized.length - 1)
        }
        if (sanitized.length > 127) {
            val ext = sanitized.substringAfterLast(".", "")
            val base = sanitized.substringBeforeLast(".")
            sanitized = base.take(120) + (if (ext.isNotEmpty()) ".$ext" else "")
        }
        return sanitized.ifEmpty { "download_${System.currentTimeMillis()}" }
    }

    private fun expandPlaylist(context: Context, playlistTask: DownloadTask) {
        updateTaskStatus(playlistTask.id, "Extracting Playlist...")
        try {
            val service = try { NewPipe.getServiceByUrl(playlistTask.url) } catch (e: Exception) { ServiceList.YouTube }
            val playlistInfo = PlaylistInfo.getInfo(service, playlistTask.url)
            val playlistTitle = sanitizeFileName(playlistInfo.name)
            
            val newTasks = playlistInfo.relatedItems.map { item ->
                DownloadTask(
                    url = item.url,
                    isMp3 = playlistTask.isMp3,
                    title = item.name,
                    status = "Pending",
                    parentFolder = playlistTitle,
                    thumbnailUrl = item.thumbnails.firstOrNull()?.url,
                    uploader = item.uploaderName
                )
            }
            
            _downloadQueue.update { queue -> queue.filter { it.id != playlistTask.id } + newTasks }
            saveQueue()
            
        } catch (e: Exception) {
            updateTaskStatus(playlistTask.id, "Error: ${e.localizedMessage}")
            saveQueue()
        }
    }

    private fun updateTaskStatus(id: String, status: String) {
        updateTask(id) { it.copy(status = status) }
    }

    private fun updateTask(id: String, transform: (DownloadTask) -> DownloadTask) {
        _downloadQueue.update { queue ->
            queue.map {
                if (it.id == id) transform(it) else it
            }
        }
    }
}
