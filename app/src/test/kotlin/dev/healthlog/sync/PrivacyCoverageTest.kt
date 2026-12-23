package dev.healthlog.sync

import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.health.RecordKinds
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
    private val policy = File("../docs/privacy.md").let { if (it.exists()) it.readText() else "" }.replace(Regex("\\s+"), " ")

    private fun missing(phrases: Collection<String>) = phrases.filterNot { policy.contains(it, ignoreCase = true) }

    @Test
    fun `every data type the app may read is named`() {
        val names = RecordKinds.all.map { context.getString(typeName(it.name)!!) }
        assertEquals(emptyList<String>(), missing(names))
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
        "WireRecord.result" to "result of an ovulation test",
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
