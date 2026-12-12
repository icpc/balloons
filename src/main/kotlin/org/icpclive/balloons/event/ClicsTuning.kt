package org.icpclive.balloons.event

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.apache.commons.csv.CSVFormat
import org.icpclive.cds.ContestUpdate
import org.icpclive.cds.adapters.applyTuningRules
import org.icpclive.cds.adapters.autoCreateMissingGroupsAndOrgs
import org.icpclive.cds.api.AccountInfo
import org.icpclive.cds.api.PersonInfo
import org.icpclive.cds.cli.CdsCommandLineOptions
import org.icpclive.cds.tunning.AddAccounts
import org.icpclive.cds.tunning.AddPersons
import org.icpclive.cds.tunning.TuningRule
import org.icpclive.cds.util.fileContentFlow
import org.icpclive.cds.util.fileJsonContentFlow
import org.icpclive.cds.util.getLogger
import java.nio.file.Path

private val logger by getLogger()
private val legacyOutput = Json { prettyPrint = true }

// CdsCommandLineOptions binds its tuning flow directly to its own data source. Keep the
// same order and live file updates for the single HTTP feed read by Balloons.
internal fun Flow<ContestUpdate>.withClicsTuning(options: CdsCommandLineOptions): Flow<ContestUpdate> {
    val rules =
        with(options) {
            combine(
                customFieldsCsvPath.fields("team_id", TuningRule::fromTeamFields),
                orgCustomFieldsCsvPath.fields("org_id", TuningRule::fromOrganizationFields),
                fileJsonContentFlow<List<PersonInfo>>(personsJsonPath, noData = emptyList()).map { listOf(AddPersons(it)) },
                fileJsonContentFlow<List<AccountInfo>>(accountsJsonPath, noData = emptyList()).map { listOf(AddAccounts(it)) },
                advancedJsonPath.tuningRules(),
            ) { teams, orgs, persons, accounts, advanced -> teams + orgs + persons + accounts + advanced }
        }
    return autoCreateMissingGroupsAndOrgs().applyTuningRules(rules).flowOn(Dispatchers.IO)
}

private fun Path.fields(
    id: String,
    rule: (Map<String, Map<String, String>>) -> TuningRule,
): Flow<List<TuningRule>> =
    fileContentFlow(this, noData = emptyList()) { input ->
        CSVFormat.EXCEL.builder().setHeader().setSkipHeaderRecord(true).get().parse(input.reader()).use { csv ->
            if (csv.headerNames.firstOrNull() != id) {
                logger.warning { "Ignoring $fileName with missing $id header" }
                emptyList()
            } else {
                listOf(rule(csv.associate { it[0] to (it.toMap() - id) }))
            }
        }
    }

// Preserve the CLI's migration file for installations with the legacy advanced.json format.
private fun Path.tuningRules(): Flow<List<TuningRule>> =
    fileContentFlow(this, noData = emptyList()) { input ->
        try {
            TuningRule.listFromInputStream(input)
        } catch (error: SerializationException) {
            val rules = toFile().inputStream().use { TuningRule.tryListFromLegacyFormatFromInputStream(it) } ?: throw error
            val upgraded = resolveSibling("$fileName.upgraded")
            upgraded.toFile().writeText(legacyOutput.encodeToString(rules))
            throw SerializationException("Legacy $fileName detected. Converted rules are in ${upgraded.fileName}")
        }
    }
