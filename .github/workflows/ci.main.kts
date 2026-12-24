#!/usr/bin/env kotlin
@file:Repository("https://repo.maven.apache.org/maven2/")
@file:DependsOn("io.github.typesafegithub:github-workflows-kt:4.0.0")

@file:Repository("https://bindings.krzeminski.it")
@file:DependsOn("actions:checkout:v7.0.1")
@file:DependsOn("actions:setup-java:v6.3.0")
@file:DependsOn("gradle:actions__setup-gradle:v6.5.0")
@file:DependsOn("actions:upload-artifact:v7")

import io.github.typesafegithub.workflows.actions.actions.Checkout
import io.github.typesafegithub.workflows.actions.actions.SetupJava
import io.github.typesafegithub.workflows.actions.actions.UploadArtifact
import io.github.typesafegithub.workflows.actions.gradle.ActionsSetupGradle
import io.github.typesafegithub.workflows.domain.Concurrency
import io.github.typesafegithub.workflows.domain.Job
import io.github.typesafegithub.workflows.domain.Mode
import io.github.typesafegithub.workflows.domain.Permission
import io.github.typesafegithub.workflows.domain.RunnerType
import io.github.typesafegithub.workflows.domain.RunnerType.UbuntuLatest
import io.github.typesafegithub.workflows.domain.RunnerType.WindowsLatest
import io.github.typesafegithub.workflows.domain.triggers.PullRequest
import io.github.typesafegithub.workflows.domain.triggers.Push
import io.github.typesafegithub.workflows.domain.triggers.WorkflowDispatch
import io.github.typesafegithub.workflows.domain.Shell
import io.github.typesafegithub.workflows.dsl.JobBuilder
import io.github.typesafegithub.workflows.dsl.workflow
import io.github.typesafegithub.workflows.yaml.CheckoutActionVersionSource
import io.github.typesafegithub.workflows.yaml.DEFAULT_CONSISTENCY_CHECK_JOB_CONFIG
import io.github.typesafegithub.workflows.yaml.Preamble

// Shared builds from github.com/pyrlyn/packages, checked out by setUp; absolute, since the
// included pyrlyn-wasm build reads the same variables relative to its own directory.
val sharedBuilds =
    mapOf(
        "SHARED_SETTINGS_DIR" to "\${{ github.workspace }}/packages/shared-settings",
        "KOTLIN_WASM_DIR" to "\${{ github.workspace }}/packages/pyrlyn-wasm",
        "KOTLIN_MACOS_DIR" to "\${{ github.workspace }}/packages/pyrlyn-macos",
    )

fun JobBuilder<*>.setUp() {
    uses(action = Checkout())
    // Pinned release tag; bump when octo needs newer shared builds.
    uses(action = Checkout(repository = "pyrlyn/packages", ref = "cc286918bf40a71aa09dd5cfcf6497fc173d36de", path = "packages"))
    uses(action = SetupJava(distribution = SetupJava.Distribution.Temurin, javaVersion = "25"))
    uses(action = ActionsSetupGradle())
}

// Order: the consistency check, ktlint and detekt, the Linux jobs, Windows.
// A pull request starts CI once, when it is opened or marked ready for review; drafts and later
// pushes start nothing. Comment `/ci` or `run ci` on the pull request to run it for the last commit
// (ci-command.yml, written by hand). GitHub does not count such a run on the pull request, so
// `manual-result` copies its result to the commit.

// Fail-fast: a failed job cancels the whole run, so no other job keeps running.
fun JobBuilder<*>.cancelRunOnFailure() {
    run(
        name = "Cancel the run on failure",
        command = "gh run cancel \${{ github.run_id }} --repo \${{ github.repository }}",
        condition = "failure()",
        env = mapOf("GH_TOKEN" to "\${{ github.token }}"),
        shell = Shell.Bash,
    )
}

workflow(
    name = "CI",
    on =
        listOf(
            Push(branches = listOf("main")),
            PullRequest(
                types = listOf(PullRequest.EventType.Opened, PullRequest.EventType.Reopened, PullRequest.EventType.ReadyForReview),
            ),
            WorkflowDispatch(),
        ),
    permissions = mapOf(Permission.Contents to Mode.Read, Permission.Actions to Mode.Write),
    // Every pushed commit has its own group. A pull request and the manual runs on its branch share
    // one, so a new run replaces the old one.
    concurrency =
        Concurrency(
            group =
                "ci-\${{ github.event_name == 'push' && github.sha || github.event.pull_request.head.label || " +
                    "format('{0}:{1}', github.repository_owner, github.ref_name) }}",
            cancelInProgress = true,
        ),
    sourceFile = __FILE__,
    targetFileName = "ci.yml",
    // Ahead of the library's own note, so nobody edits the YAML by hand.
    preamble = Preamble.WithOriginalAfter("DO NOT EDIT: generated from ci.main.kts; edit that file and run it to regenerate."),
    consistencyCheckJobConfig =
        DEFAULT_CONSISTENCY_CHECK_JOB_CONFIG.copy(
            // Every other job needs this one, so a draft runs nothing.
            condition = "github.event_name != 'pull_request' || !github.event.pull_request.draft",
            // The library's bundled default is older than the checkout the build pins.
            checkoutActionVersion = CheckoutActionVersionSource.InferFromClasspath(),
        ),
) {
    // `check` runs both again; here they fail before the long jobs start.
    val lint = job(
        id = "lint",
        name = "ktlint and detekt",
        runsOn = UbuntuLatest,
        env = sharedBuilds,
    ) {
        setUp()
        run(command = "./gradlew ktlintCheck detekt -Pocto.allNativeTargets=true --console=plain")
    }
    val check = job(
        id = "check",
        runsOn = UbuntuLatest,
        needs = listOf(lint),
        env = sharedBuilds,
    ) {
        setUp()
        // Builds every native target the host can build, so commonMain stays free of JVM-only code.
        run(command = "./gradlew check -Pocto.allNativeTargets=true --console=plain")
        cancelRunOnFailure()
    }
    // Renders the design sample at 100-200% on each desktop OS, to compare text and border sharpness;
    // the PNGs are kept as an artifact. Linux runs alongside `check`; Windows starts only after both
    // Linux jobs passed.
    fun screenshots(os: String, runner: RunnerType, needs: List<Job<*>>) =
        job(
            id = "screenshots-$os",
            runsOn = runner,
            needs = needs,
            env = sharedBuilds + ("OCTO_SHOTS" to "\${{ github.workspace }}/shots"),
        ) {
            setUp()
            run(
                command = "./gradlew :design:jvmTest --tests octo.design.CrispShotsTest --console=plain",
                shell = Shell.Bash,
            )
            uses(action = UploadArtifact(name = "screenshots-$os", path = listOf("shots/")))
            cancelRunOnFailure()
        }
    val linux = screenshots("linux", UbuntuLatest, listOf(lint))
    val windows = screenshots("windows", WindowsLatest, listOf(check, linux))

    // The same report as pyrlyn/ci's ci-report.yml; the library cannot write a job that calls a
    // reusable workflow.
    job(
        id = "manual-result",
        name = "manual result",
        runsOn = UbuntuLatest,
        needs = listOf(lint, check, linux, windows),
        condition =
            "always() && github.event_name == 'workflow_dispatch' && " +
                "github.ref_name != github.event.repository.default_branch",
        permissions = mapOf(Permission.Statuses to Mode.Write),
    ) {
        run(
            name = "Copy the result to the commit",
            env = mapOf("GH_TOKEN" to "\${{ github.token }}", "NEEDS" to "\${{ toJSON(needs) }}"),
            shell = Shell.Bash,
            command =
                listOf(
                    "bad=\$(jq -r '[to_entries[] | select(.value.result == \"failure\" or .value.result == \"cancelled\") | .key] | join(\", \")' <<<\"\$NEEDS\")",
                    "state=success description='All jobs passed'",
                    "[ -z \"\$bad\" ] || state=failure description=\"Failed or cancelled: \$bad\"",
                    "gh api --silent -X POST \"repos/\$GITHUB_REPOSITORY/statuses/\$GITHUB_SHA\" \\",
                    "  -f context='run ci / ci.yml' -f state=\"\$state\" -f description=\"\$description\" \\",
                    "  -f target_url=\"\$GITHUB_SERVER_URL/\$GITHUB_REPOSITORY/actions/runs/\$GITHUB_RUN_ID\"",
                ).joinToString("\n"),
        )
    }
}
