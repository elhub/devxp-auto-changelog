package no.elhub.devxp.autochangelog

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import no.elhub.devxp.autochangelog.features.git.GitCommit
import no.elhub.devxp.autochangelog.features.git.GithubClient
import no.elhub.devxp.autochangelog.features.jira.JiraClient
import no.elhub.devxp.autochangelog.features.jira.JiraIssue
import picocli.CommandLine
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Path
import java.time.Instant

class AutoChangelogCliTest : FunSpec({

    // Mock clients to avoid real HTTP calls
    val mockHttpClient = mockk<HttpClient>()
    val mockJiraClient = spyk(JiraClient(mockHttpClient))
    val mockGithubClient = spyk(GithubClient(mockHttpClient))

    coEvery { mockJiraClient.getIssueById(any()) } returns JiraIssue(
        key = "TEST-123",
        title = "Mocked JIRA Issue",
        body = "This is a mocked JIRA issue for testing purposes.",
        status = ""
    )

    coEvery { mockGithubClient.getPrDescription(any(), any(), any()) } returns "Mocked PR description for testing purposes."
    coEvery { mockGithubClient.getRepoInfo(any()) } returns Pair("owner", "repo")
    coEvery { mockGithubClient.populateJiraIssuesFromDescription(git = any(), commits = any()) } coAnswers {
        arg<List<GitCommit>>(1)
    }

    val cmd = CommandLine(AutoChangelog(mockJiraClient, mockGithubClient))
    val endTag = "v1.0.0"
    val outputChangelogFile = File("CHANGELOG [-$endTag].md")

    fun generateChangelog(workingDir: Path, vararg options: String): Int =
        cmd.execute("--working-dir", workingDir.toString(), "--to-tag", endTag, *options)

    // Cleanup after tests
    afterEach {
        if (outputChangelogFile.exists()) {
            outputChangelogFile.delete()
        }
    }

    afterSpec {
        if (outputChangelogFile.exists()) {
            outputChangelogFile.delete()
        }
    }

    context("AutoChangelog application") {
        test("should fail when run in a non-git directory") {
            val nonGitDir = createNonGitDirectory()
            val exitCode = generateChangelog(nonGitDir)
            exitCode shouldBe 1
            outputChangelogFile.exists() shouldBe false
        }

        test("should fail without writing a changelog when neither range endpoint resolves") {
            val gitRepo = createRepositoryFromCommits(
                "unresolved-range-repo",
                listOf(TestCommit("README.md", "# Test Repository", "Initial commit", tags = listOf(endTag)))
            )
            val changelogName = gitRepo.resolve("CHANGELOG")
            val changelogFile = File("$changelogName.md")

            for (options in listOf(emptyList(), listOf("--from-tag", "missing-from", "--to-tag", "missing-to"))) {
                val stderr = StringWriter()
                val command = CommandLine(AutoChangelog(mockJiraClient, mockGithubClient)).setErr(PrintWriter(stderr))

                command.execute(
                    "--working-dir",
                    gitRepo.toString(),
                    "--changelog-name",
                    changelogName.toString(),
                    *options.toTypedArray()
                ) shouldBe 1
                stderr.toString() shouldContain "Please specify at least one end of the range"
                changelogFile.exists() shouldBe false
            }
        }

        test("should have a help option on -h") {
            cmd.execute("-h") shouldBe 0
        }

        test("should generate changelog for basic git repository") {
            val commits = listOf(
                TestCommit(
                    fileName = "README.md",
                    content = "# Test Repository",
                    message = "Initial commit",
                ),
                TestCommit(
                    fileName = "Main.kt",
                    content = "fun main() { println(\"Hello, World!\") }",
                    message = "Add main function",
                    tags = listOf(endTag)
                )

            )
            val gitRepo = createRepositoryFromCommits("basic-git-repo", commits)
            val exitCode = generateChangelog(gitRepo)
            exitCode shouldBe 0
            outputChangelogFile.exists() shouldBe true
            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldContain "Initial commit"
                content shouldContain "Add main function"
            }
        }

        test("should generate changelog with mocked JIRA issues") {
            val commits = listOf(
                TestCommit(
                    fileName = "Feature.kt",
                    content = "fun feature() { println(\"Feature!\") }",
                    message = "Implement feature TEST-123",
                    tags = listOf(endTag)
                )
            )
            val gitRepo = createRepositoryFromCommits("jira-git-repo", commits)
            val exitCode = generateChangelog(gitRepo)
            exitCode shouldBe 0
            outputChangelogFile.exists() shouldBe true
            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldContain "Mocked JIRA Issue"
                content shouldContain "Implement feature TEST-123"
            }
        }

        test("should generate changelog with no JIRA issues") {
            val commits = listOf(
                TestCommit(
                    fileName = "NoJira.kt",
                    content = "fun noJira() { println(\"No JIRA!\") }",
                    message = "Implement no JIRA feature",
                    tags = listOf(endTag)
                )
            )
            val gitRepo = createRepositoryFromCommits("no-jira-git-repo", commits)
            val exitCode = generateChangelog(gitRepo)
            exitCode shouldBe 0
            outputChangelogFile.exists() shouldBe true
            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldContain "Commits without associated JIRA issues"
                content shouldContain "Implement no JIRA feature"
            }
        }

        test("should allow --from-tag and --to-tag options") {
            val fromTag = "v1.0.0"
            val toTag = "v1.1.0"
            val changelogFile = File("CHANGELOG [$fromTag-$toTag].md")
            try {
                val commits = listOf(
                    TestCommit(
                        fileName = "Versioned.kt",
                        content = "fun versioned() { println(\"Versioned!\") }",
                        message = "Add versioned feature",
                        tags = listOf("v1.0.0")
                    ),
                    TestCommit(
                        fileName = "Versioned2.kt",
                        content = "fun versioned2() { println(\"Versioned 2!\") }",
                        message = "Add another versioned feature",
                        tags = listOf("v1.1.0")
                    )
                )
                val gitRepo = createRepositoryFromCommits("versioned-git-repo", commits)

                val exitCode = cmd.execute(
                    "--working-dir",
                    gitRepo.toString(),
                    "--from-tag",
                    "v1.0.0",
                    "--to-tag",
                    "v1.1.0"
                )
                exitCode shouldBe 0
                changelogFile.exists() shouldBe true
                val content = changelogFile.readText()
                assertSoftly {
                    content shouldContain "Add another versioned feature"
                    content shouldNotContain "Add versioned feature"
                }
            } finally {
                if (changelogFile.exists()) {
                    changelogFile.delete()
                }
            }
        }

        test("should allow only --to-tag option") {
            val toTag = "v2.0.0"
            val changelogFile = File("CHANGELOG [-$toTag].md")
            try {
                val commits = listOf(
                    TestCommit(
                        fileName = "PreToTag.kt",
                        content = "fun preToTag() { println(\"Pre To Tag!\") }",
                        message = "Add pre to-tag feature",
                    ),
                    TestCommit(
                        fileName = "OtherTag.kt",
                        content = "fun preToTag() { println(\"Pre To Tag 2!\") }",
                        message = "Add first tag",
                        tags = listOf("v1.0.0")
                    ),
                    TestCommit(
                        fileName = "ToTag.kt",
                        content = "fun toTag() { println(\"To Tag!\") }",
                        message = "Add to-tag feature",
                        tags = listOf("v2.0.0")
                    )
                )
                val gitRepo = createRepositoryFromCommits("to-tag-git-repo", commits)

                val exitCode = cmd.execute(
                    "--working-dir",
                    gitRepo.toString(),
                    "--to-tag",
                    "v2.0.0"
                )
                exitCode shouldBe 0
                changelogFile.exists() shouldBe true
                val content = changelogFile.readText()
                assertSoftly {
                    content shouldContain "Add pre to-tag feature"
                    content shouldContain "Add first tag"
                    content shouldContain "Add to-tag feature"
                }
            } finally {
                if (changelogFile.exists()) {
                    changelogFile.delete()
                }
            }
        }

        test("should allow only --from-tag option") {
            val fromTag = "v1.0.0"
            val changelogFile = File("CHANGELOG [$fromTag-].md")
            try {
                val commits = listOf(
                    TestCommit(
                        fileName = "FromTag.kt",
                        content = "fun fromTag() { println(\"From Tag!\") }",
                        message = "Add from-tag feature",
                        tags = listOf("v1.0.0")
                    ),
                    TestCommit(
                        fileName = "PostFromTag.kt",
                        content = "fun postFromTag() { println(\"Post From Tag!\") }",
                        message = "Add post from-tag feature",
                    )
                )
                val gitRepo = createRepositoryFromCommits("from-tag-git-repo", commits)

                val exitCode = cmd.execute(
                    "--working-dir",
                    gitRepo.toString(),
                    "--from-tag",
                    "v1.0.0"
                )
                exitCode shouldBe 0
                changelogFile.exists() shouldBe true
                val content = changelogFile.readText()
                content shouldContain "Add post from-tag feature"
                content shouldNotContain "Add from-tag feature"
            } finally {
                if (changelogFile.exists()) {
                    changelogFile.delete()
                }
            }
        }

        test("Should create changelog with custom name when '--changelog-name' is provided") {
            val customName = "MY_CUSTOM_CHANGELOG"
            val commits = listOf(
                TestCommit(
                    fileName = "CustomName.kt",
                    content = "fun customName() { println(\"Custom Name!\") }",
                    message = "Add custom name feature",
                    tags = listOf(endTag)
                )
            )
            val gitRepo = createRepositoryFromCommits("custom-name-git-repo", commits)
            val exitCode = generateChangelog(gitRepo, "--changelog-name", customName)
            exitCode shouldBe 0
            val customChangelogFile = File("$customName.md")
            try {
                customChangelogFile.exists() shouldBe true
                val content = customChangelogFile.readText()
                content shouldContain "Add custom name feature"
            } finally {
                if (customChangelogFile.exists()) {
                    customChangelogFile.delete()
                }
            }
        }

        test("should group on commits if '--group-by-commit' flag is set ") {
            val commits = listOf(
                TestCommit(
                    fileName = "NoJira.kt",
                    content = "fun noJira() { println(\"No JIRA!\") }",
                    message = "Implement no JIRA feature",
                ),
                TestCommit(
                    fileName = "SomeJira.kt",
                    content = "fun someJira() { println(\"I'm JIRAing here!\") }",
                    message = "Implement TDX-123",
                ),
                TestCommit(
                    fileName = "README.md",
                    content = "# Just a readme",
                    message = "Add README",
                    tags = listOf(endTag)
                ),
            )
            val gitRepo = createRepositoryFromCommits("git-repo", commits)
            val exitCode = generateChangelog(gitRepo, "--group-by-commit")
            exitCode shouldBe 0
            outputChangelogFile.exists() shouldBe true
            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldContain "Implement TDX-123"
                content shouldContain "Implement no JIRA feature"
                content shouldContain "Add README"
                content.shouldContain("- [TEST-123](https://elhub.atlassian.net/browse/TEST-123): Mocked JIRA Issue")
            }
        }

        test("should strikethrough done jira issues if run with '--strikethrough-done-issues' flag") {
            coEvery { mockJiraClient.getIssueById("DONE-123") } returns JiraIssue(
                key = "DONE-123",
                title = "Done Issue",
                body = "This issue is done.",
                status = "Done"
            )
            coEvery { mockJiraClient.getIssueById("PROG-123") } returns JiraIssue(
                key = "PROG-123",
                title = "In Progress Issue",
                body = "This issue is in progress.",
                status = "In Progress"
            )

            val commits = listOf(
                TestCommit(
                    fileName = "Done.kt",
                    content = "fun done() { println(\"Done Issue!\") }",
                    message = "Implement DONE-123",
                ),
                TestCommit(
                    fileName = "InProgress.kt",
                    content = "fun inProgress() { println(\"In Progress Issue!\") }",
                    message = "Implement part of PROG-123",
                    tags = listOf(endTag)
                )
            )
            val gitRepo = createRepositoryFromCommits("status-git-repo", commits)
            val exitCode = generateChangelog(gitRepo, "--strikethrough-done-issues")
            exitCode shouldBe 0
            outputChangelogFile.exists() shouldBe true
            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldContain "## ~~[DONE-123](https://elhub.atlassian.net/browse/DONE-123)~~: Done Issue"
                content shouldContain "## [PROG-123](https://elhub.atlassian.net/browse/PROG-123): In Progress Issue"
            }
        }

        test("should include PR description jira issues when '--include-pr-description-issues' flag is set") {
            coEvery { mockGithubClient.populateJiraIssuesFromDescription(git = any(), commits = any()) } coAnswers {
                val a = arg<List<GitCommit>>(1)
                a.forEach {
                    it.jiraIssues += listOf("TEST-456")
                }
            }

            coEvery { mockJiraClient.getIssueById("TEST-456") } returns JiraIssue(
                key = "TEST-456",
                title = "Implement extra stuff",
                body = "This JIRA issue is linked from the PR description.",
                status = "In Progress"
            )

            val commits = listOf(
                TestCommit(
                    fileName = "someFile.kt",
                    content = "fun someFun() { println(\"Something!\") }",
                    message = "Implement TDX-123",
                    tags = listOf(endTag)
                )
            )
            val gitRepo = createRepositoryFromCommits("pr-description-git-repo", commits)
            val exitCode = generateChangelog(gitRepo, "--include-pr-description-issues")
            exitCode shouldBe 0
            outputChangelogFile.exists() shouldBe true
            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldContain "[TEST-123](https://elhub.atlassian.net/browse/TEST-123): Mocked JIRA Issue"
                content shouldContain "Implement TDX-123"
                content shouldContain "[TEST-456](https://elhub.atlassian.net/browse/TEST-456): Implement extra stuff"
            }
        }

        test("Should find commits between hashes if --hashes-as-tags flag is set") {
            val commits = listOf(
                // We cannot set hashes in our implementation, but they are deterministic based on content and timestamp
                // c55e774
                TestCommit(
                    fileName = "First.kt",
                    content = "fun first() { println(\"First!\") }",
                    message = "First commit",
                    timestamp = Instant.ofEpochSecond(1000),
                ),
                // 5386e19
                TestCommit(
                    fileName = "Second.kt",
                    content = "fun second() { println(\"Second!\") }",
                    message = "Second commit",
                    timestamp = Instant.ofEpochSecond(1001),
                ),
                // 3270cc4
                TestCommit(
                    fileName = "Third.kt",
                    content = "fun third() { println(\"Third!\") }",
                    message = "Third commit",
                    timestamp = Instant.ofEpochSecond(1002),
                ),
                TestCommit(
                    fileName = "Fourth.kt",
                    content = "fun fourth() { println(\"Fourth!\") }",
                    message = "Fourth commit",
                    timestamp = Instant.ofEpochSecond(1003),
                ),
            )
            val gitRepo = createRepositoryFromCommits("hashes-as-tags-repo", commits)
            val exitCode = cmd.execute(
                "--working-dir",
                gitRepo.toString(),
                "--from-tag",
                "c55e774",
                "--to-tag",
                "3270cc4",
                "--hashes-as-tags"
            )
            exitCode shouldBe 0

            val outputChangelogFile = File("CHANGELOG [c55e774-3270cc4].md")
            outputChangelogFile.exists() shouldBe true

            val content = outputChangelogFile.readText()
            assertSoftly {
                content shouldNotContain "First commit"
                content shouldContain "Second commit"
                content shouldContain "Third commit"
                content shouldNotContain "Fourth commit"
            }
        }
    }
})
