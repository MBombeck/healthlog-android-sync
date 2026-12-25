package dev.healthlog.sync

import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.ui.privacyPoints
import dev.healthlog.sync.ui.typeName
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** docs/privacy.md names everything the app may read and everything it can send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class PrivacyCoverageTest {
    private val context = RuntimeEnvironment.getApplication()
    private val text = File("../docs/privacy.md").readText()
    private val policy = text.replace(Regex("\\s+"), " ")

    private fun missing(phrases: Collection<String>) = phrases.filterNot { policy.contains(it, ignoreCase = true) }

    @Test
    fun `every data type the app may read is named`() {
        // The items of the list alone: half of the names turn up in the sentences too, in what a workout brings.
        val items = text.lines().filter { it.startsWith("- **") }.flatMap { it.substringAfter(":** ").split(Regex("[,.:()]| and ")) }
            .map { it.trim().removePrefix("and ").substringBefore(" with ") }.toSet()
        val names = RecordKinds.all.map { context.getString(typeName(it.name)!!) }
        assertEquals(emptyList<String>(), names - items)
    }

    @Test
    fun `the text in the app says in short what the policy says`() {
        val short = privacyPoints.joinToString(" ") { (title, text) -> context.getString(title) + ". " + context.getString(text) }
        val said = listOf(
            "allow in Health Connect", "cycle and sexual activity", "titles and notes", "names of meals", "app and device", "GPS track",
            "about once an hour", "when it is closed", "whole history", "maker and model", "random ID", "HTTPS",
            "not a medical device", "healthcare professional", "privacy@healthlog.dev",
        ) + if (UsageAccess.OFFERED) listOf("minutes per day and after 21:00", "unlocks", "app categories", "app names") else emptyList()
        assertEquals(emptyList<String>(), said.filterNot { short.contains(it, ignoreCase = true) })
    }

    /** What each field of a request says in the policy. A field that is not here fails the test below. */
    private val said = mapOf(
        "PairRequest.installId" to "random ID",
        "PairRequest.deviceModel" to "maker and model of the phone",
        "PairRequest.appVersion" to "version of the app",
        "BatchRequest.deletes" to "deleted",
        "WireRecord.package" to "the app that wrote it",
        "WireRecord.deviceType" to "kind of device",
        "WireDevice.manufacturer" to "maker and model",
        "WireDevice.model" to "maker and model",
        "WireRecord.lastModified" to "last changed",
        "WireRecord.recordingMethod" to "how it was recorded",
        "WireRecord.time" to "its time",
        "WireRecord.zoneOffsetSeconds" to "time zone",
        "WireRecord.start" to "its time",
        "WireRecord.end" to "its time",
        "WireRecord.startZoneOffsetSeconds" to "time zone",
        "WireRecord.endZoneOffsetSeconds" to "time zone",
        "WireRecord.fields" to "its value",
        "WireSample.time" to "heart-rate curve",
        "WireSample.bpm" to "heart-rate curve",
        "WireStage.start" to "sleep with its stages",
        "WireStage.end" to "sleep with its stages",
        "WireStage.stage" to "sleep with its stages",
        "WireRecord.exerciseType" to "the sport",
        "WireRecord.flow" to "how heavy it is",
        "WireRecord.name" to "name of a meal",
        "WireRecord.mealType" to "kind of meal",
        "WireRecord.temperature" to "Basal body temperature",
        "WireRecord.result" to "Ovulation tests with their result",
        "WireRecord.appearance" to "Cervical mucus",
        "WireRecord.protectionUsed" to "protection was used",
        "WireRecord.height" to "Height",
        "WireDelta.time" to "Skin temperature",
        "WireDelta.delta" to "Skin temperature",
        "WireRecord.title" to "title and note",
        "WireRecord.notes" to "title and note",
        "WireWorkoutTotals.energyKcal" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.distanceM" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.steps" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.elevationM" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.heartRateMin" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.heartRateAvg" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.heartRateMax" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireWorkoutTotals.pauseSec" to "energy, distance, steps, elevation gained, heart rate and pauses",
        "WireRoutePoint.time" to "GPS track",
        "WireRoutePoint.lat" to "latitude, longitude and altitude",
        "WireRoutePoint.lon" to "latitude, longitude and altitude",
        "WireRoutePoint.alt" to "latitude, longitude and altitude",
        "WireAggregate.day" to "totals per day",
        "WireAggregate.value" to "totals per day",
        "WireAggregate.replaces" to "the one the phone last sent for the same day",
        "WireRecord.replaces" to "the mark the server gave it",
        "WireAggregate.hour" to "averages per hour",
        "WireAggregate.zoneOffsetSeconds" to "time zone",
        "WireAggregate.avg" to "averages per hour",
        "WireAggregate.min" to "averages per hour",
        "WireAggregate.max" to "averages per hour",
        "WireAggregate.totalMinutes" to "minutes in front",
        "WireAggregate.eveningMinutes" to "minutes after 21:00",
        "WireAggregate.unlocks" to "number of unlocks",
        "WireAggregate.categories" to "minutes per app category",
        "WireApp.package" to "name and package name of each app",
        "WireApp.label" to "name and package name of each app",
        "WireApp.category" to "minutes per app category",
        "WireApp.minutes" to "minutes per app",
    )

    /** Fields that say nothing about a person: the one-time code, what kind an item is, and its bookkeeping. */
    private val technical = setOf(
        "PairRequest.code", "BatchRequest.phase", "WireRecord.id", "WireRecord.type",
        "WireAggregate.metric", "WireAggregate.computedAt", "WireAggregate.partial", "WireAggregate.appLevel",
    )

    /** Every field with a value of its own, below the classes that only group them. */
    @OptIn(ExperimentalSerializationApi::class)
    private fun fields(d: SerialDescriptor, into: MutableSet<String> = mutableSetOf()): Set<String> {
        val owner = d.serialName.removeSuffix("?").substringAfterLast('.')
        for (i in 0 until d.elementsCount) {
            var value = d.getElementDescriptor(i)
            while (value.kind == StructureKind.LIST) value = value.getElementDescriptor(0)
            if (value.kind == StructureKind.CLASS && value.serialName.startsWith("dev.healthlog.")) fields(value, into)
            else into += "$owner.${d.getElementName(i)}"
        }
        return into
    }

    @Test
    fun `every field of a request is named or says nothing about a person`() {
        val sent = fields(PairRequest.serializer().descriptor) + fields(BatchRequest.serializer().descriptor)
        assertEquals((said.keys + technical).sorted(), sent.sorted())
        assertEquals(emptyList<String>(), missing(said.values.toSet()))
    }

    @Test
    fun `the special reads, the retention and a contact are named`() {
        assertEquals(
            emptyList<String>(),
            missing(listOf("in the background", "whole history", "until you disconnect", "privacy@healthlog.dev", "not a medical device")),
        )
    }
}
