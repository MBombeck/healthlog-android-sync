package dev.healthlog.sync.screen

import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireApp
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.screen.UsageEvent.Kind.PAUSED
import dev.healthlog.sync.screen.UsageEvent.Kind.RESUMED
import dev.healthlog.sync.screen.UsageEvent.Kind.SCREEN_OFF
import dev.healthlog.sync.screen.UsageEvent.Kind.UNLOCK
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ScreenTimeDaysTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.parse("2026-12-05")
    private val later = Instant.parse("2026-12-10T12:00:00Z")

    private val apps = mapOf(
        "org.example.chat" to AppInfo("Chat", "social"),
        "org.example.tube" to AppInfo("Tube", "video"),
        "org.example.mail" to AppInfo("Mail", "productivity"),
    )
    private val info: (String) -> AppInfo = { apps[it] ?: AppInfo(null, "other") }

    private fun at(local: String): Long = LocalDateTime.parse(local).atZone(berlin).toInstant().toEpochMilli()
    private fun ev(local: String, kind: UsageEvent.Kind, pkg: String = "", cls: String = "Main") =
        UsageEvent(at(local), kind, pkg, if (pkg.isEmpty()) "" else cls)

    /** [pkg] in front from [from] to [to], local times. */
    private fun use(pkg: String, from: String, to: String) = listOf(ev(from, RESUMED, pkg), ev(to, PAUSED, pkg))

    private fun compute(
        events: List<UsageEvent>,
        days: List<LocalDate> = listOf(day),
        now: Instant = later,
        excluded: Set<String> = emptySet(),
        appLevel: Boolean = false,
    ) = ScreenTimeDays.compute(events, days, berlin, now, excluded, info, appLevel, computedAt = "2026-12-10T12:00:00Z")

    @Test
    fun `a session across midnight is split between the two local days`() {
        val events = use("org.example.chat", "2026-12-05T23:40", "2026-12-06T00:25")
        val out = compute(events, days = listOf(day, day.plusDays(1)))
        assertEquals(listOf(20, 25), out.map { it.totalMinutes })
        assertEquals(listOf(20, 0), out.map { it.eveningMinutes })
    }

    @Test
    fun `the day the clocks go forward has 23 hours and an app open all of it counts 1380 minutes`() {
        val spring = LocalDate.parse("2026-03-29")
        val events = use("org.example.tube", "2026-03-28T22:00", "2026-03-30T02:00")
        val out = compute(events, days = listOf(spring))
        assertEquals(23 * 60, out.single().totalMinutes)
        // 21:00 to midnight is three hours on that day too, capped at 180.
        assertEquals(180, out.single().eveningMinutes)
    }

    @Test
    fun `the day the clocks go back has 25 hours and is capped at a full day`() {
        val autumn = LocalDate.parse("2026-10-25")
        // 01:30 to 03:30 local spans the repeated hour: three real hours.
        val events = listOf(
            UsageEvent(Instant.parse("2026-10-24T23:30:00Z").toEpochMilli(), RESUMED, "org.example.tube", "Main"),
            UsageEvent(Instant.parse("2026-10-25T02:30:00Z").toEpochMilli(), PAUSED, "org.example.tube", "Main"),
        )
        assertEquals(180, compute(events, days = listOf(autumn)).single().totalMinutes)
        val allDay = use("org.example.tube", "2026-10-24T22:00", "2026-10-26T02:00")
        assertEquals(1440, compute(allDay, days = listOf(autumn)).single().totalMinutes)
    }

    @Test
    fun `an app never paused counts up to the end of its day`() {
        val events = listOf(ev("2026-12-05T22:00", RESUMED, "org.example.chat"), ev("2026-12-06T09:00", UNLOCK))
        val out = compute(events, days = listOf(day, day.plusDays(1)))
        assertEquals(listOf(120, 0), out.map { it.totalMinutes })
    }

    @Test
    fun `an app never paused today counts up to now, and today is partial`() {
        val now = LocalDateTime.parse("2026-12-05T10:30").atZone(berlin).toInstant()
        val events = listOf(ev("2026-12-05T10:00", RESUMED, "org.example.chat"))
        val item = compute(events, now = now).single()
        assertEquals(30, item.totalMinutes)
        assertEquals(true, item.partial)
    }

    @Test
    fun `a completed day is not partial and a day after today is never sent`() {
        val now = LocalDateTime.parse("2026-12-06T08:00").atZone(berlin).toInstant()
        val out = compute(use("org.example.chat", "2026-12-05T10:00", "2026-12-05T10:10"), days = listOf(day, day.plusDays(1), day.plusDays(2)), now = now)
        assertEquals(listOf(false), out.map { it.partial })
    }

    @Test
    fun `the screen going off ends what was in front`() {
        val events = listOf(ev("2026-12-05T12:00", RESUMED, "org.example.chat"), ev("2026-12-05T12:15", SCREEN_OFF))
        assertEquals(15, compute(events).single().totalMinutes)
    }

    @Test
    fun `moving between two screens of one app is one stretch`() {
        val events = listOf(
            ev("2026-12-05T12:00", RESUMED, "org.example.chat", "List"),
            ev("2026-12-05T12:10", RESUMED, "org.example.chat", "Detail"),
            ev("2026-12-05T12:10", PAUSED, "org.example.chat", "List"),
            ev("2026-12-05T12:20", PAUSED, "org.example.chat", "Detail"),
        )
        assertEquals(20, compute(events).single().totalMinutes)
    }

    @Test
    fun `launchers, the system UI and this app are left out`() {
        val events = use("org.example.home", "2026-12-05T08:00", "2026-12-05T09:00") +
            use(ScreenTimeDays.SYSTEM_UI, "2026-12-05T09:00", "2026-12-05T10:00") +
            use("dev.healthlog.sync", "2026-12-05T10:00", "2026-12-05T11:00") +
            use("org.example.mail", "2026-12-05T11:00", "2026-12-05T11:30")
        val item = compute(events, excluded = setOf("org.example.home", ScreenTimeDays.SYSTEM_UI, "dev.healthlog.sync"), appLevel = true).single()
        assertEquals(30, item.totalMinutes)
        assertEquals(listOf("org.example.mail"), item.apps!!.map { it.packageName })
    }

    @Test
    fun `evening minutes start at 21 local`() {
        val events = use("org.example.tube", "2026-12-05T20:30", "2026-12-05T21:45")
        val item = compute(events).single()
        assertEquals(75, item.totalMinutes)
        assertEquals(45, item.eveningMinutes)
    }

    @Test
    fun `unlocks count per local day`() {
        val events = listOf(
            ev("2026-12-04T23:59", UNLOCK),
            ev("2026-12-05T00:01", UNLOCK),
            ev("2026-12-05T13:00", UNLOCK),
            ev("2026-12-05T23:59", UNLOCK),
            ev("2026-12-06T00:00", UNLOCK),
        )
        val out = compute(events, days = listOf(day.minusDays(1), day, day.plusDays(1)))
        assertEquals(listOf(1, 3, 1), out.map { it.unlocks })
    }

    @Test
    fun `a day without any event is not sent`() {
        val out = compute(use("org.example.chat", "2026-12-05T10:00", "2026-12-05T10:10"), days = listOf(day.minusDays(1), day))
        assertEquals(listOf("2026-12-05"), out.map { it.day })
    }

    @Test
    fun `categories map from the platform codes, unknown is other`() {
        assertEquals(
            listOf("game", "audio", "video", "image", "social", "news", "maps", "productivity", "accessibility", "other", "other"),
            listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, -1, 42).map(ScreenTimeDays::category),
        )
    }

    @Test
    fun `minutes are summed per category and empty categories are left out`() {
        val events = use("org.example.chat", "2026-12-05T10:00", "2026-12-05T10:40") +
            use("org.example.tube", "2026-12-05T11:00", "2026-12-05T11:20") +
            use("org.example.unknown", "2026-12-05T12:00", "2026-12-05T12:05")
        val item = compute(events).single()
        assertEquals(mapOf("video" to 20, "social" to 40, "other" to 5), item.categories)
        assertEquals(65, item.totalMinutes)
    }

    @Test
    fun `apps are listed only with the switch on, largest first, under a minute dropped`() {
        val events = use("org.example.chat", "2026-12-05T10:00", "2026-12-05T10:40") +
            use("org.example.tube", "2026-12-05T11:00", "2026-12-05T12:00") +
            listOf(ev("2026-12-05T13:00:00", RESUMED, "org.example.mail"), ev("2026-12-05T13:00:50", PAUSED, "org.example.mail"))
        val off = compute(events).single()
        assertEquals(false, off.appLevel)
        assertNull(off.apps)
        val on = compute(events, appLevel = true).single()
        assertEquals(true, on.appLevel)
        assertEquals(
            listOf(WireApp("org.example.tube", "Tube", "video", 60), WireApp("org.example.chat", "Chat", "social", 40)),
            on.apps,
        )
    }

    @Test
    fun `at most 200 apps a day`() {
        val events = (0 until 250).flatMap { i ->
            val start = at("2026-12-05T00:00") + i * 5 * 60_000L
            listOf(UsageEvent(start, RESUMED, "org.example.app$i", "Main"), UsageEvent(start + 2 * 60_000L, PAUSED, "org.example.app$i", "Main"))
        }
        assertEquals(200, compute(events, appLevel = true).single().apps!!.size)
    }

    @Test
    fun `totals are clamped`() {
        val unlocks = (0 until 6000).map { UsageEvent(at("2026-12-05T00:00") + it * 1000L, UNLOCK) }
        assertEquals(5000, compute(unlocks).single().unlocks)
    }

    @Test
    fun `the wire item without app names has no apps key`() {
        val item = compute(use("org.example.chat", "2026-12-05T10:00", "2026-12-05T10:34")).single()
        val json = WireJson.encodeToJsonElement(WireAggregate.serializer(), item).jsonObject
        assertEquals(
            setOf("metric", "day", "partial", "computedAt", "totalMinutes", "eveningMinutes", "unlocks", "categories", "appLevel"),
            json.keys,
        )
        assertEquals(
            """{"metric":"SCREEN_TIME_DAY","day":"2026-12-05","computedAt":"2026-12-10T12:00:00Z","partial":false,""" +
                """"totalMinutes":34,"eveningMinutes":0,"unlocks":0,"categories":{"social":34},"appLevel":false}""",
            json.toString(),
        )
    }

    @Test
    fun `the wire item with app names carries package, label, category and minutes`() {
        val item = compute(use("org.example.chat", "2026-12-05T10:00", "2026-12-05T10:34"), appLevel = true).single()
        val json = WireJson.encodeToJsonElement(WireAggregate.serializer(), item).jsonObject
        assertTrue(json.keys.contains("apps"))
        assertEquals(
            """[{"package":"org.example.chat","label":"Chat","category":"social","minutes":34}]""",
            json["apps"].toString(),
        )
    }

    @Test
    fun `an app the phone cannot name goes without a label, never with its package as one`() {
        val item = compute(use("org.example.unknown", "2026-12-05T10:00", "2026-12-05T10:10"), appLevel = true).single()
        assertEquals(listOf(WireApp("org.example.unknown", null, "other", 10)), item.apps)
        val json = WireJson.encodeToJsonElement(WireAggregate.serializer(), item).jsonObject
        assertEquals("""[{"package":"org.example.unknown","category":"other","minutes":10}]""", json["apps"].toString())
    }
}
