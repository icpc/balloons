package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.icpclive.balloons.db.tables.records.VolunteerRecord
import java.nio.file.Path
import kotlin.io.path.notExists
import kotlin.io.path.readText

@Serializable
data class InflationAccess(
    val operatorLogin: String? = null,
) {
    fun allows(user: VolunteerRecord): Boolean = !operatorLogin.isNullOrBlank() && user.login == operatorLogin && user.canAccess == true

    companion object {
        fun load(directory: Path): InflationAccess {
            val file = directory.resolve("inflation.json")
            return if (file.notExists()) InflationAccess() else Json.decodeFromString(file.readText())
        }
    }
}
