package app.pulse4.sharing

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.Provider
import java.time.LocalDate
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Vlastní data jednoho dne tak, jak je zná telefon vlastníka. Nikdy se neposílají přímo. */
data class OwnerDay(
    val date: LocalDate,
    val values: Map<Field, JsonElement>,
    val measuredAtUtcMs: Long? = null,
    val fieldTimestamps: Map<Field, Long> = emptyMap(),
)

/** Skutečně odeslaná omezená podoba dat. Je sestavena nově, ne zkopírována a „zakryta“. */
@Serializable
data class SharedProjection(
    val schema: Int = SCHEMA,
    val ownerId: String,
    val grantId: String,
    val date: String,
    @Serializable(with = KnownFieldsSerializer::class)
    val fields: Map<Field, JsonElement>,
    val measuredAtUtcMs: Long? = null,
    val producedAtMs: Long,
) {
    companion object { const val SCHEMA = 1 }
}

/**
 * Pole projekce na drátě: objekt `{"<název pole>": hodnota}`. Zápis je stejný jako u výchozího serializátoru mapy
 * s klíčem [Field], takže starší verze aplikace zprávu čtou beze změny. Při čtení se název, který tato verze
 * nezná (pole přidané v novější verzi odesílatele), přeskočí; dřív kvůli němu selhalo dekódování celého dne
 * a příjemci zmizely i hodnoty, kterým rozumí.
 */
object KnownFieldsSerializer : KSerializer<Map<Field, JsonElement>> {
    private val wire = MapSerializer(String.serializer(), JsonElement.serializer())
    private val byName: Map<String, Field> = Field.entries.associateBy { it.name }

    override val descriptor: SerialDescriptor = wire.descriptor

    override fun serialize(encoder: Encoder, value: Map<Field, JsonElement>) {
        val named = LinkedHashMap<String, JsonElement>(value.size)
        for ((field, element) in value) named[field.name] = element
        wire.serialize(encoder, named)
    }

    override fun deserialize(decoder: Decoder): Map<Field, JsonElement> {
        val known = LinkedHashMap<Field, JsonElement>()
        for ((name, element) in wire.deserialize(decoder)) {
            byName[name]?.let { known[it] = element }
        }
        return known
    }
}

object Projector {
    val json = Json { encodeDefaults = true; explicitNulls = false }

    /**
     * Filtrace proběhne před šifrováním a odesláním. Do výsledku se dostanou jen pole, která
     * jsou zároveň v grantu (pozitivní seznam) a v datech. Bez shody vrací `null` – neodesílá se nic.
     */
    fun project(grant: ShareGrant, day: OwnerDay, nowMs: Long): SharedProjection? {
        if (!grant.active || !grant.scope.covers(day.date)) return null
        val allowed = buildMap {
            for (f in grant.fields) day.values[f]?.let { put(f, it) }
        }
        if (allowed.isEmpty()) return null
        // Přesný čas měření prozrazuje denní režim; k denním hodnotám se nepřidává. Odchází jen s řadou během dne,
        // kterou vlastník výslovně sdílí a která časy stejně obsahuje.
        val permittedMeasuredAt = if (allowed.keys.none { it in FieldCatalogue.series }) {
            null
        } else if (day.fieldTimestamps.isNotEmpty()) {
            allowed.keys.mapNotNull { day.fieldTimestamps[it] }.maxOrNull()
        } else {
            day.measuredAtUtcMs
        }
        return SharedProjection(
            ownerId = grant.ownerId,
            grantId = grant.id,
            date = day.date.toString(),
            fields = allowed,
            measuredAtUtcMs = permittedMeasuredAt,
            producedAtMs = nowMs,
        )
    }

    fun project(
        grant: ShareGrant,
        date: LocalDate,
        observations: List<MetricObservation>,
        nowMs: Long,
        weightPreference: List<Provider> = listOf(Provider.WITHINGS_API, Provider.HEALTH_CONNECT, Provider.MANUAL, Provider.GARMIN_PERSONAL),
    ): SharedProjection? {
        if (!grant.active || !grant.scope.covers(date)) return null
        return project(grant, OwnerDayAssembler.assembleForGrant(date, observations, grant, weightPreference), nowMs)
    }

    /** Přesně tyto bajty uvidí uživatel v náhledu a přesně tyto odejdou do fronty. */
    fun encode(p: SharedProjection): ByteArray = json.encodeToString(p).toByteArray(Charsets.UTF_8)
}
