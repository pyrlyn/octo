package ci

import (
	"github.com/pyrlyn/ci/pipeline"
	shared "github.com/pyrlyn/ci/steps"
)

// Shared builds from github.com/pyrlyn/packages, checked out by #SetUp; absolute, since the
// included pyrlyn-wasm build reads the same variables relative to its own directory.
#SharedBuilds: {
	SHARED_SETTINGS_DIR: "${{ github.workspace }}/packages/shared-settings"
	KOTLIN_WASM_DIR:     "${{ github.workspace }}/packages/pyrlyn-wasm"
	KOTLIN_MACOS_DIR:    "${{ github.workspace }}/packages/pyrlyn-macos"
	...
}

#SetUp: [
	{uses: shared.#Actions.checkout.ref},
	{
		uses: shared.#Actions.checkout.ref
		with: {
			repository: "pyrlyn/packages"
			// Pinned release tag; bump when octo needs newer shared builds.
			ref:  "cc286918bf40a71aa09dd5cfcf6497fc173d36de"
			path: "packages"
		}
	},
	{
		uses: shared.#Actions.setupJava.ref
		with: {"java-version": "25", distribution: "temurin"}
	},
	{uses: shared.#Actions.setupGradle.ref},
]

// Renders the design sample at 100-200% on each desktop OS, to compare text and border sharpness;
// the PNGs are kept as an artifact. Linux runs alongside `check`; Windows starts only after both
// Linux jobs passed.
#Screenshots: {
	#os: string

	"runs-on": string
	needs:     [...string]
	env: {
		#SharedBuilds
		OCTO_SHOTS: "${{ github.workspace }}/shots"
	}
	permissions: pipeline.#StopPermissions
	steps: [
		for step in #SetUp {step},
		{
			shell: "bash"
			run:   "./gradlew :design:jvmTest --tests octo.design.CrispShotsTest --console=plain"
		},
		{
			uses: shared.#Actions.uploadArtifact.ref
			with: {name: "screenshots-\(#os)", path: "shots/"}
		},
		pipeline.#StopRun,
	]
}

// Order: the workflow check, ktlint and detekt, the Linux jobs, Windows.
// A pull request starts CI once, when it is opened or marked ready for review; drafts and later
// pushes start nothing. Comment `/ci` or `run ci` on the pull request to run it for the last commit
// (ci-command.yml). GitHub does not count such a run on the pull request, so `manual-result` copies
// its result to the commit.
workflows: ci: {
	name: "CI"
	on: {
		push: branches:      ["main"]
		pull_request: types: pipeline.#PullRequestTypes
		workflow_dispatch: {}
	}
	permissions: contents: "read"
	// Every pushed commit has its own group. A pull request and the manual runs on its branch share
	// one, so a new run replaces the old one.
	concurrency: pipeline.#Concurrency & {#push: "sha"}
	jobs: {
		workflows: pipeline.#Generated
		// `check` runs both again; here they fail before the long jobs start.
		lint: {
			name:      "ktlint and detekt"
			"runs-on": "ubuntu-latest"
			needs:     ["workflows"]
			env:       #SharedBuilds
			steps: [
				for step in #SetUp {step},
				{run: "./gradlew ktlintCheck detekt -Pocto.allNativeTargets=true --console=plain"},
			]
		}
		check: {
			"runs-on":   "ubuntu-latest"
			needs:       ["lint"]
			env:         #SharedBuilds
			permissions: pipeline.#StopPermissions
			steps: [
				for step in #SetUp {step},
				// Builds every native target the host can build, so commonMain stays free of JVM-only code.
				{run: "./gradlew check -Pocto.allNativeTargets=true --console=plain"},
				pipeline.#StopRun,
			]
		}
		"screenshots-linux": #Screenshots & {
			#os:       "linux"
			"runs-on": "ubuntu-latest"
			needs:     ["lint"]
		}
		"screenshots-windows": #Screenshots & {
			#os:       "windows"
			"runs-on": "windows-latest"
			needs:     ["check", "screenshots-linux"]
		}
		"manual-result": pipeline.#ManualResult & {
			needs: ["workflows", "lint", "check", "screenshots-linux", "screenshots-windows"]
		}
	}
}
