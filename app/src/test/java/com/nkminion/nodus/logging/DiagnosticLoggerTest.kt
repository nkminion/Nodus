package com.nkminion.nodus.logging

import android.Manifest
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.core.content.IntentCompat
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.nkminion.nodus.MainActivity
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.service.FakeMeshNetwork
import com.nkminion.nodus.service.InMemoryKeyStore
import com.nkminion.nodus.service.InMemoryMessageDao
import com.nkminion.nodus.service.InMemoryNodeDao
import com.nkminion.nodus.service.MeshService
import com.nkminion.nodus.service.MeshTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DiagnosticLoggerTest {

	private lateinit var app: Application

	@Before
	fun setUp() {
		Dispatchers.setMain(Dispatchers.Unconfined)
		app = RuntimeEnvironment.getApplication()
		DiagnosticLogger.resetForTest(clearHooks = true, deleteFiles = true)
		File(app.cacheDir, DiagnosticLogger.LOG_DIR_NAME).deleteRecursively()
		ShadowToast.reset()
		MeshService.resetQuitState()
		PeerRepository.clearAll()
	}

	@After
	fun tearDown() {
		DiagnosticLogger.resetForTest(clearHooks = true, deleteFiles = true)
		File(app.cacheDir, DiagnosticLogger.LOG_DIR_NAME).deleteRecursively()
		ShadowToast.reset()
		PeerRepository.clearAll()
		MeshService.resetQuitState()
		Dispatchers.resetMain()
	}

	@Test
	fun persistenceAcrossReinitializationAndQuitAction_preservesExistingLogs() {
		val fixedTime = AtomicLong(1_700_000_000_000L)
		DiagnosticLogger.nowMsProvider = { fixedTime.get() }
		DiagnosticLogger.init(app)
		DiagnosticLogger.logEvent("TEST_BOOT", "first session event")
		DiagnosticLogger.logError("TEST_ERR", "first session error", IllegalStateException("boom"))
		DiagnosticLogger.flush()

		val logFile = DiagnosticLogger.logFileForTest()!!
		assertTrue(logFile.exists())
		val firstContent = logFile.readText()
		assertTrue(firstContent.contains("first session event"))
		assertTrue(firstContent.contains("IllegalStateException: boom"))

		// Simulate process restart in same cacheDir without deleting log files.
		DiagnosticLogger.resetForTest(clearHooks = true, deleteFiles = false)
		DiagnosticLogger.nowMsProvider = { fixedTime.addAndGet(5_000L) }
		DiagnosticLogger.init(app)
		DiagnosticLogger.logEvent("TEST_REBOOT", "second session event")
		DiagnosticLogger.flush()

		// Simulate Quit App on MeshService; logs must stay persisted alongside APP_CLOSE reason=QUIT_ACTION.
		val network = FakeMeshNetwork()
		try {
			val node = network.createNode("QuitNode", "00000000-0000-0000-0000-000000000310")
			node.service.onStartCommand(Intent(app, MeshService::class.java).apply {
				action = "ACTION_STOP_SERVICE"
			}, 0, 1)
			shadowOf(Looper.getMainLooper()).idle()
		} finally {
			network.shutDown()
		}
		DiagnosticLogger.flush()

		val finalContent = File(
			File(app.cacheDir, DiagnosticLogger.LOG_DIR_NAME),
			DiagnosticLogger.LOG_FILE_NAME
		).readText()
		assertTrue(finalContent.contains("first session event"))
		assertTrue(finalContent.contains("IllegalStateException: boom"))
		assertTrue(finalContent.contains("second session event"))
		assertTrue(finalContent.contains("[APP_CLOSE] reason=QUIT_ACTION"))
	}

	@Test
	fun ringBufferRotation_capsAt256KbAndEvictsOldestEntriesCleanly() {
		DiagnosticLogger.init(app)
		val payload = "X".repeat(160)
		for (i in 0 until 1700) {
			DiagnosticLogger.logEvent("ROTATE", "seq=$i $payload")
		}
		DiagnosticLogger.flush()

		val logFile = DiagnosticLogger.logFileForTest()!!
		assertTrue(logFile.exists())
		assertTrue(
			"Expected file size <= 256 KB but was ${logFile.length()}",
			logFile.length() <= DiagnosticLogger.DEFAULT_MAX_FILE_BYTES.toLong()
		)
		val content = logFile.readText()
		assertFalse("Oldest entry seq=0 should have been evicted", content.contains("seq=0 "))
		assertTrue("Newest entry seq=1699 should remain", content.contains("seq=1699 "))
		assertFalse("Kept file should start on a timestamped header", content.startsWith("\t"))
	}

	@Test
	fun ringBufferRotation_neverLeavesOrphanedStackTraceLinesWhenTrimmingErrors() {
		DiagnosticLogger.maxFileBytes = 2048
		DiagnosticLogger.init(app)
		for (i in 0 until 12) {
			DiagnosticLogger.logError("STACK", "err=$i", RuntimeException("failure-$i"))
		}
		DiagnosticLogger.flush()

		val logFile = DiagnosticLogger.logFileForTest()!!
		assertTrue(logFile.length() <= 2048L)
		val lines = logFile.readLines()
		assertTrue(lines.isNotEmpty())
		assertFalse("First line must not be an orphaned stack frame", lines.first().startsWith("\t"))
		assertTrue(lines.joinToString("\n").contains("err=11"))
	}

	@Test
	fun initialization_prunesEntriesOlderThan24HoursIncludingStackTracesAndKeepsRecentEntries() {
		val nowMs = 1_700_100_000_000L
		val olderThan24h = Instant.ofEpochMilli(nowMs - DiagnosticLogger.DEFAULT_RETENTION_MS - 60_000L)
		val justOver24h = Instant.ofEpochMilli(nowMs - DiagnosticLogger.DEFAULT_RETENTION_MS - 1L)
		val recent23h = Instant.ofEpochMilli(nowMs - DiagnosticLogger.DEFAULT_RETENTION_MS + 3_600_000L)
		val recent10s = Instant.ofEpochMilli(nowMs - 10_000L)

		val logsDir = File(app.cacheDir, DiagnosticLogger.LOG_DIR_NAME).apply { mkdirs() }
		val logFile = File(logsDir, DiagnosticLogger.LOG_FILE_NAME)
		logFile.writeText(
			buildString {
				append("$olderThan24h [I] [OLD] stale event\n")
				append("$justOver24h [E] [OLD_ERR] stale error\n")
				append("\tjava.lang.IllegalStateException: stale trace\n")
				append("\tat com.example.Old.fail(Old.kt:10)\n")
				append("$recent23h [I] [KEEP_23H] recent event 23h\n")
				append("$recent10s [E] [KEEP_10S] recent error 10s\n")
				append("\tjava.lang.IllegalStateException: fresh trace\n")
				append("\tat com.example.Fresh.ok(Fresh.kt:42)\n")
			}
		)

		DiagnosticLogger.nowMsProvider = { nowMs }
		DiagnosticLogger.init(app)

		val pruned = logFile.readText()
		assertFalse(pruned.contains("stale event"))
		assertFalse(pruned.contains("stale error"))
		assertFalse(pruned.contains("stale trace"))
		assertFalse(pruned.contains("Old.fail"))
		assertTrue(pruned.contains("recent event 23h"))
		assertTrue(pruned.contains("recent error 10s"))
		assertTrue(pruned.contains("fresh trace"))
		assertTrue(pruned.contains("Fresh.ok"))
	}

	@Test
	fun concurrentWrites_acrossThreads_persistAllEntriesWithoutCorruption() {
		DiagnosticLogger.init(app)
		val threadCount = 12
		val perThread = 60
		val pool = Executors.newFixedThreadPool(threadCount)
		val startGate = CountDownLatch(1)
		val doneGate = CountDownLatch(threadCount)

		try {
			for (t in 0 until threadCount) {
				pool.submit {
					startGate.await()
					for (i in 0 until perThread) {
						DiagnosticLogger.logEvent("CONC", "worker=$t seq=$i")
					}
					doneGate.countDown()
				}
			}
			startGate.countDown()
			assertTrue("Concurrent workers timed out", doneGate.await(10, TimeUnit.SECONDS))
		} finally {
			pool.shutdownNow()
		}

		DiagnosticLogger.flush()
		val lines = DiagnosticLogger.logFileForTest()!!.readLines()
		assertEquals(threadCount * perThread, lines.size)
		for (t in 0 until threadCount) {
			for (i in 0 until perThread) {
				assertTrue(
					"Missing worker=$t seq=$i",
					lines.any { it.endsWith("[CONC] worker=$t seq=$i") }
				)
			}
		}
	}

	@Test
	fun fileProviderUriAndShareIntent_snapshotsContentUri_andHandlesEmptyOrClearedState() {
		DiagnosticLogger.init(app)
		assertNull(DiagnosticLogger.snapshotLogFile(app))
		assertNull(DiagnosticLogger.createShareLogsIntent(app))
		assertFalse(DiagnosticLogger.shareLogsOrToast(app))
		assertTrue(
			ShadowToast.getTextOfLatestToast().orEmpty()
				.contains("No error logs available")
		)

		DiagnosticLogger.logEvent("SHARE_TEST", "persisted line before share")
		DiagnosticLogger.flush()

		val chooser = DiagnosticLogger.createShareLogsIntent(app)
		assertNotNull(chooser)
		assertEquals(Intent.ACTION_CHOOSER, chooser!!.action)
		assertTrue((chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

		val sendIntent = IntentCompat.getParcelableExtra(
			chooser,
			Intent.EXTRA_INTENT,
			Intent::class.java
		)
		assertNotNull(sendIntent)
		assertEquals(Intent.ACTION_SEND, sendIntent!!.action)
		assertEquals("text/plain", sendIntent.type)
		assertTrue((sendIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

		val uri = IntentCompat.getParcelableExtra(sendIntent, Intent.EXTRA_STREAM, Uri::class.java)
		assertNotNull(uri)
		assertEquals("content", uri!!.scheme)
		assertEquals("${app.packageName}.fileprovider", uri.authority)
		assertTrue(uri.path.orEmpty().startsWith("/diagnostic_logs/"))

		val resolvedContent = app.contentResolver.openInputStream(uri)?.use {
			it.readBytes().toString(Charsets.UTF_8)
		}
		assertNotNull(resolvedContent)
		assertTrue(resolvedContent!!.contains("persisted line before share"))

		// Appending after snapshot must not mutate the already-created share snapshot.
		DiagnosticLogger.logEvent("SHARE_TEST", "appended after snapshot")
		DiagnosticLogger.flush()
		val postAppendSnapshot = app.contentResolver.openInputStream(uri)?.use {
			it.readBytes().toString(Charsets.UTF_8)
		}
		assertFalse(postAppendSnapshot.orEmpty().contains("appended after snapshot"))

		DiagnosticLogger.clearLogs()
		assertEquals(0L, DiagnosticLogger.getLogFileSizeBytes())
		assertNull(DiagnosticLogger.createShareLogsIntent(app))
	}

	@Test
	fun uncaughtExceptionHandler_flushesSynchronouslyBeforeDelegatingToPreviousHandler() {
		val recordedThread = AtomicReference<Thread?>()
		val recordedThrowable = AtomicReference<Throwable?>()
		val persistedAtDelegationTime = AtomicReference<String>("")

		val previousHandler = Thread.UncaughtExceptionHandler { thread, throwable ->
			recordedThread.set(thread)
			recordedThrowable.set(throwable)
			val file = DiagnosticLogger.logFileForTest()
			persistedAtDelegationTime.set(file?.takeIf { it.exists() }?.readText().orEmpty())
		}

		val originalDefault = Thread.getDefaultUncaughtExceptionHandler()
		try {
			Thread.setDefaultUncaughtExceptionHandler(previousHandler)
			DiagnosticLogger.init(app)

			DiagnosticLogger.logEvent("PRE_CRASH", "pending async breadcrumb")
			val crash = IllegalStateException("fatal mesh error")
			Thread.getDefaultUncaughtExceptionHandler()!!
				.uncaughtException(Thread.currentThread(), crash)

			assertSame(Thread.currentThread(), recordedThread.get())
			assertSame(crash, recordedThrowable.get())
			val flushedBeforeDelegate = persistedAtDelegationTime.get()
			assertTrue(flushedBeforeDelegate.contains("pending async breadcrumb"))
			assertTrue(flushedBeforeDelegate.contains("[UNCAUGHT_EXCEPTION]"))
			assertTrue(flushedBeforeDelegate.contains("IllegalStateException: fatal mesh error"))
		} finally {
			DiagnosticLogger.resetForTest(clearHooks = true, deleteFiles = true)
			Thread.setDefaultUncaughtExceptionHandler(originalDefault)
		}
	}

	@Test
	fun privacyRedaction_stripsUuidsAndHexSecretsFromMessagesAndThrowables() {
		DiagnosticLogger.init(app)
		val secretUuid = "123e4567-e89b-12d3-a456-426614174000"
		val secretHex = "0123456789abcdef".repeat(4)

		DiagnosticLogger.logEvent("PRIVACY", "peer=$secretUuid token=$secretHex")
		DiagnosticLogger.logError(
			"PRIVACY_ERR",
			"failure for $secretUuid",
			IllegalArgumentException("bad key $secretHex for $secretUuid")
		)
		DiagnosticLogger.flush()

		val content = DiagnosticLogger.logFileForTest()!!.readText()
		assertFalse(content.contains(secretUuid))
		assertFalse(content.contains(secretHex))
		assertTrue(content.contains("[REDACTED_UUID]"))
		assertTrue(content.contains("[REDACTED_HEX]"))
	}

	@Test
	fun mainActivityAndMeshService_logLifecycleAndMeshErrorsSafelyWithoutPeerUuids() {
		shadowOf(app).grantPermissions(
			Manifest.permission.BLUETOOTH_ADVERTISE,
			Manifest.permission.BLUETOOTH_CONNECT,
			Manifest.permission.BLUETOOTH_SCAN,
			Manifest.permission.NEARBY_WIFI_DEVICES,
			Manifest.permission.POST_NOTIFICATIONS
		)

		val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
		val activity = controller.get()
		shadowOf(Looper.getMainLooper()).idle()

		controller.stop()
		controller.start()
		activity.finish()
		controller.pause().stop().destroy()
		shadowOf(Looper.getMainLooper()).idle()

		val network = FakeMeshNetwork()
		try {
			val peerAUuid = "00000000-0000-0000-0000-000000000301"
			val peerBUuid = "00000000-0000-0000-0000-000000000302"
			val peerDUuid = "00000000-0000-0000-0000-000000000305"
			val nodeA = network.createNode("Alice", peerAUuid)
			val nodeB = network.createNode("Bob", peerBUuid)
			val nodeD = network.createNode("Dave", peerDUuid)
			network.connectAndAwait(nodeA, nodeB, expectAuthenticated = false)
			network.connectAndAwait(nodeA, nodeD, expectAuthenticated = false)
			val endpointBOnA = nodeA.service.connectedEndpointFor(peerBUuid)!!
			network.disconnectEndpoint(peerAUuid, endpointBOnA)

			// Verify advertising/discovery ApiException logging without leaking UUIDs.
			val advFailTransport = object : MeshTransport {
				override fun sendPayload(endpointId: String, payload: Payload): Task<Void> =
					Tasks.forResult(null)
				override fun disconnectFromEndpoint(endpointId: String) = Unit
				override fun acceptConnection(endpointId: String, payloadCallback: com.google.android.gms.nearby.connection.PayloadCallback): Task<Void> =
					Tasks.forResult(null)
				override fun rejectConnection(endpointId: String): Task<Void> = Tasks.forResult(null)
				override fun requestConnection(name: String, endpointId: String, connectionLifecycleCallback: ConnectionLifecycleCallback): Task<Void> =
					Tasks.forResult(null)
				override fun startAdvertising(
					name: String,
					serviceId: String,
					connectionLifecycleCallback: ConnectionLifecycleCallback,
					options: AdvertisingOptions
				): Task<Void> = Tasks.forException(ApiException(Status(ConnectionsStatusCodes.ERROR)))
				override fun startDiscovery(
					serviceId: String,
					endpointDiscoveryCallback: EndpointDiscoveryCallback,
					options: DiscoveryOptions
				): Task<Void> = Tasks.forException(ApiException(Status(ConnectionsStatusCodes.ERROR)))
				override fun stopAdvertising() = Unit
				override fun stopDiscovery() = Unit
				override fun stopAllEndpoints() = Unit
			}
			val failingService = Robolectric.buildService(MeshService::class.java).get()
			failingService.initForTest(
				uuid = "00000000-0000-0000-0000-000000000303",
				displayName = "FailNode",
				transport = advFailTransport,
				nodeDao = InMemoryNodeDao(),
				messageDao = InMemoryMessageDao(),
				keyStore = InMemoryKeyStore(),
				enforcePermissions = false
			)
			failingService.startMesh()
			shadowOf(Looper.getMainLooper()).idle()
			failingService.onDestroy()

			// Also verify requestConnection ApiException logging through MeshService.
			val nodeC = network.createNode("Charlie", "00000000-0000-0000-0000-000000000304")
			val targetUuid = "00000000-0000-0000-0000-000000000399"
			nodeC.transport.nextRequestConnectionFailure =
				ApiException(Status(ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN))
			@Suppress("DEPRECATION")
			nodeC.transport.discoveryCallback!!.onEndpointFound(
				"ep_dead",
				com.google.android.gms.nearby.connection.DiscoveredEndpointInfo("nodus_v1", targetUuid)
			)
			shadowOf(Looper.getMainLooper()).idle()
		} finally {
			network.shutDown()
		}

		DiagnosticLogger.flush()
		val logText = DiagnosticLogger.logFileForTest()!!.readText()
		assertTrue(logText.contains("[APP_OPEN] version="))
		assertTrue(logText.contains("sdk=${Build.VERSION.SDK_INT}"))
		assertTrue(logText.contains("hasMeshPermissions=true"))
		assertTrue(logText.contains("[APP_BACKGROUND]"))
		assertTrue(logText.contains("[APP_FOREGROUND]"))
		assertTrue(logText.contains("[APP_CLOSE] reason=ACTIVITY_FINISH"))
		assertTrue(logText.contains("[MESH_DISCONNECT] Endpoint disconnected (remainingConnected=1)"))
		assertTrue(logText.contains("[MESH_ADVERTISING] startAdvertising failed (statusCode=${ConnectionsStatusCodes.ERROR})"))
		assertTrue(logText.contains("[MESH_DISCOVERY] startDiscovery failed (statusCode=${ConnectionsStatusCodes.ERROR})"))
		assertTrue(logText.contains("[MESH_CONNECTION] requestConnection failed (statusCode=${ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN})"))
		assertTrue(logText.contains("[APP_CLOSE] reason=SERVICE_DESTROY"))
		assertFalse(logText.contains("00000000-0000-0000-0000-000000000301"))
		assertFalse(logText.contains("00000000-0000-0000-0000-000000000302"))
		assertFalse(logText.contains("00000000-0000-0000-0000-000000000303"))
		assertFalse(logText.contains("00000000-0000-0000-0000-000000000304"))
		assertFalse(logText.contains("00000000-0000-0000-0000-000000000305"))
		assertFalse(logText.contains("00000000-0000-0000-0000-000000000399"))
		assertFalse(logText.contains("Alice"))
		assertFalse(logText.contains("Bob"))
		assertFalse(logText.contains("Charlie"))
		assertFalse(logText.contains("Dave"))
	}
}
