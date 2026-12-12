package com.liversal.edgettsmp3

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.example.R
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.SyncFailedException

/**
 * Service de premier plan (dataSync) totalement sans interface exécutant
 * séquentiellement les requêtes de synthèse Edge TTS vers MP3 avec
 * WakeLock de sécurité, notification de progression en temps réel,
 * écriture atomique (.tmp -> cible) et Broadcast de résultat vers MacroDroid.
 */
class TtsForegroundService : Service() {

    private data class ConversionJob(
        val text: String?,
        val textFile: String?,
        val extractedTextFile: String?,
        val audioFile: String?,
        val voice: String?
    )

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO)
    private val jobChannel = Channel<ConversionJob>(Channel.UNLIMITED)

    private val queueLock = Any()
    private var pendingJobs = 0
    private var latestStartId = -1

    private lateinit var notificationManager: NotificationManager
    private lateinit var languageSplitter: LanguageSplitter
    private lateinit var edgeTtsClient: EdgeTtsClient

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        languageSplitter = LanguageSplitter()
        edgeTtsClient = EdgeTtsClient()
        startQueueWorker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(
            buildProgressNotification(
                contentText = getString(R.string.notification_preparing),
                progress = 0,
                max = 0,
                indeterminate = true
            )
        )

        if (intent == null || (intent.action != null && intent.action != ACTION_CONVERT)) {
            val shouldStop = synchronized(queueLock) {
                latestStartId = startId
                pendingJobs == 0
            }
            if (shouldStop) {
                stopServiceCleanly(startId)
            }
            return START_NOT_STICKY
        }

        val job = ConversionJob(
            text = intent.getStringExtra(EXTRA_TEXT),
            textFile = intent.getStringExtra(EXTRA_TEXT_FILE),
            extractedTextFile = intent.getStringExtra(EXTRA_EXTRACTED_TEXT_FILE),
            audioFile = intent.getStringExtra(EXTRA_AUDIO_FILE),
            voice = intent.getStringExtra(EXTRA_VOICE) ?: DEFAULT_VOICE
        )

        synchronized(queueLock) {
            latestStartId = startId
            pendingJobs++
        }
        jobChannel.trySend(job)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        jobChannel.close()
        serviceScope.cancel()
        if (::languageSplitter.isInitialized) {
            languageSplitter.close()
        }
        super.onDestroy()
    }

    private fun startQueueWorker() {
        serviceScope.launch {
            for (job in jobChannel) {
                try {
                    processConversionJob(job)
                } finally {
                    val stopId = synchronized(queueLock) {
                        pendingJobs = (pendingJobs - 1).coerceAtLeast(0)
                        if (pendingJobs == 0) latestStartId else -1
                    }
                    if (stopId != -1) {
                        withContext(Dispatchers.Main) {
                            val confirmedStopId = synchronized(queueLock) {
                                if (pendingJobs == 0) latestStartId else -1
                            }
                            if (confirmedStopId != -1) {
                                stopServiceCleanly(confirmedStopId)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun processConversionJob(job: ConversionJob) {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
        val wifiLock = runCatching {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiManager?.createWifiLock(wifiMode, WIFI_LOCK_TAG)?.apply {
                setReferenceCounted(false)
            }
        }.getOrNull()

        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        runCatching { wifiLock?.acquire() }

        var extractedTextFilePath = ""
        try {
            // processConversionJob est exécuté par le worker Dispatchers.IO :
            // la lecture des fichiers ne bloque donc jamais le thread principal.
            val rawText = try {
                val sourceFilePath = job.textFile?.trim()?.takeIf { it.isNotEmpty() }
                if (sourceFilePath != null) {
                    TextFileExtractor.extract(sourceFilePath) {
                        PDFBoxResourceLoader.init(applicationContext)
                    }
                } else {
                    job.text?.takeIf { it.isNotBlank() }
                        ?: throw IOException("Aucun texte fourni : renseignez l'extra 'text' ou 'text_file'.")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                sendResultBroadcast(
                    context = this,
                    success = false,
                    audioFile = "",
                    error = e.message?.takeIf { it.isNotBlank() }
                        ?: "Impossible de récupérer le texte à convertir (${e.javaClass.simpleName})."
                )
                return
            }

            // Enregistre le texte exact avant le découpage linguistique et la synthèse.
            try {
                val requestedPreviewPath = job.extractedTextFile?.trim()?.takeIf { it.isNotEmpty() }
                if (requestedPreviewPath != null) {
                    val previewFile = resolveExtractedTextFile(requestedPreviewPath, job.textFile, job.audioFile)
                    writeExtractedText(previewFile, rawText)
                    extractedTextFilePath = previewFile.absolutePath
                }
            } catch (e: Exception) {
                sendResultBroadcast(
                    context = this,
                    success = false,
                    audioFile = "",
                    error = "Impossible d'enregistrer le texte extrait : ${e.message ?: e.javaClass.simpleName}"
                )
                return
            }

            updateNotification(
                contentText = getString(R.string.notification_preparing),
                progress = 0,
                max = 0,
                indeterminate = true
            )

            val targetFile = resolveTargetFile(job.audioFile)
            val chunks = languageSplitter.split(rawText = rawText, forcedVoice = job.voice)
            if (chunks.isEmpty()) {
                sendResultBroadcast(
                    context = this,
                    success = false,
                    audioFile = "",
                    extractedTextFile = extractedTextFilePath,
                    error = "Aucun contenu prononçable trouvé dans le texte fourni."
                )
                return
            }

            updateNotification(
                contentText = getString(R.string.notification_progress, 0, chunks.size),
                progress = 0,
                max = chunks.size,
                indeterminate = false
            )

            var lastNotificationUpdateAt = SystemClock.elapsedRealtime()
            val audioParts = edgeTtsClient.synthesizeAll(chunks) { completed, total ->
                val now = SystemClock.elapsedRealtime()
                if (completed == total || now - lastNotificationUpdateAt >= MIN_NOTIFICATION_UPDATE_INTERVAL_MS) {
                    lastNotificationUpdateAt = now
                    updateNotification(
                        contentText = getString(R.string.notification_progress, completed, total),
                        progress = completed,
                        max = total,
                        indeterminate = false
                    )
                }
            }

            if (audioParts.size != chunks.size || audioParts.any { it.isEmpty() }) {
                throw IOException(
                    "Synthèse incomplète détectée (${audioParts.count { it.isNotEmpty() }}/${chunks.size} blocs audio valides)."
                )
            }

            updateNotification(
                contentText = getString(R.string.notification_saving),
                progress = chunks.size,
                max = chunks.size,
                indeterminate = true
            )

            writeMp3Atomically(targetFile, audioParts)

            sendResultBroadcast(
                context = this,
                success = true,
                audioFile = targetFile.absolutePath,
                extractedTextFile = extractedTextFilePath,
                error = ""
            )
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) {
                throw t
            }
            sendResultBroadcast(
                context = this,
                success = false,
                audioFile = "",
                extractedTextFile = extractedTextFilePath,
                error = t.message?.takeIf { it.isNotBlank() }
                    ?: "Erreur lors de la conversion TTS (${t.javaClass.simpleName})."
            )
        } finally {
            runCatching {
                if (wifiLock != null && wifiLock.isHeld) {
                    wifiLock.release()
                }
            }
            if (wakeLock.isHeld) {
                try {
                    wakeLock.release()
                } catch (_: Throwable) {
                    // Ignore release failure if timeout already expired
                }
            }
        }
    }

    private fun resolveExtractedTextFile(
        requestedPath: String,
        sourceTextFile: String?,
        audioFile: String?
    ): File {
        val preview = File(requestedPath).absoluteFile
        val source = sourceTextFile?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it.startsWith("file://", ignoreCase = true)) {
                runCatching { java.net.URI(it).path }.getOrNull()
            } else it
        }?.let { File(it).absoluteFile }
        val audio = audioFile?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it).absoluteFile }
        if (source != null && preview.canonicalFile == source.canonicalFile) {
            throw IOException("Le fichier texte extrait ne peut pas remplacer le fichier PDF source.")
        }
        if (audio != null && preview.canonicalFile == audio.canonicalFile) {
            throw IOException("Le fichier texte extrait et le MP3 doivent avoir des chemins différents.")
        }
        return preview
    }

    private fun writeExtractedText(file: File, text: String) {
        val parent = file.parentFile ?: throw IOException("Chemin de sortie du texte invalide.")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Impossible de créer le dossier : ${parent.absolutePath}")
        }
        file.writeText(text, Charsets.UTF_8)
    }

    private fun resolveTargetFile(audioFileExtra: String?): File {
        val trimmed = audioFileExtra?.trim()
        return if (trimmed.isNullOrEmpty()) {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(downloadsDir, DEFAULT_AUDIO_FILENAME)
        } else {
            File(trimmed)
        }
    }

    private fun writeMp3Atomically(targetFile: File, audioParts: List<ByteArray>) {
        Mp3FileWriter.writeAtomically(targetFile, audioParts)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildProgressNotification(
        contentText: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean
    ): Notification {
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tts_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (max > 0 || indeterminate) {
            builder.setProgress(max, progress, indeterminate)
        }
        return builder.build()
    }

    private fun updateNotification(
        contentText: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean
    ) {
        try {
            notificationManager.notify(
                NOTIFICATION_ID,
                buildProgressNotification(contentText, progress, max, indeterminate)
            )
        } catch (_: Throwable) {
            // Ne jamais interrompre la synthèse si la notification est bloquée par l'utilisateur
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopServiceCleanly(startId: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    companion object {
        const val ACTION_CONVERT = "com.liversal.edgettsmp3.ACTION_CONVERT"
        const val ACTION_RESULT = "com.liversal.edgettsmp3.ACTION_RESULT"

        const val EXTRA_TEXT = "text"
        const val EXTRA_TEXT_FILE = "text_file"
        const val EXTRA_EXTRACTED_TEXT_FILE = "extracted_text_file"
        const val EXTRA_AUDIO_FILE = "audio_file"
        const val EXTRA_VOICE = "voice"

        const val EXTRA_SUCCESS = "success"
        const val EXTRA_STATUS = "status"
        const val EXTRA_ERROR = "error"

        const val DEFAULT_VOICE = "auto"
        const val DEFAULT_AUDIO_FILENAME = "edge_tts.mp3"

        private const val NOTIFICATION_CHANNEL_ID = "edge_tts_conversion_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "EdgeTtsMp3:TtsWakeLock"
        private const val WIFI_LOCK_TAG = "EdgeTtsMp3:TtsWifiLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L
        private const val MIN_NOTIFICATION_UPDATE_INTERVAL_MS = 1_500L

        fun sendResultBroadcast(
            context: Context,
            success: Boolean,
            audioFile: String,
            error: String,
            extractedTextFile: String = ""
        ) {
            val resultIntent = Intent(ACTION_RESULT).apply {
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra(EXTRA_SUCCESS, success)
                putExtra(EXTRA_STATUS, if (success) "success" else "error")
                putExtra(EXTRA_AUDIO_FILE, if (success) audioFile else "")
                putExtra(EXTRA_ERROR, if (success) "" else error)
                putExtra(EXTRA_EXTRACTED_TEXT_FILE, extractedTextFile)
            }
            context.sendBroadcast(resultIntent)
        }
    }
}

/**
 * Écriture MP3 compatible avec le stockage partagé Android (FUSE).
 *
 * Le fsync peut être refusé par certains systèmes de fichiers émulés :
 * les données déjà flushées restent écrites et cette seule erreur ne doit
 * pas annuler une synthèse entièrement terminée.
 */
internal object Mp3FileWriter {

    fun writeAtomically(targetFile: File, audioParts: List<ByteArray>) {
        val parentDir = targetFile.parentFile
            ?: throw IOException("Chemin de destination invalide : ${targetFile.path}")

        if (!parentDir.exists() && !parentDir.mkdirs() && !parentDir.exists()) {
            throw IOException("Impossible de créer le dossier parent : ${parentDir.absolutePath}")
        }

        val tempFile = File(
            parentDir,
            ".${targetFile.name}.${System.currentTimeMillis()}.${Thread.currentThread().id}.tmp"
        )

        var movedSuccessfully = false
        try {
            // Les deux blocs use garantissent la fermeture des flux avant le renommage.
            FileOutputStream(tempFile).use { fos ->
                val bos = BufferedOutputStream(fos, 64 * 1024)
                for (part in audioParts) {
                    bos.write(part)
                }
                bos.flush()

                try {
                    fos.fd.sync()
                } catch (_: SyncFailedException) {
                    // FUSE sur /storage/emulated/0 peut refuser fsync().
                    // Ne pas faire échouer une synthèse dont les données sont flushées.
                }
            }

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                throw IOException("Le fichier MP3 généré est vide.")
            }

            moveTempFile(tempFile, targetFile)
            movedSuccessfully = true
        } finally {
            if (!movedSuccessfully && tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    /**
     * Remplace la cible par renommage lorsque c'est possible. Si la cible ne
     * peut pas être supprimée ou si renameTo() échoue, copie le MP3 par-dessus.
     * Le paramètre renameTo permet de tester le chemin de repli en JVM.
     */
    internal fun moveTempFile(
        tempFile: File,
        targetFile: File,
        renameTo: (File, File) -> Boolean = { source, destination ->
            source.renameTo(destination)
        }
    ) {
        val targetRemoved = !targetFile.exists() || targetFile.delete()
        if (targetRemoved && renameTo(tempFile, targetFile)) {
            return
        }

        tempFile.copyTo(targetFile, overwrite = true)
        if (tempFile.exists() && !tempFile.delete()) {
            throw IOException(
                "Le MP3 a été copié, mais impossible de supprimer le fichier temporaire : ${tempFile.absolutePath}"
            )
        }
    }
}
