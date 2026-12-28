package no.elhub.devxp.autochangelog

import kotlinx.coroutines.runBlocking
import no.elhub.devxp.autochangelog.features.git.GitCommit
import no.elhub.devxp.autochangelog.features.git.GitTag
import no.elhub.devxp.autochangelog.features.git.GithubClient
import no.elhub.devxp.autochangelog.features.git.extractCurrentAndPreviousTag
import no.elhub.devxp.autochangelog.features.git.extractJiraIssuesIdsFromCommits
import no.elhub.devxp.autochangelog.features.git.getRelevantCommits
import no.elhub.devxp.autochangelog.features.git.getRelevantCommitsBetweenCommits
import no.elhub.devxp.autochangelog.features.git.getTagsFromRepo
import no.elhub.devxp.autochangelog.features.git.initRepository
import no.elhub.devxp.autochangelog.features.jira.JiraClient
import no.elhub.devxp.autochangelog.features.jira.JiraIssue
import no.elhub.devxp.autochangelog.features.writer.formatCommitJson
import no.elhub.devxp.autochangelog.features.writer.formatCommitMarkdown
import no.elhub.devxp.autochangelog.features.writer.formatJson
import no.elhub.devxp.autochangelog.features.writer.formatMarkdown
import no.elhub.devxp.autochangelog.features.writer.writeJsonToFile
import no.elhub.devxp.autochangelog.features.writer.writeMarkdownToFile
import picocli.CommandLine
import picocli.CommandLine.Command
import kotlin.system.exitProcess

@Command(
    name = "auto-changelog",
    mixinStandardHelpOptions = true,
    description = ["Generates changelogs based on JIRA issues for a given repository."]
)
class AutoChangelog(private val jiraClient: JiraClient, private val githubClient: GithubClient) : Runnable {
    @CommandLine.Option(
        names = ["--working-dir", "-w"],
        required = false,
        description = ["The directory in which to run the changelog (mainly for testing)"]
    )
    var workingDir: String = "."

    @CommandLine.Option(
        names = ["--changelog-name"],
        required = false,
        description = ["Overrides the name of the generated changelog. Relevant file extension is still added."]
    )
    var customChangelogName: String? = null

    @CommandLine.Option(
        names = ["--for-tag", "--for"],
        required = false,
        description = ["Generate a changelog for a specific tag, comparing it to the previous tag"]
    )
    var forTagName: String? = null

    @CommandLine.Option(
        names = ["--tag-regex"],
        required = false,
        description = ["Regex to compare tags when looking for the previous tag. Only used if --for-tag is set."]
    )
    var tagRegex: String? = null

    @CommandLine.Option(
        names = ["--from-tag", "--from"],
        required = false,
        description = ["The tag to start the changelog from (exclusive)"]
    )
    var fromTagName: String? = null

    @CommandLine.Option(
        names = ["--to-tag", "--to"],
        required = false,
        description = ["The tag to end the changelog at (inclusive)"]
    )
    var toTagName: String? = null

    @CommandLine.Option(
        names = ["-j", "--json"],
        required = false,
        description = ["Whether to output changelog in JSON format instead of Markdown"]
    )
    var json: Boolean = false

    @CommandLine.Option(
        names = ["--group-by-commit"],
        required = false,
        description = ["Whether to group the changelog entries by commit instead of JIRA issue"]
    )
    var commitGrouping: Boolean = false

    @CommandLine.Option(
        names = ["--strikethrough-done-issues"],
        required = false,
        description = ["Whether to strikethough JIRA issues with status 'Done' in the generated changelog (only applies to Markdown output)"]
    )
    var strikethrough: Boolean = false

    @CommandLine.Option(
        names = ["--include-pr-description-issues"],
        required = false,
        description = [
            "Whether to include JIRA issues found in PR descriptions in addition to those found in commit messages.",
            "This may result in more complete changelogs, but also significantly increases the time it takes to generate the changelog,",
            "especially for repositories with many commits and PRs",
            "Use with --for-tag to limit the number of commits/PRs that need to be processed."
        ]
    )
    var includeDescriptionJira: Boolean = false

    @CommandLine.Option(
        names = ["-v", "--verbose"],
        required = false,
        description = ["Whether to enable verbose logging for debugging purposes"]
    )
    var verbose: Boolean = false

    @CommandLine.Option(
        names = ["--hashes-as-tags"],
        required = false,
        description = ["Whether to use hashes instead of tags when determining the commit range"]
    )
    var hashesAsTags: Boolean = false

    override fun run() {
        val gitRepository = initRepository(workingDir)

        Logger.setLevel(verbose)

        val tags = getTagsFromRepo(gitRepository)

        var relevantCommits: List<GitCommit>
        var maybeFromTag: GitTag?
        var maybeToTag: GitTag?

        if (hashesAsTags) {
            Logger.debug("Using hashes as tags to determine commit range")
            maybeFromTag = GitTag(fromTagName ?: "", fromTagName ?: "")
            maybeToTag = GitTag(toTagName ?: "", toTagName ?: "")
            relevantCommits = getRelevantCommitsBetweenCommits(gitRepository, fromTagName, toTagName)
        } else {
            Logger.debug("Using actual Git tags to determine commit range")
            val (from, to) =
                if (forTagName != null) {
                    extractCurrentAndPreviousTag(tags, forTagName, tagRegex)
                } else {
                    tags.firstOrNull { it.name == fromTagName } to tags.firstOrNull { it.name == toTagName }
                }

            require(from != null || to != null) {
                "fromTag and toTag are both empty. Please specify at least one end of the range"
            }
            maybeFromTag = from
            maybeToTag = to
            Logger.debug("Calculated tags: from: $from, to: $to")
            relevantCommits = getRelevantCommits(gitRepository, maybeFromTag, maybeToTag, tags)
        }
        Logger.info("Generating changelog from '${maybeFromTag?.name ?: "START"}' to '${maybeToTag?.name ?: "END"}'")
        Logger.info("Found ${relevantCommits.size} relevant commits.")

        if (includeDescriptionJira) {
            if (relevantCommits.size > 200) {
                Logger.warn(
                    """
                    WARNING: You have enabled the option to include JIRA issues from PR descriptions, but there are ${relevantCommits.size}
                    commits in the specified range. This might be slow, and you may end up hitting GitHub API rate limits.
                    Consider using --from-tag and --to-tag to limit the number of commits processed.
                    """.trimIndent()
                )
            }
            Logger.info("Populating JIRA issue details for the relevant commits based on commit messages and PR descriptions...")
            runBlocking {
                githubClient.populateJiraIssuesFromDescription(gitRepository, relevantCommits)
            }
        }

        // Create a mapping of JIRA issue IDs to commits
        val jiraIssueIds = extractJiraIssuesIdsFromCommits(relevantCommits)
        Logger.debug("Finished extracting JIRA issue IDs from commits")
        Logger.debug("Found ${jiraIssueIds.size - 1} unique JIRA issue IDs across all commits.")
        Logger.debug(jiraIssueIds.map { "${it.key}: ${it.value.joinToString(", ") { it.title } }." }.joinToString("\n"))

        // Populate the map with actual JIRA issue details
        val jiraMap: Map<JiraIssue, List<GitCommit>>
        runBlocking {
            jiraMap = jiraClient.getIssueDetails(jiraIssueIds)
        }
        Logger.debug("Finished fetching JIRA issue details for all issues.")
        Logger.debug("Final mapping of JIRA issues to commits:")
        Logger.debug(jiraMap.map { "${it.key.key}: ${it.value.joinToString(", ") { it.title } }." }.joinToString("\n"))

        val changelogName = customChangelogName ?: run {
            val tagsSuffix = if (maybeFromTag != null || maybeToTag != null) {
                " [${maybeFromTag?.name ?: ""}-${maybeToTag?.name ?: ""}]"
            } else {
                ""
            }
            "CHANGELOG$tagsSuffix"
        }

        if (commitGrouping) {
            // Reverse the mapping to be GitCommit -> List<JiraIssue>
            Logger.debug("Grouping changelog entries by commit instead of JIRA issue")
            val commitMap = jiraMap
                .flatMap { (key, values) -> values.map { it to key } }
                .groupBy({ it.first }, { it.second })
                .toSortedMap((compareByDescending { it.commitTime }))

            if (json) {
                Logger.debug("Formatting changelog in JSON format")
                val jsonContent = formatCommitJson(commitMap)
                writeJsonToFile(jsonContent, "$changelogName.json")
            } else {
                Logger.debug("Formatting changelog in Markdown format")
                val markdownContent = formatCommitMarkdown(commitMap, strikethrough)
                writeMarkdownToFile(markdownContent, "$changelogName.md")
            }
        } else {
            Logger.debug("Grouping changelog entries by JIRA issue (default)")
            if (json) {
                Logger.debug("Formatting changelog in JSON format")
                val jsonContent = formatJson(jiraMap)
                writeJsonToFile(jsonContent, "$changelogName.json")
            } else {
                Logger.debug("Formatting changelog in Markdown format")
                val markdownContent = formatMarkdown(jiraMap, strikethrough)
                writeMarkdownToFile(markdownContent, "$changelogName.md")
            }
        }

        Logger.info("Changelog generated successfully!")
    }
}

fun main(args: Array<String>) {
    val exitCode = CommandLine(AutoChangelog(JiraClient(), GithubClient())).execute(*args)
    exitProcess(exitCode)
}
