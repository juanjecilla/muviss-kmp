# Extra security scanners: Aikido, OpenSSF Scorecard, OSV-Scanner

- **Status:** decided 2027-01-02 (#1038): OpenSSF Scorecard added, report-only, without publishing (`.github/workflows/scorecard.yml`). Aikido is a separate trial (#2056). OSV-Scanner not added, as it duplicates Dependabot. The text below is the research as written before that.
- **Issue:** #1038
- **Sources checked:** 2026-12-05. Vendor pages and repos were read on that date. Anything not stated by a primary source is marked **unverified**.
- **Scope:** Would any of these find something the existing tools miss in this repository (Gradle/Kotlin, npm, Swift, GitHub Actions)? What do they cost on a public repo, what access do they need, how noisy are they, and what is the recommendation?

This note adds no tool, workflow, or setting. It is not a request to adopt anything.

## 1. Baseline: what already runs

Verified read-only on 2026-12-05 through the GitHub API and the repository's workflow files:

| Control | State | Where |
|---|---|---|
| CodeQL, advanced setup (Kotlin/Java compiled, JavaScript/TypeScript, Actions) | Running on PRs, pushes and weekly. Default setup is *not* configured, as required. | `.github/workflows/codeql.yml` |
| Dependabot alerts and security updates | Enabled | repository settings |
| Dependabot version updates (Gradle, GitHub Actions, npm, grouped weekly) | Configured | `.github/dependabot.yml` |
| Dependency review on PRs into `develop` and `main` | Running; denies GPL/AGPL and high advisories | `.github/workflows/dependency-review.yml` |
| Secret scanning with push protection | Enabled | repository settings |
| Android licence allow-list (`licensee`) | Running | `app/androidApp` |
| Gradle dependency verification | Checked in (`gradle/verification-metadata.xml`); no Gradle lockfiles | `gradle/` |
| Action pins to commit SHAs, runner pins; every workflow declares a top-level `permissions` key. CI checks that the key is present, not that its values are least-privilege | Enforced in CI | `scripts/ci/check-*.rb`, `pr-guards.yml` |
| Sourcery security scanning | Connected to this repository with security scanning on | Sourcery account (overlaps with the tools below; see section 5) |

Gap in the baseline that is not about the three candidates: CodeQL does not cover iOS and Swift sources (`iosMain`, `app/iosApp`, the widget). `SECURITY.md` already says so.

## 2. Candidate tools

### 2.1 Aikido

- **What it is:** a commercial application security platform (SCA, SAST, secrets, IaC, cloud), delivered as a GitHub App.
- **Cost on a public repo:** the Developer plan is **$0, "free forever"**, with 2 users, 10 repos, 10 AI AutoFixes per month, and rescans every 3 days. Source: https://www.aikido.dev/pricing (checked 2026-12-05; the page shows no version or date). The page does not list an open-source programme, and it does not say whether public repos are treated differently. **Unverified:** whether PR comments or status checks are on the free plan. The Basic tier lists "PR Security & Quality Checks" under "All Free features, plus", which suggests they are not free, but this is inferred.
- **Permissions and data:** the main connection is a GitHub App. Aikido's help centre says it asks for read-only access to the organisation, that the user chooses which repos to scan, and that it stores no tokens in its database (https://help.aikido.dev, "Connect GitHub Account to Aikido"; checked 2026-12-05). The optional AutoFix App needs **write** access to code, pull requests, workflows, and reads checks and actions (https://help.aikido.dev/autofix-and-remediation/configure/required-permissions-for-aikido-autofix-github-app; checked 2026-12-05). Repository source is analysed on Aikido's service. **Unverified:** data retention and region.
- **What it could find here that existing tools miss:** Kotlin SAST is listed among its supported languages. Whether its SCA reads Gradle dependencies is **unverified**. Its SAST and secret rules would overlap with CodeQL and secret scanning. The overlap is the main thing a trial would have to measure. Swift coverage is **unverified**.
- **Noise:** unknown. This is the question a time-boxed, read-only trial would answer.
- **Setup effort:** install the GitHub App and select repos. Low, but it means a third party with read access to the source.
- **Recommendation:** **do not adopt now.** Revisit only if the owner accepts a SaaS with read access to the source, and only after a trial shows it finds something CodeQL, Dependabot and Sourcery did not. Confirm the free plan covers public repos (the page does not say) before any trial.

### 2.2 OpenSSF Scorecard

- **What it is:** an Apache-2.0 tool that scores repository security practices. It runs 18 default checks: Binary-Artifacts, Branch-Protection, CI-Tests, CII-Best-Practices, Code-Review, Contributors, Dangerous-Workflow, Dependency-Update-Tool, Fuzzing, License, Maintained, Pinned-Dependencies, Packaging, SAST, Security-Policy, Signed-Releases, Token-Permissions, Vulnerabilities. Source: https://github.com/ossf/scorecard (checked 2026-12-05; no release date shown on the page).
- **Cost on a public repo:** the GitHub Action is **free for all public repositories** (https://github.com/ossf/scorecard-action, checked 2026-12-05).
- **Permissions and data:** the example in the action's README uses `security-events: write` and `id-token: write`, plus `contents: read`. `id-token: write` is required only for `publish_results: true`. **Publishing sends results to OpenSSF's public API and enables badges**, so leave `publish_results` off for a trial.
- **What it could find here that existing tools miss:** mostly practice checks, not vulnerabilities. Likely overlaps: Pinned-Dependencies and Token-Permissions (already enforced by CI), Dependency-Update-Tool (Dependabot), SAST (CodeQL). Possibly new: Dangerous-Workflow (the workflow-level checks that CodeQL's Actions queries also cover, so the value is a second opinion), Branch-Protection (the check needs settings read access that the default token may not have; **unverified**), Signed-Releases, Fuzzing, CII-Best-Practices. The result is a score with a list of failing checks, not findings with file locations.
- **Noise:** low to moderate. Several checks will fail for reasons the project has already decided on (for example, no fuzzing, no CII badge). The owner would need to triage each failure.
- **Setup effort:** a scheduled workflow with the action and no publish step. Small.
- **Recommendation:** **cheap to try, report-only, if the owner wants a scorecard.** Run it on a schedule without `publish_results`, read the list once, and decide. It is not a vulnerability scanner, so it does not replace anything in the baseline.

### 2.3 OSV-Scanner

- **What it is:** Google's Apache-2.0 vulnerability scanner that reads lockfiles and manifests and matches them against the OSV database. Source: https://github.com/google/osv-scanner (checked 2026-12-05).
- **Cost:** free and open source. Its GitHub Action is `google/osv-scanner-action`, referenced as `v2.7.1` in the docs (https://google.github.io/osv-scanner/github-action/, checked 2026-12-05). The docs do not state a cost for public repos; as an Apache-2.0 tool, none is implied.
- **Gradle and Kotlin, which was the open question in #1038:** the supported-lockfiles page lists the Java formats `buildscript-gradle.lockfile`, `gradle.lockfile`, `gradle/verification-metadata.xml`, and `pom.xml` (https://google.github.io/osv-scanner/supported-languages-and-lockfiles/, checked 2026-12-05). So **OSV-Scanner can read this repository's `verification-metadata.xml`**, but the page does not describe what it extracts from it. The docs say transitive scanning is covered only for `pom.xml`. The page does not list `build.gradle` or `libs.versions.toml`. Kotlin is not mentioned. **Unverified:** whether it reads the `verification-metadata.xml` entries that matter, and whether its Gradle coverage matches Dependabot's.
- **npm:** `package-lock.json`, `yarn.lock`, `bun.lock` and `pnpm-lock.yaml` are supported. This repo's npm lockfiles are the website's and the `kotlin-js-store` yarn lockfiles.
- **Permissions:** the action's PR scan needs `actions: read`, `security-events: write` (to upload SARIF, which defaults to on) and `contents: read`. It does not post PR comments; results go to the check details and to annotations.
- **Overlap:** expected to be high. Dependabot already covers npm and Gradle manifests and its alerts are on, and CodeQL does not cover dependencies. OSV's database aggregates the GitHub Advisory Database and other sources, so the two may not list the same advisories, in either direction. Whether that difference matters here is **unverified**; it is what the one-off check would measure. The only likely gain is a second source for Gradle, which is also **unverified**.
- **Noise:** depends on OSV's database. It is not necessarily identical to Dependabot's advisory data (see Overlap), so the size of any difference is **unverified**.
- **Setup effort:** small.
- **Recommendation:** **do not adopt on its own.** If the owner wants to close the Gradle question, run the CLI once, locally and read-only, against `gradle/verification-metadata.xml` and compare its output with Dependabot's alerts. Check each finding against the versions the resolved Gradle graph actually uses before counting it. A finding for a version that appears in `verification-metadata.xml` but is not in the resolved graph is not evidence that Dependabot missed a current vulnerability. Adopt only if a resolved, current dependency has a finding that Dependabot does not.

## 3. Things that are obviously missing and not in #1038

These are candidates, not verified tools. Each needs its own research issue.

- **A secret scanner outside GitHub's patterns** (for example gitleaks or trufflehog, run in CI or pre-commit). GitHub's built-in scanning covers provider patterns. The repo's pre-commit hook is the natural place to check generic secrets. **Unverified:** licence and cost for each, and whether either would flag test fixtures.
- **Swift and iOS coverage.** CodeQL's Swift support is not in the advanced workflow. A Swift-capable scanner or CodeQL with Swift would close that gap, but **that is a build-tool question, not a verified finding**.

## 4. Summary table

| Tool | Finds something new here? | Cost (public repo) | Access needed | Noise | Setup | Recommendation |
|---|---|---|---|---|---|---|
| Aikido | Unknown until a trial; Kotlin SAST listed, Gradle SCA unverified | $0 Developer plan; public-repo terms and PR checks unverified | GitHub App, read-only (AutoFix app: write) | Unknown | Low; third party reads source | Not now; trial only if SaaS access is accepted |
| OpenSSF Scorecard | Practice checks, mostly not vulnerabilities | Free for public repos (verified) | Read; `security-events` and `id-token` only for publishing | Low to moderate | Small | Cheap report-only trial, no publish |
| OSV-Scanner | Little beyond Dependabot; Gradle coverage partly unverified | Free (Apache-2.0) | Read; `security-events` to upload SARIF | Overlaps Dependabot's advisory data; not necessarily identical (section 2.3) | Small | Not on its own; check Gradle coverage once locally |

## 5. Overlap with Sourcery

Sourcery is already connected to this repository with security scanning on, and it reports SAST, secret, dependency and licence findings. It is the closest existing tool to Aikido's scope. Before adding any scanner, the owner should compare what Sourcery reports with CodeQL and Dependabot. That comparison is not in this note, because its findings are not for a public document.

## 6. Recommendation

No decision. In order of value for the effort:

1. Decide whether the owner wants a scorecard. If yes, a report-only Scorecard run costs nothing and has no publish step.
2. Settle the Sourcery overlap before any new scanner, since Sourcery already covers much of Aikido's scope.
3. Do not adopt Aikido unless its public-repo terms and PR behaviour are verified on its pricing or help pages and the owner accepts SaaS access to the source.
4. Do not adopt OSV-Scanner unless a one-off local check shows it sees something Dependabot misses.
5. File separate issues for the secret-scanner and Swift-coverage candidates in section 3.

## 7. Limits of this note

- Vendor pages were read through a summariser, not as raw HTML. Quoted wording is as the summariser returned it.
- Aikido's public-repo terms, its PR behaviour on the free plan, and its data handling were not stated by a primary source.
- No tool was installed, no account was created, and no setting was changed.
