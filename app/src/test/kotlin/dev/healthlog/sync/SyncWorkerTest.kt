package dev.healthlog.sync

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.os.Build
import android.os.Looper
import android.os.Process
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.changes.Change
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.response.ChangesResponse
import androidx.health.connect.client.units.Mass
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.installHealthConnect
import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.sync.Notifier
import dev.healthlog.sync.sync.RunResult
import dev.healthlog.sync.sync.SyncReceiver
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** Whole runs of the worker, against a server and a Health Connect that always has more to read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncWorkerTest {
    private val app = RuntimeEnvironment.getApplication() as SyncApp
    private val state get() = app.appState
    private val server = MockWebServer()
    private val runBudget = SyncWorker.runBudget
    private val foregroundRound = SyncWorker.foregroundRound

    @Before
    fun pairedWithMoreToImportThanOneRunManages() {
        Security.addProvider(FakeKeystore)
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        installHealthConnect(app, Int.MAX_VALUE.toLong())
        app.healthConnect = { endlessHealthConnect }
        // Every run is out of time at once.
        SyncWorker.runBudget = Duration.ZERO
        SyncWorker.foregroundRound = Duration.ZERO
        runBlocking {
            app.disconnect()
            state.savePairing(server.url("/").toString(), FakeKeystore.seal("token"))
            state.agree(DataGroup.entries.toSet(), setOf(DataGroup.BODY))
        }
    }

    @After
    fun leaveNothingBehind() {
        SyncWorker.runBudget = runBudget
        SyncWorker.foregroundRound = foregroundRound
        runBlocking { app.disconnect() }
        server.shutdown()
        Security.removeProvider(FakeKeystore.name)
    }

    private fun worker(trigger: String, attempt: Int = 0) =
        TestListenableWorkerBuilder<SyncWorker>(app, workDataOf(SyncWorker.KEY_TRIGGER to trigger)).setRunAttemptCount(attempt).build()

    private fun serverAnswers() = server.enqueue(MockResponse().setBody("""{"data":{"wantedTypes":["WeightRecord"]}}"""))

    /** What WorkManager still holds, by when it starts. */
    private fun delays(): List<Long> = runBlocking {
        WorkManager.getInstance(app).getWorkInfosByTagFlow(SyncWorker::class.java.name).first()
            .filter { !it.state.isFinished && it.periodicityInfo == null }.map { it.initialDelayMillis }
    }

    private fun tapPause() {
        SyncReceiver().onReceive(app, shadowOf(Notifier.progress(app).actions.single().actionIntent).savedIntent)
        val end = System.nanoTime() + 10_000_000_000
        while (runBlocking { !state.importHeld() } || app.scope.coroutineContext[Job]!!.children.any()) {
            assertTrue("The receiver did not finish.", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** A first import in its foreground service, waiting for a server that does not answer its second round. */
    private fun CoroutineScope.importAtWork() = async(Dispatchers.Default) { worker(SyncWorker.TRIGGER_MANUAL).doWork() }.also {
        secondRoundHangs()
    }

    private fun secondRoundHangs() {
        serverAnswers()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        // The second question to the server is the same run going on.
        repeat(2) { assertNotNull(server.takeRequest(10, TimeUnit.SECONDS)) }
    }

    @Test
    fun `the button ends the import at work, in the middle of a request`() = runBlocking {
        val import = importAtWork()
        // The user had opened the app and changed something while it ran.
        assertEquals(Result.success(), worker(SyncWorker.TRIGGER_MANUAL).doWork())
        SyncWorker.syncAfterChange(app)
        assertEquals(listOf(0L), delays())

        tapPause()
        assertEquals(Result.success(), withTimeout(10_000) { import.await() })
        assertEquals("nothing starts again by itself", emptyList<Long>(), delays())
        assertTrue(state.status.first().importPaused)
        SyncWorker.syncNow(app)
        assertFalse("a tap goes on with it", state.status.first().importPaused)
    }

    @Test
    fun `after a pause the import takes one short step an hour`() = runBlocking {
        SyncWorker.schedulePeriodic(app)
        state.holdImport()
        for (trigger in listOf(SyncWorker.TRIGGER_PERIODIC, SyncWorker.TRIGGER_MANUAL)) {
            serverAnswers()
            assertEquals(Result.success(), worker(trigger).doWork())
            assertTrue(state.status.first().backfillPending)
            assertEquals(trigger, emptyList<Long>(), delays())
            // Nor when the server asks to come back later.
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5"))
            assertEquals(Result.success(), worker(trigger).doWork())
            assertEquals(trigger, emptyList<Long>(), delays())
        }
        val hourly = WorkManager.getInstance(app).getWorkInfosByTagFlow(SyncWorker::class.java.name).first().single { it.periodicityInfo != null }
        assertEquals(WorkInfo.State.ENQUEUED, hourly.state)
    }

    @Test
    fun `after Android's six hours the short steps follow each other`() = runBlocking {
        state.holdImport(until = System.currentTimeMillis() + 3_600_000)
        serverAnswers()
        assertEquals(Result.success(), worker(SyncWorker.TRIGGER_CONTINUE).doWork())
        assertEquals(listOf(60_000L), delays())
    }

    @Test
    fun `a run stopped by Android is not done, and after six hours the import stays out of the foreground for a day`() = runBlocking {
        var ended: Result? = null
        val worker = worker(SyncWorker.TRIGGER_MANUAL)
        val import = launch(Dispatchers.Default) { ended = worker.doWork() }
        secondRoundHangs()

        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.VANILLA_ICE_CREAM)
        try {
            worker.stop(WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT)
            import.cancelAndJoin()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 33)
        }
        assertEquals(null, ended)
        assertTrue(state.importHeld())
        assertFalse(state.importHeld(now = System.currentTimeMillis() + Duration.ofHours(25).toMillis()))
    }

    /** One run that has a weight to send, against a server that gives [answers] for it, one after the other. */
    private suspend fun runWithAWeight(attempt: Int, vararg answers: String): Pair<Result, List<String?>> {
        app.healthConnect = { healthConnect(listOf(UpsertionChange(weight))) }
        serverAnswers()
        for (answer in answers) server.enqueue(MockResponse().setBody("""{"data":{"results":[{"kind":"record","index":0,$answer}]},"error":null}"""))
        val before = server.requestCount
        val result = worker(SyncWorker.TRIGGER_PERIODIC, attempt).doWork()
        val requests = List(server.requestCount - before) { server.takeRequest(10, TimeUnit.SECONDS)!! }
        return result to requests.mapNotNull { it.getHeader("Idempotency-Key") }
    }

    private suspend fun token() = app.syncStore.load("${state.pairingId()}/WeightRecord").changesToken

    @Test
    fun `a reading the server had trouble storing is sent again under a new key`() = runBlocking {
        val (_, keys) = runWithAWeight(attempt = 0, """"status":"rejected","reason":"upsert_failed"""", """"status":"inserted"""")
        assertEquals("the server must not hand out its first answer again", 2, keys.toSet().size)
        assertEquals("next", token())
    }

    @Test
    fun `a reading the server cannot store holds the change log back for two retries and no longer`() = runBlocking {
        val failed = """"status":"skipped","reason":"write_failed""""
        val keys = mutableListOf<String?>()
        for (attempt in 0..1) {
            val (result, sent) = runWithAWeight(attempt, failed, failed)
            assertEquals(Result.retry(), result)
            assertEquals("token", token())
            keys += sent
        }
        val (result, sent) = runWithAWeight(attempt = 2, failed, failed)
        assertEquals(Result.success(), result)
        assertEquals("next", token())
        assertEquals("the screen says so", 1, state.status.first().lastDropped)
        // The first of each run is the same batch, the second asks anew each time.
        assertEquals(4, (keys + sent).toSet().size)
    }

    @Test
    fun `a reading the server's database refuses is sent once, passed over and named`() = runBlocking {
        // One round, so the run ends with this batch.
        state.holdImport()
        val (result, keys) = runWithAWeight(attempt = 0, """"status":"skipped","reason":"unwritable"""")
        assertEquals(Result.success(), result)
        assertEquals(1, keys.size)
        assertEquals("next", token())
        val status = state.status.first()
        assertEquals(1, status.lastDropped)
        assertEquals(mapOf("unwritable" to 1L), status.runs.first().skipped)
    }

    @Test
    fun `a reading of which the server refused a part is sent once and stands as partly stored in the history`() = runBlocking {
        state.holdImport()
        val (result, keys) = runWithAWeight(attempt = 0, """"status":"inserted","refusedRows":{"count":1,"reason":"unwritable"}""")
        assertEquals(Result.success(), result)
        assertEquals(1, keys.size)
        assertEquals("next", token())
        val run = state.status.first().runs.first()
        assertEquals(Triple(1, 0L, 1L), Triple(run.sent, run.stored, run.partial))
        assertNull(state.lastError())
    }

    @Test
    fun `what a run left open is named whole`() {
        fun run(unreadable: Set<String>, days: Boolean) =
            SyncWorker.leftOpen(RunResult(1, 0, 0, backfillPending = false, unreadable = unreadable, screenTimeOpen = days))
        assertNull(run(emptySet(), days = false))
        assertEquals(SyncError.HEALTH_CONNECT_BUSY, run(setOf("WeightRecord"), days = false))
        assertEquals(SyncError.SERVER, run(emptySet(), days = true))
        assertEquals(SyncError.SERVER_AND_HEALTH_CONNECT_BUSY, run(setOf("WeightRecord"), days = true))
    }

    @Test
    fun `a batch that met a busy database goes out again as it was`() = runBlocking {
        // One round, so the run ends with this batch.
        state.holdImport()
        app.healthConnect = { healthConnect(listOf(UpsertionChange(weight))) }
        val keys = listOf(
            MockResponse().setResponseCode(503),
            MockResponse().setBody("""{"data":{"results":[{"kind":"record","index":0,"status":"inserted"}]},"error":null}"""),
        ).map { answer ->
            serverAnswers()
            server.enqueue(answer)
            val before = server.requestCount
            worker(SyncWorker.TRIGGER_PERIODIC).doWork()
            List(server.requestCount - before) { server.takeRequest(10, TimeUnit.SECONDS)!! }.mapNotNull { it.getHeader("Idempotency-Key") }.single()
        }
        assertEquals(keys[0], keys[1])
        assertEquals("next", token())
        assertEquals(0, state.status.first().lastDropped)
    }

    @Test
    fun `what the server asks for again goes out under a new key, and a retry of it under the same one`() = runBlocking {
        state.holdImport()
        app.healthConnect = { healthConnect(listOf(UpsertionChange(weight))) }
        // The same batch every time; HealthLog hands out its first answer to a key it has seen for a day.
        val keys = listOf(
            "",
            ""","rereads":{"WeightRecord":{"key":"k1","from":null}}""",
            ""","rereads":{"WeightRecord":{"key":"k1","from":"2026-11-01T00:00:00.000Z"}}""",
            ""","rereads":{"WeightRecord":{"key":"k2","from":null}}""",
        ).map { asks ->
            server.enqueue(MockResponse().setBody("""{"data":{"wantedTypes":["WeightRecord"]$asks}}"""))
            server.enqueue(MockResponse().setBody("""{"data":{"results":[{"kind":"record","index":0,"status":"inserted"}]},"error":null}"""))
            val before = server.requestCount
            worker(SyncWorker.TRIGGER_PERIODIC).doWork()
            List(server.requestCount - before) { server.takeRequest(10, TimeUnit.SECONDS)!! }.mapNotNull { it.getHeader("Idempotency-Key") }.first()
        }
        assertEquals("the same request, moved or not", keys[1], keys[2])
        assertEquals(3, keys.toSet().size)
    }

    @Test
    fun `a server that fails on the days of phone use gets everything else, and the run says that it failed`() = runBlocking {
        assumeTrue(UsageAccess.OFFERED)
        shadowOf(app.getSystemService(AppOpsManager::class.java))
            .setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName, AppOpsManager.MODE_ALLOWED)
        // One unlock, so there is one day to send.
        shadowOf(app.getSystemService(UsageStatsManager::class.java))
            .addEvent("android", System.currentTimeMillis() - 1_000, UsageEvents.Event.KEYGUARD_HIDDEN)
        app.healthConnect = { healthConnect(listOf(UpsertionChange(weight))) }
        // One round, so the run ends with the days.
        state.holdImport()
        fun run(days: MockResponse): List<String> {
            server.enqueue(MockResponse().setBody("""{"data":{"wantedTypes":["WeightRecord"],"wantedAggregates":["SCREEN_TIME_DAY"]}}"""))
            server.enqueue(MockResponse().setBody("""{"data":{"results":[{"kind":"record","index":0,"status":"inserted"}]},"error":null}"""))
            server.enqueue(days)
            val before = server.requestCount
            assertEquals(Result.success(), runBlocking { worker(SyncWorker.TRIGGER_PERIODIC).doWork() })
            return List(server.requestCount - before) { server.takeRequest(10, TimeUnit.SECONDS)!!.body.readUtf8() }
        }

        val sent = run(MockResponse().setResponseCode(503))
        assertTrue("the weight, then the days", "WeightRecord" in sent[1] && "SCREEN_TIME_DAY" in sent[2])
        assertEquals("next", token())
        assertEquals(SyncError.SERVER, state.lastError())
        assertNotNull(state.status.first().lastSuccessAt)

        val stored = """{"data":{"results":[{"kind":"aggregate","index":0,"status":"inserted"}]},"error":null}"""
        assertTrue("SCREEN_TIME_DAY" in run(MockResponse().setBody(stored))[2])
        assertNull("the days are through", state.lastError())
    }

    @Test
    fun `a server error moves nothing`() = runBlocking {
        app.healthConnect = { healthConnect(listOf(UpsertionChange(weight))) }
        for (code in listOf(500, 502, 503, 504)) {
            serverAnswers()
            server.enqueue(MockResponse().setResponseCode(code))
            assertEquals(Result.retry(), worker(SyncWorker.TRIGGER_PERIODIC).doWork())
            assertEquals("token", token())
        }
    }
}

private val weight = WeightRecord(
    time = Instant.now(), zoneOffset = ZoneOffset.UTC, weight = Mass.kilograms(80.0),
    metadata = Metadata.manualEntryWithId("6f1c1b1e-2f0a-4a4e-9c57-0d3a0f5b7a11"),
)

/** Everything is allowed, and the change log never ends. */
private val endlessHealthConnect = healthConnect(emptyList(), next = "token")

/** Everything is allowed, and the change log always has [changes] and more behind them. */
private fun healthConnect(changes: List<Change>, next: String = "next"): HealthConnectClient {
    val permissions = fake<PermissionController> { name ->
        if (name == "getGrantedPermissions") RecordKinds.permissions(RecordKinds.all) else error(name)
    }
    val features = fake<HealthConnectFeatures> { name ->
        if (name == "getFeatureStatus") HealthConnectFeatures.FEATURE_STATUS_AVAILABLE else error(name)
    }
    return fake { name ->
        when (name) {
            "getPermissionController" -> permissions
            "getFeatures" -> features
            "getChangesToken" -> "token"
            "getChanges" -> ChangesResponse(changes, next, hasMore = true, changesTokenExpired = false)
            else -> error(name)
        }
    }
}

private inline fun <reified T : Any> fake(crossinline answer: (String) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T

/** Robolectric has no Android keystore. This one holds the app's one key. */
private object FakeKeystore : Provider("AndroidKeyStore", 1.0, "for tests") {
    private fun readResolve(): Any = FakeKeystore
    private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")

    init {
        put("KeyStore.AndroidKeyStore", Spi::class.java.name)
    }

    fun seal(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray()))
    }

    class Spi : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key = key
        override fun engineContainsAlias(alias: String) = true
        override fun engineIsKeyEntry(alias: String) = true
        override fun engineSize() = 1
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineDeleteEntry(alias: String) = Unit
        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCreationDate(alias: String): Date? = null
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = Unit
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCertificateAlias(cert: Certificate): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    }
}
