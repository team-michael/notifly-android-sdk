package tech.notifly.inapp.models

import org.json.JSONException
import org.json.JSONObject
import tech.notifly.inapp.toSegmentRecord
import tech.notifly.inapp.toSegmentValue
import tech.notifly.kmp.segment.compileEventPredicates
import tech.notifly.kmp.segment.compilePopupSegment
import tech.notifly.kmp.segment.model.EventPredicateInput
import tech.notifly.kmp.segment.model.PreparedEventPredicates
import tech.notifly.kmp.segment.model.PreparedSegment

data class Campaign(
    val id: String,
    val channel: String,
    val updatedAt: String,
    val testing: Boolean,
    val whitelist: List<String>?,
    val start: Long,
    val end: Long?,
    val message: Message,
    val segment: PreparedSegment,
    val triggeringPredicates: PreparedEventPredicates,
    val delay: Int?,
    val reEligibleCondition: ReEligibleCondition? = null,
    val cancellationPredicates: PreparedEventPredicates? = null,
    internal val segmentEventNames: Set<String> = emptySet(),
) : Comparable<Campaign> {
    override fun compareTo(other: Campaign): Int {
        // Compare based on age
        val thisDelay = delay ?: 0
        val otherDelay = other.delay ?: 0

        return when {
            thisDelay < otherDelay -> -1
            thisDelay > otherDelay -> 1
            else -> if (this.updatedAt > other.updatedAt) -1 else 1
        }
    }

    companion object {
        /**
         * Parses [JSONObject] and loads data to [Campaign] data class.
         * @return [Campaign] object
         * @throws [JSONException] if parsing fails
         */
        @Throws(JSONException::class)
        fun fromJSONObject(from: JSONObject): Campaign {
            val testing = if (from.has("testing")) from.getBoolean("testing") else false
            val whitelist =
                if (testing) {
                    if (from.has("whitelist")) {
                        val whitelistJSONArray = from.getJSONArray("whitelist")
                        val whitelist = mutableListOf<String>()
                        for (i in 0 until whitelistJSONArray.length()) {
                            whitelist.add(whitelistJSONArray.getString(i))
                        }
                        whitelist
                    } else {
                        throw JSONException(
                            "If campaign is configured as testing campaign, whitelist field should be specified.",
                        )
                    }
                } else {
                    null
                }

            val id = from.getString("id") // Campaign ID
            val channel =
                from.getString("channel") // Channel (this should always be in-app-message)
            if (channel != "in-app-message") {
                throw JSONException("Campaign is not an in-app-message campaign.")
            }
            val updatedAt = from.getString("updated_at")
            if (from.getString("segment_type") != "condition") {
                throw JSONException("Campaign segment type is not condition.")
            }
            val start = from.getJSONArray("starts").getLong(0)
            val end =
                when (val value = from.get("end")) {
                    JSONObject.NULL -> null
                    is Int -> value.toLong()
                    is Long -> value
                    else -> throw JSONException("Campaign end must be an integer epoch second or null.")
                }

            val messageObject = from.getJSONObject("message")
            val url = messageObject.getString("html_url")
            val modalPropertiesObject = messageObject.getJSONObject("modal_properties")
            val templateName =
                if (modalPropertiesObject.has(
                        "template_name",
                    )
                ) {
                    modalPropertiesObject.getString("template_name")
                } else {
                    null
                }
            val message =
                Message(
                    url,
                    modalPropertiesObject.toString(),
                    templateName,
                    messageObject.opt("template_rendering_mode") as? String,
                )

            val segmentInfo = from.optJSONObject("segment_info")?.toSegmentRecord()
            val triggeringPredicates =
                compileEventPredicates(
                    EventPredicateInput(
                        nameConditions = from.opt("triggering_conditions").toSegmentValue(),
                        parameterFilters = from.opt("triggering_event_filters").toSegmentValue(),
                    ),
                )
            val delay = if (from.has("delay")) from.getInt("delay") else 0

            val reEligibleCondition =
                if (from.has("re_eligible_condition")) {
                    val value = from.get("re_eligible_condition")
                    if (value == JSONObject.NULL) {
                        null
                    } else {
                        ReEligibleCondition.fromJSONObject(
                            value as JSONObject,
                        )
                    }
                } else {
                    null
                }

            val cancellationNames = from.opt("cancellation_conditions").toSegmentValue()
            val cancellationPredicates =
                cancellationNames?.let {
                    compileEventPredicates(
                        EventPredicateInput(
                            nameConditions = it,
                            parameterFilters = from.opt("cancellation_event_filters").toSegmentValue(),
                        ),
                    )
                }

            return Campaign(
                id = id,
                channel = channel,
                updatedAt = updatedAt,
                testing = testing,
                whitelist = whitelist,
                start = start,
                end = end,
                message = message,
                segment = compilePopupSegment(segmentInfo),
                triggeringPredicates = triggeringPredicates,
                delay = delay,
                reEligibleCondition = reEligibleCondition,
                cancellationPredicates = cancellationPredicates,
                segmentEventNames = findSegmentEventNames(segmentInfo),
            )
        }

        private fun findSegmentEventNames(segmentInfo: Map<String, Any?>?): Set<String> =
            buildSet {
                val groups = segmentInfo?.get("groups") as? List<*> ?: return@buildSet
                for (group in groups) {
                    val conditions = (group as? Map<*, *>)?.get("conditions") as? List<*> ?: continue
                    for (condition in conditions) {
                        val fields = condition as? Map<*, *> ?: continue
                        if (fields["unit"] != "event") continue
                        val eventName = fields["event"] as? String ?: continue
                        add(eventName)
                    }
                }
            }
    }
}

data class Message
    @JvmOverloads
    constructor(
        val url: String,
        // JSON-stringified string. InAppMessageActivity will handle this
        val modalProperties: String,
        val templateName: String?,
        val templateRenderingMode: String? = null,
    )

data class ReEligibleCondition(
    val unit: ReEligibleConditionUnitType,
    val duration: Int,
) {
    companion object {
        @Throws(JSONException::class)
        fun fromJSONObject(input: JSONObject): ReEligibleCondition {
            val unit =
                when (input.getString("unit")) {
                    "h" -> ReEligibleConditionUnitType.HOUR
                    "d" -> ReEligibleConditionUnitType.DAY
                    "w" -> ReEligibleConditionUnitType.WEEK
                    "m" -> ReEligibleConditionUnitType.MONTH
                    "infinite" -> ReEligibleConditionUnitType.INFINITE
                    else -> throw JSONException("Invalid unit type")
                }

            return ReEligibleCondition(unit, input.getInt("value"))
        }
    }
}

enum class ReEligibleConditionUnitType {
    HOUR,
    DAY,
    WEEK,
    MONTH,
    INFINITE,
}
