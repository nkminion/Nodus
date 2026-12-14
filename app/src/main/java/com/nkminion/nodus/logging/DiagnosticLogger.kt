package com.nkminion.nodus.logging

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
object DiagnosticLogger {

	internal const val LOG_DIR_NAME = "logs"
	internal const val LOG_FILE_NAME = "nodus-diagnostics.log"
	internal const val SHARE_SNAPSHOT_FILE_NAME = "nodus-diagnostics-share.log"
	internal const val DEFAULT_MAX_FILE_BYTES = 256 * 1024
	internal const val DEFAULT_RETENTION_MS = 24L * 60L * 60L * 1000L

	private const val MAX_STACK_TRACE_LINES = 15
	private const val MAX_ENTRY_CHARS = 4096

	private val uuidRegex = Regex(
		"\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b"
	)
	private val longHexRegex = Regex("\\b[0-9a-fA-F]{32,}\\b")
	private val controlCharsRegex = Regex("[\\r\\n\\u0000-\\u0008\\u000B-\\u001F\\u007F]")

	private val fileLock = Any()
	private val hookLock = Any()
	private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)
	private val logScope = CoroutineScope(SupervisorJob() + ioDispatcher)
	private val pendingEntries = ConcurrentLinkedQueue<String>()
	private val isDrainScheduled = AtomicBoolean(false)

	@Volatile
	private var logFile: File? = null

	@Volatile
	private var shareSnapshotFile: File? = null

	@Volatile
	private var initialized = false

	@Volatile
	private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null

	@Volatile
	private var installedHandler: DiagnosticUncaughtExceptionHandler? = null

	@VisibleForTesting
	internal var nowMsProvider: () -> Long = { System.currentTimeMillis() }

	@VisibleForTesting
	internal var maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES

	@VisibleForTesting
	internal var retentionMs: Long = DEFAULT_RETENTION_MS

	private class DiagnosticUncaughtExceptionHandler(
		private val previous: Thread.UncaughtExceptionHandler?
	) : Thread.UncaughtExceptionHandler {
		override fun uncaughtException(thread: Thread, throwable: Throwable) {
			try {
				logErrorSync(
					tag = "UNCAUGHT_EXCEPTION",
					message = "Fatal crash on thread=${sanitizeInline(thread.name)}",
					throwable = throwable
				)
			} catch (_: Throwable) {
			} finally {
				previous?.uncaughtException(thread, throwable)
			}
		}
	}

	fun init(context: Context) {
		val appContext = context.applicationContext ?: context
		val logsDir = File(appContext.cacheDir, LOG_DIR_NAME)
		val targetLogFile = File(logsDir, LOG_FILE_NAME)
		val targetShareFile = File(logsDir, SHARE_SNAPSHOT_FILE_NAME)

		installUncaughtExceptionHook()

		synchronized(fileLock) {
			if (initialized && logFile == targetLogFile) {
				return
			}
			if (logFile != null && logFile != targetLogFile) {
				pendingEntries.clear()
			}
			logsDir.mkdirs()
			logFile = targetLogFile
			shareSnapshotFile = targetShareFile
			initialized = true
			pruneExpiredAndEnforceCapLocked(targetLogFile, nowMsProvider())
		}
	}

	fun logEvent(tag: String, message: String) {
		if (!initialized) return
		val entry = formatEntry(
			timestampMs = nowMsProvider(),
			level = "I",
			tag = tag,
			message = message,
			throwable = null
		)
		enqueueEntry(entry)
	}

	fun logError(tag: String, message: String, throwable: Throwable? = null) {
		if (!initialized) return
		val entry = formatEntry(
			timestampMs = nowMsProvider(),
			level = "E",
			tag = tag,
			message = message,
			throwable = throwable
		)
		enqueueEntry(entry)
	}

	private fun logErrorSync(tag: String, message: String, throwable: Throwable? = null) {
		if (!initialized) return
		val entry = formatEntry(
			timestampMs = nowMsProvider(),
			level = "E",
			tag = tag,
			message = message,
			throwable = throwable
		)
		pendingEntries.add(entry)
		drainPendingToDisk(syncToDisk = true)
	}

	fun snapshotLogFile(context: Context? = null): File? {
		if (!initialized && context != null) {
			init(context)
		}
		synchronized(fileLock) {
			drainPendingToDiskLocked(syncToDisk = false)
			val source = logFile ?: return null
			val target = shareSnapshotFile ?: return null
			if (!source.exists() || source.length() == 0L) {
				target.delete()
				return null
			}
			source.parentFile?.mkdirs()
			writeBytesSafely(target, source.readBytes())
			return target
		}
	}

	fun createShareLogsIntent(context: Context): Intent? {
		val snapshot = snapshotLogFile(context) ?: return null
		val uri = FileProvider.getUriForFile(
			context,
			"${context.packageName}.fileprovider",
			snapshot
		)
		val sendIntent = Intent(Intent.ACTION_SEND).apply {
			type = "text/plain"
			putExtra(Intent.EXTRA_STREAM, uri)
			putExtra(Intent.EXTRA_SUBJECT, "Nodus Diagnostic Logs")
			addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			clipData = ClipData.newRawUri("Nodus Diagnostic Logs", uri)
		}
		return Intent.createChooser(sendIntent, "Share Error Logs").apply {
			addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		}
	}

	fun launchShareChooser(context: Context, chooser: Intent?): Boolean {
		if (chooser == null) {
			Toast.makeText(context, "No error logs available to share yet", Toast.LENGTH_SHORT).show()
			return false
		}
		if (context !is Activity) {
			chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		}
		return try {
			context.startActivity(chooser)
			true
		} catch (_: ActivityNotFoundException) {
			Toast.makeText(context, "No app available to share logs", Toast.LENGTH_SHORT).show()
			false
		}
	}

	fun shareLogsOrToast(context: Context): Boolean =
		launchShareChooser(context, createShareLogsIntent(context))

	fun getAppVersion(context: Context): Pair<String, Long> {
		return try {
			val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
				context.packageManager.getPackageInfo(
					context.packageName,
					PackageManager.PackageInfoFlags.of(0)
				)
			} else {
				@Suppress("DEPRECATION")
				context.packageManager.getPackageInfo(context.packageName, 0)
			}
			val versionName = packageInfo.versionName ?: "unknown"
			val versionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
			versionName to versionCode
		} catch (_: Exception) {
			"unknown" to -1L
		}
	}

	fun getLogFileSizeBytes(): Long {
		synchronized(fileLock) {
			drainPendingToDiskLocked(syncToDisk = false)
			return logFile?.takeIf { it.exists() }?.length() ?: 0L
		}
	}

	fun clearLogs() {
		synchronized(fileLock) {
			pendingEntries.clear()
			val target = logFile
			if (target != null) {
				target.delete()
				File(target.parentFile, "${target.name}.tmp").delete()
			}
			shareSnapshotFile?.delete()
		}
	}

	@VisibleForTesting
	internal fun flush() {
		drainPendingToDisk(syncToDisk = false)
	}

	@VisibleForTesting
	internal fun logFileForTest(): File? = synchronized(fileLock) { logFile }

	@VisibleForTesting
	internal fun resetForTest(clearHooks: Boolean = true, deleteFiles: Boolean = false) {
		synchronized(fileLock) {
			pendingEntries.clear()
			isDrainScheduled.set(false)
			if (deleteFiles) {
				logFile?.delete()
				shareSnapshotFile?.delete()
			}
			logFile = null
			shareSnapshotFile = null
			initialized = false
			nowMsProvider = { System.currentTimeMillis() }
			maxFileBytes = DEFAULT_MAX_FILE_BYTES
			retentionMs = DEFAULT_RETENTION_MS
		}
		if (clearHooks) {
			synchronized(hookLock) {
				val current = Thread.getDefaultUncaughtExceptionHandler()
				if (current === installedHandler) {
					Thread.setDefaultUncaughtExceptionHandler(previousUncaughtHandler)
				}
				installedHandler = null
				previousUncaughtHandler = null
			}
		}
	}

	private fun installUncaughtExceptionHook() {
		synchronized(hookLock) {
			val current = Thread.getDefaultUncaughtExceptionHandler()
			if (current is DiagnosticUncaughtExceptionHandler) {
				return
			}
			previousUncaughtHandler = current
			val wrapper = DiagnosticUncaughtExceptionHandler(current)
			installedHandler = wrapper
			Thread.setDefaultUncaughtExceptionHandler(wrapper)
		}
	}

	private fun enqueueEntry(entry: String) {
		pendingEntries.add(entry)
		scheduleDrain()
	}

	private fun scheduleDrain() {
		if (!initialized) return
		if (isDrainScheduled.compareAndSet(false, true)) {
			logScope.launch {
				try {
					drainPendingToDisk(syncToDisk = false)
				} finally {
					isDrainScheduled.set(false)
					if (!pendingEntries.isEmpty() && initialized) {
						scheduleDrain()
					}
				}
			}
		}
	}

	private fun drainPendingToDisk(syncToDisk: Boolean) {
		synchronized(fileLock) {
			drainPendingToDiskLocked(syncToDisk)
		}
	}

	private fun drainPendingToDiskLocked(syncToDisk: Boolean) {
		val target = logFile ?: return
		val batch = StringBuilder()
		while (true) {
			val next = pendingEntries.poll() ?: break
			batch.append(next)
		}
		if (batch.isEmpty()) return

		target.parentFile?.mkdirs()
		FileOutputStream(target, true).use { fos ->
			fos.write(batch.toString().toByteArray(Charsets.UTF_8))
			fos.flush()
			if (syncToDisk) {
				try {
					fos.fd.sync()
				} catch (_: Exception) {
				}
			}
		}
		enforceSizeCapLocked(target, maxFileBytes)
	}

	private fun pruneExpiredAndEnforceCapLocked(file: File, nowMs: Long) {
		if (!file.exists() || file.length() == 0L) return
		val lines = readNonEmptyLines(file)
		if (lines.isEmpty()) return

		val kept = ArrayList<String>(lines.size)
		var keepCurrentEntry = false
		var droppedAny = false

		for (line in lines) {
			val tsMs = parseLeadingTimestampMs(line)
			if (tsMs != null) {
				keepCurrentEntry = (nowMs - tsMs) <= retentionMs
			}
			if (keepCurrentEntry) {
				kept.add(line)
			} else {
				droppedAny = true
			}
		}

		if (droppedAny) {
			writeLinesSafely(file, kept)
		}
		enforceSizeCapLocked(file, maxFileBytes)
	}

	private fun enforceSizeCapLocked(file: File, capBytes: Int): Boolean {
		if (capBytes <= 0 || !file.exists() || file.length() <= capBytes.toLong()) {
			return false
		}
		val lines = readNonEmptyLines(file)
		if (lines.isEmpty()) return false

		val lineByteSizes = IntArray(lines.size) { idx ->
			lines[idx].toByteArray(Charsets.UTF_8).size + 1
		}
		var totalBytes = lineByteSizes.sum()
		var startIdx = 0
		while (startIdx < lines.size && totalBytes > capBytes) {
			totalBytes -= lineByteSizes[startIdx]
			startIdx++
		}

		if (startIdx < lines.size && lines[startIdx].startsWith('\t')) {
			var adjusted = startIdx
			while (adjusted < lines.size && lines[adjusted].startsWith('\t')) {
				adjusted++
			}
			if (adjusted < lines.size) {
				startIdx = adjusted
			}
		}

		if (startIdx >= lines.size) {
			val header = lines.lastOrNull { !it.startsWith('\t') } ?: lines.last()
			val truncated = truncateUtf8Safe(header, capBytes - 1)
			writeLinesSafely(file, listOf(truncated))
			return true
		}

		writeLinesSafely(file, lines.subList(startIdx, lines.size))
		return true
	}

	private fun readNonEmptyLines(file: File): List<String> {
		val text = file.readText(Charsets.UTF_8)
		if (text.isEmpty()) return emptyList()
		val raw = text.split('\n')
		return if (raw.isNotEmpty() && raw.last().isEmpty()) {
			raw.dropLast(1)
		} else {
			raw
		}
	}

	private fun writeLinesSafely(file: File, lines: List<String>) {
		val content = if (lines.isEmpty()) {
			ByteArray(0)
		} else {
			buildString {
				for (line in lines) {
					append(line).append('\n')
				}
			}.toByteArray(Charsets.UTF_8)
		}
		writeBytesSafely(file, content)
	}

	private fun writeBytesSafely(target: File, bytes: ByteArray) {
		target.parentFile?.mkdirs()
		val tmp = File(target.parentFile, "${target.name}.tmp")
		FileOutputStream(tmp, false).use { fos ->
			fos.write(bytes)
			fos.flush()
		}
		if (!tmp.renameTo(target)) {
			FileOutputStream(target, false).use { fos ->
				fos.write(bytes)
				fos.flush()
			}
			tmp.delete()
		}
	}

	private fun parseLeadingTimestampMs(line: String): Long? {
		val spaceIdx = line.indexOf(' ')
		if (spaceIdx !in 20..35) return null
		if (!line[0].isDigit() || line[spaceIdx - 1] != 'Z') return null
		return try {
			Instant.parse(line.substring(0, spaceIdx)).toEpochMilli()
		} catch (_: Exception) {
			null
		}
	}

	private fun formatEntry(
		timestampMs: Long,
		level: String,
		tag: String,
		message: String,
		throwable: Throwable?
	): String {
		val timestamp = Instant.ofEpochMilli(timestampMs).toString()
		val safeTag = sanitizeInline(tag).ifBlank { "LOG" }
		val safeMsg = sanitizeInline(message)
		val sb = StringBuilder()
		sb.append(timestamp)
			.append(" [").append(level).append("] [")
			.append(safeTag).append("] ")
			.append(safeMsg)
			.append('\n')

		if (throwable != null) {
			for (stackLine in formatThrowableLines(throwable)) {
				sb.append(stackLine).append('\n')
			}
		}

		if (sb.length <= MAX_ENTRY_CHARS) {
			return sb.toString()
		}
		var end = MAX_ENTRY_CHARS - 1
		if (end > 0 && Character.isHighSurrogate(sb[end - 1])) {
			end--
		}
		return sb.substring(0, end) + "\n"
	}

	private fun formatThrowableLines(throwable: Throwable): List<String> {
		val sw = StringWriter()
		PrintWriter(sw).use { pw -> throwable.printStackTrace(pw) }
		val rawLines = sw.toString().lineSequence().toList()
		val result = ArrayList<String>(minOf(rawLines.size, MAX_STACK_TRACE_LINES + 1))
		for ((idx, raw) in rawLines.withIndex()) {
			if (idx >= MAX_STACK_TRACE_LINES) {
				result.add("\t... (${rawLines.size - MAX_STACK_TRACE_LINES} more lines)")
				break
			}
			val cleaned = redact(raw).replace('\r', ' ').trimEnd()
			val indented = if (cleaned.startsWith("\t")) cleaned else "\t$cleaned"
			result.add(indented)
		}
		return result
	}

	private fun sanitizeInline(input: String): String =
		redact(input).replace(controlCharsRegex, " ").trim()

	private fun redact(input: String): String {
		var out = uuidRegex.replace(input, "[REDACTED_UUID]")
		out = longHexRegex.replace(out, "[REDACTED_HEX]")
		return out
	}

	private fun truncateUtf8Safe(text: String, maxBytes: Int): String {
		if (maxBytes <= 0) return ""
		if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
		var end = text.length
		while (end > 0) {
			val sub = text.substring(0, end)
			if (sub.toByteArray(Charsets.UTF_8).size <= maxBytes) {
				return sub
			}
			end--
			if (end > 0 && Character.isLowSurrogate(text[end])) {
				end--
			}
		}
		return ""
	}
}
