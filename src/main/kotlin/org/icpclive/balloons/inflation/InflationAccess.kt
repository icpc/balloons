package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import org.icpclive.balloons.db.tables.records.VolunteerRecord
import java.nio.file.Path
import kotlin.io.path.notExists
import kotlin.io.path.readText

@Serializable
data class InflationAccess(
    val operatorLogin: String? = null,
    val operatorLogins: List<String>? = null,
) {
    @Transient
    private val allowedLogins = (operatorLogins ?: listOfNotNull(operatorLogin)).filterTo(mutableSetOf()) { it.isNotBlank() }

    val enabled: Boolean get() = allowedLogins.isNotEmpty()

    fun allows(user: VolunteerRecord): Boolean = user.canAccess == true && user.login in allowedLogins

    companion object {
        fun load(directory: Path): InflationAccess {
            val file = directory.resolve("inflation.json")
            return if (file.notExists()) InflationAccess() else Json.decodeFromString(file.readText())
        }
    }
}
