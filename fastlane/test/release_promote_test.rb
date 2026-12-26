require "minitest/autorun"
require "date"
require "json"
require "stringio"
require "open3"
require "rbconfig"
require "tmpdir"
require "yaml"
require_relative "../release_promote"

# Fakes for the four adapters. Each records what it was asked; a value set to
# an Exception makes that call raise, which is how a failed read or write shows.
class FakeGitHub
  attr_reader :calls
  attr_accessor :issues, :blockers_by_version, :fix_prs_by_branch, :conclusions, :green,
                :release_prs, :merge_error, :merged_prs

  def initialize(issues: [])
    @issues = issues
    @calls = []
    @blockers_by_version = Hash.new { [] }
    @fix_prs_by_branch = Hash.new { [] }
    @conclusions = Hash.new("success")
    @green = Hash.new(true)
    @release_prs = {}
    @merge_error = nil
    @merged_prs = {}
  end

  def merged_release_pr(version)
    @merged_prs[version]
  end

  def release_issues
    @calls << [:release_issues]
    @issues.map(&:dup)
  end

  def blockers(version)
    raise @blockers_by_version[version] if @blockers_by_version[version].is_a?(Exception)

    @blockers_by_version[version]
  end

  def open_prs_into(branch)
    @fix_prs_by_branch[branch]
  end

  def run_conclusion(sha, workflow)
    @calls << [:run_conclusion, sha, workflow]
    @conclusions[sha]
  end

  def checks_green?(sha)
    @green[sha]
  end

  def release_pr(version)
    @release_prs[version]
  end

  def open_release_pr(version)
    @calls << [:open_release_pr, version]
    @release_prs[version] = 40 + @calls.count { |c| c.first == :open_release_pr }
  end

  def merge(pr, head_sha)
    @calls << [:merge, pr, head_sha]
    raise @merge_error if @merge_error

    true
  end

  # A write another workflow lands at the next marker read or write, once (#623):
  # the interleaving the marker writers must survive. It runs before that read or write.
  attr_accessor :foreign_write

  def issue_body(number)
    fire_foreign_write
    @issues.find { |i| i["number"] == number }["body"]
  end

  def update_issue(number, body)
    @calls << [:update_issue, number]
    raise_injected(:update_issue)
    fire_foreign_write
    @issues.find { |i| i["number"] == number }["body"] = body
  end

  # One-shot failure injection: the next call to `op` raises before it changes anything, as a
  # step that was killed or failed would.
  def fail_once(op, error = RuntimeError.new("injected: #{op}"))
    (@fail_once ||= {})[op] = error
  end

  def raise_injected(op)
    error = (@fail_once ||= {}).delete(op)
    raise error if error
  end

  def fire_foreign_write
    hook, @foreign_write = @foreign_write, nil
    hook&.call(self)
  end

  def comment(number, body)
    @calls << [:comment, number, body]
    raise_injected(:comment)
  end

  def close_issue(number, body)
    @calls << [:close_issue, number, body]
    raise_injected(:close_issue)
    issue = @issues.find { |i| i["number"] == number }
    issue["closed"] = true
    issue["state"] = "CLOSED"
  end
end

# App Store Connect as the retire check reads it: the builds on TestFlight by versionCode. error makes the read fail;
# on_check runs after the read, which is where a race (an upload landing between two steps) is faked.
class FakeIos
  attr_accessor :listed, :error, :on_check
  attr_reader :checked

  def initialize
    @listed = {}
    @checked = []
  end

  def build_listed?(version, code)
    @checked << [version, code]
    result = @listed.fetch(code, false)
    @on_check&.call
    raise @error if @error

    result
  end
end

class FakeGit
  attr_accessor :rc_by_version, :heads, :shas, :codes

  def initialize
    @rc_by_version = {}
    @heads = {}
    @shas = {}
    @codes = {}
    @conflict_paths = []
    @merge_sha = "merge-sha"
    @pushed = []
  end

  def latest_rc(version)
    @rc_by_version[version]
  end

  def sha_of(ref)
    @shas.fetch(ref)
  end

  def branch_head(version)
    @heads.fetch(version)
  end

  def version_code(tag)
    @codes.fetch(tag)
  end

  def rc_tags(version)
    [@rc_by_version[version]].compact
  end

  # The retire path's set: the local tag plus origin's (remote_by_version), which remote_error makes unreadable.
  attr_accessor :remote_by_version, :remote_error

  def retire_rc_tags(version)
    raise @remote_error if @remote_error

    (rc_tags(version) + (@remote_by_version || {}).fetch(version, [])).uniq
  end

  # #1332: what main carries that the candidate was not built from. [] unless a path is set; drift_error makes it unreadable.
  attr_accessor :drift_paths, :drift_error

  def drift(_main, _built_from, _version)
    raise @drift_error if @drift_error

    @drift_paths || []
  end

  # #712: the merge check. Clean unless a path is set in conflict_paths; the
  # merge commit is built (and so pushable) only when every path is allow-listed.
  attr_accessor :conflict_paths, :merge_sha, :conflicts_error, :push_error
  attr_reader :pushed

  def main_sha
    "main-sha"
  end

  def conflicts(_main, _branch)
    raise @conflicts_error if @conflicts_error

    @conflict_paths
  end

  def merge_commit(_main, _branch, message:)
    @message = message
    blocked = @conflict_paths - ReleaseMerge::ALLOWED_CONFLICTS
    { conflicts: @conflict_paths, commit: blocked.empty? ? @merge_sha : nil }
  end

  def push_main(sha, expected:)
    raise @push_error if @push_error

    @pushed << [sha, expected]
  end

  # #854: the read-back check of the union commit. nil passes; a string is the reason it holds.
  attr_accessor :union_reason
  attr_reader :verified

  def verify_union(commit, main:, head:)
    (@verified ||= []) << [commit, main, head]
    @union_reason
  end
end

class FakePlay
  attr_reader :calls
  attr_accessor :error

  def initialize
    @calls = []
  end

  def promote_to_beta(code)
    raise @error if @error

    @calls << code
  end

  def promote_to_production(code)
    raise @error if @error

    @calls << [:production, code]
  end

  # Unset tracks carry whatever is asked, so only the tests about #349 set one.
  attr_accessor :beta_latest, :track_error

  # The newest versionCode per track; unset tracks have no release (0), so the retire tests need no production.
  attr_accessor :newest_error
  attr_writer :newest_codes

  # The text the track_latest lane writes for the track ("0" for an empty track, as the fixed lane does), read by the same
  # parser as the real reader.
  def newest(track)
    raise @newest_error if @newest_error

    ReleasePromotionAdapters::Play.parse_newest(track, (@newest_codes || {}).fetch(track) { "0" }.to_s)
  end

  def carries?(track, code)
    raise @track_error if @track_error
    return true if track != "beta" || @beta_latest.nil?

    @beta_latest == code
  end
end

class FakeSentry
  attr_reader :asked
  attr_accessor :answer

  def initialize
    @asked = []
  end

  def hold(release)
    @asked << release
    @answer
  end
end

class ReleasePromotionTest < Minitest::Test
  CUT = "2026-10-12".freeze # a Monday: beta is Sunday 2026-10-18, production 2026-10-25
  SUNDAY_BETA = Date.new(2026, 10, 18)

  def setup
    @github = FakeGitHub.new
    @git = FakeGit.new
    @play = FakePlay.new
    @sentry = FakeSentry.new
    @ios = FakeIos.new
    @out = StringIO.new
    add_version("1.1.0", "internal")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
  end

  # ---- fixtures -----------------------------------------------------------

  def add_version(version, stage, extra = {})
    state = ReleaseStages.new_state(version, CUT).merge("stage" => stage).merge(extra)
    @github.issues << { "number" => 100 + @github.issues.size, "title" => ReleaseStages.title(version),
                        "body" => ReleaseStages.render(state) }
  end

  def add_rc(version, rc:, code:)
    tag = "v#{version}-rc#{rc}"
    sha = "sha-#{version}-rc#{rc}"
    @git.rc_by_version[version] = tag
    @git.shas[tag] = sha
    @git.heads[version] = sha
    @git.codes[tag] = code
  end

  def state_of(version)
    issue = @github.issues.find { |i| i["title"] == ReleaseStages.title(version) }
    ReleaseStages.parse(issue["body"])
  end

  def run_on(today, apply: true)
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: today, apply: apply, out: @out)
    promotion.run
  end

  def outcome_for(outcomes, version)
    outcomes.find { |o| o.version == version }
  end

  # ---- the Sunday step ----------------------------------------------------

  def test_nothing_is_due_before_its_sunday
    outcomes = run_on(Date.new(2026, 10, 17))
    assert_equal :not_due, outcome_for(outcomes, "1.1.0").status
    assert_equal [], @play.calls
    assert_equal "internal", state_of("1.1.0")["stage"]
  end

  def test_a_clear_internal_version_goes_to_open_beta_and_is_recorded
    @play.beta_latest = 1_000_000 # the beta track carries an older build, so the candidate is promoted
    outcomes = run_on(SUNDAY_BETA)
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
    assert_equal [1_010_003], @play.calls
    state = state_of("1.1.0")
    assert_equal "beta", state["stage"]
    assert_equal "2026-10-18", state["beta_done_on"]
    assert_equal "v1.1.0-rc3", state["rc_tag"]
    assert_equal [], state["holds"]
  end

  def test_a_monday_beta_step_is_stamped_with_the_sunday_and_production_follows_a_week_later
    outcomes = run_on(Date.new(2026, 10, 19))
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
    state = state_of("1.1.0")
    assert_equal "2026-10-18", state["beta_done_on"]
    assert_equal "2026-10-25", state["production_on"]
  end

  def test_a_gh_refusal_shows_its_first_line_with_credentials_and_urls_removed
    err = "X-Access-Token ghs_abcdefghijklmnop1234 see https://api.github.com/x?key=abc\nPull request is not mergeable"
    failed = ReleasePromotionAdapters::Shell::Failed.new("gh exited 1", ReleasePromotionAdapters::Shell::Failed.reason_of(err))
    assert_equal "X-Access-Token [removed] see [removed]", failed.reason
  end

  # The real adapters, with the process boundary replaced.
  def with_shell(result)
    calls = []
    shell = ReleasePromotionAdapters::Shell
    original = shell.method(:capture)
    shell.define_singleton_method(:capture) do |*cmd, **opts|
      calls << cmd
      raise result if result.is_a?(Exception)

      result
    end
    yield calls
  ensure
    shell.define_singleton_method(:capture, original)
  end

  def test_the_sunday_merge_asks_the_server_so_the_apps_bypass_can_apply
    with_shell("") do |calls|
      ReleasePromotionAdapters::GitHub.new(repo: "o/r", token: "t").merge(691, "abc123")
      assert_equal [["gh", "pr", "merge", "691", "--repo", "o/r", "--merge", "--admin", "--match-head-commit", "abc123"]], calls
    end
  end

  def test_a_failing_command_other_than_gh_exposes_none_of_its_stderr
    shell = ReleasePromotionAdapters::Shell
    failed = assert_raises(shell::Failed) { shell.capture("sh", "-c", "echo sa@proj.iam.gserviceaccount.com >&2; exit 1") }
    assert_nil failed.reason
    assert_equal "sh exited 1", failed.message
    assert_equal "could not run it (ReleasePromotionAdapters::Shell::Failed)", ReleasePromotion.allocate.send(:act, "run it") { raise failed }
  end

  def run_row(id, name, status, conclusion) = { "id" => id, "name" => name, "status" => status, "conclusion" => conclusion }

  def test_ci_is_green_when_every_name_passed
    assert ReleaseGates.checks_green?([run_row(1, "build", "completed", "success"), run_row(2, "ios", "completed", "skipped")])
  end

  def test_ci_is_not_green_with_no_runs_at_all
    refute ReleaseGates.checks_green?([])
  end

  def test_a_cancelled_duplicate_beside_a_pass_does_not_hold_the_version
    runs = [run_row(1, "PR guards", "completed", "success"), run_row(2, "PR guards", "completed", "cancelled")]
    assert ReleaseGates.checks_green?(runs)
  end

  def test_a_duplicate_still_running_does_not_unsay_a_completed_pass
    runs = [run_row(1, "build", "completed", "success"), run_row(2, "build", "in_progress", nil)]
    assert ReleaseGates.checks_green?(runs)
  end

  def test_a_name_that_only_ever_ran_cancelled_or_running_is_not_green
    refute ReleaseGates.checks_green?([run_row(1, "build", "completed", "cancelled")])
    refute ReleaseGates.checks_green?([run_row(1, "build", "queued", nil)])
  end

  def test_the_newest_finished_run_decides_when_a_rerun_fails_after_a_pass
    runs = [run_row(1, "build", "completed", "success"), run_row(2, "build", "completed", "failure")]
    refute ReleaseGates.checks_green?(runs)
    assert ReleaseGates.checks_green?([run_row(1, "build", "completed", "failure"), run_row(2, "build", "completed", "success")])
  end

  def test_a_dry_run_evaluates_the_gates_and_changes_nothing
    outcomes = run_on(SUNDAY_BETA, apply: false)
    assert_equal :would_do, outcome_for(outcomes, "1.1.0").status
    assert_equal [], @play.calls
    assert_equal "internal", state_of("1.1.0")["stage"]
    assert_includes @out.string, "would beta 1.1.0"
  end

  def test_production_is_a_full_week_after_the_beta_that_happened
    add_version("1.2.0", "beta", "beta_done_on" => "2026-10-18")
    assert_equal :not_due, outcome_for(run_on(Date.new(2026, 10, 24)), "1.2.0").status
    add_rc("1.2.0", rc: 1, code: 1_020_001)
    assert_equal :done, outcome_for(run_on(Date.new(2026, 10, 25)), "1.2.0").status
  end

  def test_a_held_beta_pushes_production_back_with_it
    @github.issues.clear
    add_version("1.2.0", "beta", "beta_done_on" => "2026-10-25")
    add_rc("1.2.0", rc: 1, code: 1_020_001)
    assert_equal :not_due, outcome_for(run_on(Date.new(2026, 10, 25)), "1.2.0").status
    assert_equal :done, outcome_for(run_on(Date.new(2026, 11, 1)), "1.2.0").status
  end

  def test_production_opens_and_merges_the_release_pr_as_the_app
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
    assert_includes @github.calls, [:open_release_pr, "1.1.0"]
    assert_includes @github.calls.map(&:first), :merge
    assert_equal [[:production, 1_010_003]], @play.calls, "the Sunday step promotes, not release.yml"
    state = state_of("1.1.0")
    assert_equal "production", state["stage"]
    assert_equal "2026-10-25", state["production_started_on"]
    assert_equal "2026-10-25", state["merged_on"]
  end

  def test_a_failed_promotion_after_the_merge_stays_pending_on_beta
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @play.error = RuntimeError.new("Play said no")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_equal ["could not promote v1.1.0-rc3 from beta to production (RuntimeError)"], outcome.reasons
    state = state_of("1.1.0")
    assert_equal "beta", state["stage"], "Play still has it on beta"
    assert_equal "2026-10-25", state["merged_on"], "the merge is remembered, so it is not repeated"
    assert_equal ["could not promote v1.1.0-rc3 from beta to production (RuntimeError)"], state["holds"]
  end

  def test_a_merge_whose_play_promotion_failed_retries_only_the_promotion
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "merged_on" => "2026-10-25", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @github.calls.clear
    outcome = outcome_for(run_on(Date.new(2026, 11, 1)), "1.1.0")
    assert_equal :done, outcome.status
    assert_equal [[:production, 1_010_003]], @play.calls
    refute_includes @github.calls.map(&:first), :merge, "the release PR is not merged again"
    assert_equal "production", state_of("1.1.0")["stage"]
  end

  def test_a_failed_retry_stays_pending_and_says_why
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "merged_on" => "2026-10-25", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @play.error = RuntimeError.new("Play said no")
    outcome = outcome_for(run_on(Date.new(2026, 11, 1)), "1.1.0")
    assert_equal :held, outcome.status
    assert_equal ["could not promote v1.1.0-rc3 from beta to production (RuntimeError)"], outcome.reasons
    state = state_of("1.1.0")
    assert_equal "beta", state["stage"]
    assert_equal "2026-10-25", state["merged_on"]
  end

  def test_a_refused_merge_holds_the_production_step_with_its_reason
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @github.merge_error = RuntimeError.new("https://api.github.com/secret?key=abc")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_match(/could not merge release\/1\.1\.0 into main \(RuntimeError\)/, outcome.reasons.first)
    refute_includes outcome.reasons.join, "secret", "a request error's message must not reach the issue"
    assert_equal "beta", state_of("1.1.0")["stage"]
  end

  def test_a_failed_beta_promotion_holds_with_the_reason
    @play.beta_latest = 1_000_000 # the beta track carries an older build, so the candidate is promoted
    @play.error = RuntimeError.new("Play said no")
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :held, outcome.status
    assert_equal ["could not promote v1.1.0-rc3 to open beta (RuntimeError)"], outcome.reasons
    assert_equal "internal", state_of("1.1.0")["stage"]
  end

  def test_production_runs_before_beta_so_the_beta_track_is_free
    @play.beta_latest = 1_010_003 # 1.1.0's candidate is the beta build until production takes it; 1.2.0 is not on beta
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-11")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    add_version("1.2.0", "internal")
    add_rc("1.2.0", rc: 1, code: 1_020_001)
    outcomes = run_on(SUNDAY_BETA)
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
    assert_equal :done, outcome_for(outcomes, "1.2.0").status
    assert_equal [[:production, 1_010_003], 1_020_001], @play.calls, "production leaves beta before the next version takes it"
    assert_equal "production", state_of("1.1.0")["stage"]
  end

  def test_a_pending_production_promotion_holds_the_next_beta
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-11")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    add_version("1.2.0", "internal")
    add_rc("1.2.0", rc: 1, code: 1_020_001)
    @play.error = RuntimeError.new("Play said no")
    outcomes = run_on(SUNDAY_BETA)
    assert_equal :held, outcome_for(outcomes, "1.1.0").status
    assert_equal :held, outcome_for(outcomes, "1.2.0").status
    assert_includes outcome_for(outcomes, "1.2.0").reasons.join, "1.1.0 is still on the beta track"
  end

  def test_a_version_still_on_the_beta_track_holds_a_new_beta
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    add_version("1.2.0", "internal")
    add_rc("1.2.0", rc: 1, code: 1_020_001)
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.2.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "1.1.0 is still on the beta track"
    assert_equal [], @play.calls
  end

  def test_a_version_with_no_release_candidate_holds
    @git.rc_by_version.clear
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal ["no release candidate has been built for this version"], outcome.reasons
  end

  # ---- merge conflicts git can resolve (#712) -----------------------------

  NOT_MERGEABLE = "Pull request is not mergeable: the merge commit cannot be cleanly created".freeze

  def refuse_as_not_mergeable!
    @github.merge_error = ReleasePromotionAdapters::Shell::Failed.new("gh exited 1", NOT_MERGEABLE)
  end

  def beta_1_1_0_gated
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
  end

  def test_a_refusal_over_only_changelog_conflicts_is_resolved_and_promoted
    beta_1_1_0_gated
    refuse_as_not_mergeable!
    @git.conflict_paths = ["CHANGELOG.md"]
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :done, outcome.status, outcome.reasons.join("; ")
    assert_equal [["merge-sha", "main-sha"]], @git.pushed, "the union merge is pushed, expecting main where it was read"
    assert_equal [[:production, 1_010_003]], @play.calls
    state = state_of("1.1.0")
    assert_equal "production", state["stage"]
    assert_equal "2026-10-25", state["merged_on"]
    assert state["release_pr"], "the release PR is recorded, as after a normal merge"
    comments = @github.calls.select { |c| c.first == :comment }.map(&:last)
    assert(comments.any? { |body| body.include?("CHANGELOG.md resolved as a union") }, "the merge says how it landed")
  end

  def test_a_union_that_is_not_main_plus_changelog_is_never_pushed_and_holds_with_the_reason
    beta_1_1_0_gated
    refuse_as_not_mergeable!
    @git.conflict_paths = ["CHANGELOG.md"]
    @git.union_reason = "app/build.gradle.kts is changed on both sides of the merge, so it is not main's side alone"
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "not main's side plus CHANGELOG.md"
    assert_includes outcome.reasons.join, "app/build.gradle.kts"
    assert_equal [], @git.pushed, "main is never moved by a union that did not verify"
    assert_equal [["merge-sha", "main-sha", "sha-1.1.0-rc3"]], @git.verified, "the same sha is the one verified"
    assert_equal [], @play.calls
    assert_nil state_of("1.1.0")["merged_on"], "nothing is recorded as merged"
  end

  def test_a_verified_union_is_the_sha_pushed_to_main
    beta_1_1_0_gated
    refuse_as_not_mergeable!
    @git.conflict_paths = ["CHANGELOG.md"]
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :done, outcome.status, outcome.reasons.join("; ")
    assert_equal [["merge-sha", "sha-1.1.0-rc3"]], @git.verified.map { |c, _m, h| [c, h] }
    assert_equal [["merge-sha", "main-sha"]], @git.pushed
  end

  # ---- main carries what the RC was not built from (#1332) ----------------

  def test_main_carrying_a_change_the_candidate_lacks_holds_before_any_pr_is_opened
    beta_1_1_0_gated
    @git.drift_paths = ["app/src/Hotfix.kt"]
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    reason = outcome.reasons.join
    assert_includes reason, "app/src/Hotfix.kt"
    assert_includes reason, "release/1.1.0"
    assert_includes reason, "by hand"
    refute @github.calls.any? { |c| c.first == :open_release_pr }, "no PR is opened for a merge that would ship the drift"
    assert_equal [], @play.calls
    assert_equal [], @git.pushed
  end

  def test_an_unreadable_drift_holds_rather_than_passing
    beta_1_1_0_gated
    @git.drift_error = RuntimeError.new("ls-tree broke")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "could not be compared"
    assert_equal [], @play.calls
  end

  def test_a_conflict_outside_the_allow_list_holds_before_any_pr_is_opened
    beta_1_1_0_gated
    @git.conflict_paths = ["CHANGELOG.md", "app/build.gradle.kts"]
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "app/build.gradle.kts"
    refute @github.calls.any? { |c| c.first == :open_release_pr }, "no PR is opened for a merge that cannot land"
    assert_equal [], @play.calls
    assert_equal [], @git.pushed
  end

  def test_a_dry_run_says_it_would_self_resolve_and_pushes_nothing
    beta_1_1_0_gated
    @git.conflict_paths = ["CHANGELOG.md"]
    outcome = outcome_for(run_on(Date.new(2026, 10, 25), apply: false), "1.1.0")
    assert_equal :would_do, outcome.status
    assert_includes @out.string, "would self-resolve 1.1.0"
    assert_equal [], @git.pushed
    assert_equal [], @play.calls
    refute @github.calls.any? { |c| c.first == :open_release_pr || c.first == :merge }
  end

  def test_a_main_that_moved_holds_and_is_never_forced
    beta_1_1_0_gated
    refuse_as_not_mergeable!
    @git.conflict_paths = ["CHANGELOG.md"]
    @git.push_error = ReleaseMerge::MainMoved.new("main is at someone-else")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "main moved"
    refute_includes outcome.reasons.join, "someone-else", "the new main's sha is not printed"
    assert_equal [], @play.calls
    state = state_of("1.1.0")
    assert_equal "beta", state["stage"]
    assert_nil state["merged_on"], "nothing merged, so the next Sunday merges again from scratch"
  end

  def test_a_refusal_git_cannot_reproduce_holds_with_the_refusal
    beta_1_1_0_gated
    refuse_as_not_mergeable!
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, NOT_MERGEABLE
    assert_equal [], @git.pushed
  end

  def test_a_refusal_with_conflicts_git_cannot_resolve_says_which
    beta_1_1_0_gated
    refuse_as_not_mergeable!
    @git.conflict_paths = ["app/build.gradle.kts"]
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "app/build.gradle.kts"
    assert_equal [], @git.pushed
  end

  def test_a_merge_check_that_cannot_be_read_holds_for_production
    beta_1_1_0_gated
    @git.conflicts_error = RuntimeError.new("merge-tree broke")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "could not be checked"
    assert_equal [], @play.calls
  end

  # ---- every gate holds, and says why -------------------------------------

  def held_reasons(&setup)
    setup.call
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :held, outcome.status
    assert_equal [], @play.calls
    outcome.reasons.join(" | ")
  end

  def test_an_open_release_blocker_holds
    reasons = held_reasons { @github.blockers_by_version["1.1.0"] = ["#77 Crash on rotate"] }
    assert_includes reasons, "release-blocker: #77 Crash on rotate"
  end

  def test_an_open_pr_into_the_branch_holds
    reasons = held_reasons { @github.fix_prs_by_branch["release/1.1.0"] = ["#88 fix the sync"] }
    assert_includes reasons, "fix in flight, a PR into the branch: #88 fix the sync"
  end

  def test_a_branch_that_moved_after_its_rc_holds
    reasons = held_reasons { @git.heads["1.1.0"] = "a-newer-commit" }
    assert_includes reasons, "the branch moved after v1.1.0-rc3 was built: a newer candidate is needed"
  end

  def test_an_rc_whose_build_failed_holds
    reasons = held_reasons { @github.conclusions["sha-1.1.0-rc3"] = "failure" }
    assert_includes reasons, "v1.1.0-rc3 did not build or upload successfully (or its run could not be read)"
  end

  def test_red_ci_on_the_head_holds
    reasons = held_reasons { @github.green["sha-1.1.0-rc3"] = false }
    assert_includes reasons, "CI on the branch head is not green"
  end

  def test_a_sentry_hold_holds_and_asks_about_the_rc_build
    reasons = held_reasons { @sentry.answer = "2 new crash issue(s) first seen in this release: ABC-1, ABC-2" }
    assert_includes reasons, "Sentry: 2 new crash issue(s) first seen in this release: ABC-1, ABC-2"
    assert_equal ["com.codingpit.muviss@1.1.0+1010003"], @sentry.asked
  end

  def test_a_gate_that_cannot_be_read_holds_rather_than_passing
    reasons = held_reasons { @github.blockers_by_version["1.1.0"] = RuntimeError.new("network") }
    assert_includes reasons, "the release-blocker list could not be read"
    assert_includes @out.string, "could not read blockers: RuntimeError"
  end

  def test_a_held_step_is_recorded_on_the_issue_once
    @github.green["sha-1.1.0-rc3"] = false
    run_on(SUNDAY_BETA)
    comments = @github.calls.count { |c| c.first == :comment }
    run_on(SUNDAY_BETA)
    assert_equal comments, @github.calls.count { |c| c.first == :comment }, "an unchanged hold is not commented again"
    assert_equal 1, comments
    assert_includes @github.issues.first["body"], "CI on the branch head is not green"
  end

  # ---- the other two entry points -----------------------------------------

  def test_complete_closes_the_issue_at_full_rollout
    add_version("1.0.0", "beta", "beta_done_on" => "2026-10-01", "production_started_on" => "2026-10-08")
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 12), apply: true, out: @out)
    promotion.complete("1.0.0")
    issue = @github.issues.find { |i| i["title"] == "Release 1.0.0" }
    assert issue["closed"]
    assert_equal "done", ReleaseStages.stage_of(issue["body"])
  end

  def promote_complete(version)
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 12), apply: true, out: @out).complete(version)
  end

  def issue_for(version)
    @github.issues.find { |i| i["title"] == ReleaseStages.title(version) }
  end

  def test_complete_leaves_the_issue_open_while_ios_is_still_ramping
    ios = ReleaseStages.new_ios_state.merge("stage" => "production", "rc_tag" => "v1.0.0-rc1")
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)

    promote_complete("1.0.0")

    issue = issue_for("1.0.0")
    refute issue["closed"], "iOS is still ramping, so the issue stays open"
    assert_equal "done", ReleaseStages.stage_of(issue["body"]), "Play's own track is done"
    assert_equal "production", ReleaseStages.parse(issue["body"])["ios"]["stage"]
    assert(@github.calls.any? { |kind, _number, body| kind == :comment && body.include?("iOS phased release is still on its own track") })
  end

  def test_a_daily_complete_while_ios_ramps_keeps_the_date_and_comments_once
    ios = ReleaseStages.new_ios_state.merge("stage" => "production", "rc_tag" => "v1.0.0-rc1")
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)

    promote_complete("1.0.0")
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 13), apply: true, out: @out).complete("1.0.0")

    assert_equal 1, @github.calls.count { |c| c.first == :comment }
    assert_equal "2026-10-12", ReleaseStages.parse(issue_for("1.0.0")["body"])["completed_on"]
    refute issue_for("1.0.0")["closed"]
  end

  def test_a_failed_comment_records_nothing_so_the_next_run_retries
    ios = ReleaseStages.new_ios_state.merge("stage" => "production", "rc_tag" => "v1.0.0-rc1")
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)
    def @github.comment(*) = raise("GitHub answered 502")

    assert_raises(RuntimeError) { promote_complete("1.0.0") }

    assert_equal "production", ReleaseStages.stage_of(issue_for("1.0.0")["body"])
  end

  def test_complete_closes_when_ios_never_reached_testflight
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08")

    promote_complete("1.0.0")

    assert issue_for("1.0.0")["closed"]
  end

  # #604: the iOS RC job uploaded the RC to TestFlight internal, but its external-beta step is held. Play
  # reaches 100% in the meantime, and iOS can still advance, so the issue stays open.
  def test_complete_leaves_the_issue_open_when_ios_uploaded_to_testflight_internal
    ios = ReleaseStages.new_ios_state.merge("testflight_rc" => "v1.0.0-rc1")
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)

    promote_complete("1.0.0")

    issue = issue_for("1.0.0")
    refute issue["closed"], "iOS has a TestFlight upload, so the issue waits for iOS"
    assert_equal "done", ReleaseStages.stage_of(issue["body"]), "Play's own track is done"
    assert(@github.calls.any? { |kind, _number, body| kind == :comment && body.include?("iOS phased release is still on its own track") })
  end

  def test_complete_closes_when_ios_has_no_testflight_upload_recorded
    ios = ReleaseStages.new_ios_state
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)

    promote_complete("1.0.0")

    assert issue_for("1.0.0")["closed"]
  end

  def test_record_testflight_writes_the_upload_on_the_ios_track_and_nothing_else
    ios = ReleaseStages.new_ios_state
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)

    record_testflight("v1.0.0-rc2")

    track = ReleaseStages.parse(issue_for("1.0.0")["body"])["ios"]
    assert_equal "v1.0.0-rc2", track["testflight_rc"]
    assert_nil track["rc_tag"], "the external-beta tag is not the TestFlight upload"
    assert_equal "production", ReleaseStages.parse(issue_for("1.0.0")["body"])["stage"]
    assert_empty @github.calls.select { |kind, *| kind == :comment }, "one comment per RC would be noise"
  end

  def test_record_testflight_is_a_no_op_when_the_tag_is_already_recorded
    ios = ReleaseStages.new_ios_state.merge("testflight_rc" => "v1.0.0-rc2")
    add_version("1.0.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)

    record_testflight("v1.0.0-rc2")

    assert_empty @github.calls.select { |kind, *| kind == :update_issue }
  end

  def test_record_testflight_leaves_a_marker_without_an_ios_track_alone
    # A cut from before ADR 0033 has no iOS object at all (add_version always gives one).
    state = ReleaseStages.new_state("1.0.0", CUT).merge("stage" => "production", "production_started_on" => "2026-10-08")
    state.delete(ReleaseStages::IOS_KEY)
    @github.issues << { "number" => 300, "title" => ReleaseStages.title("1.0.0"), "body" => ReleaseStages.render(state) }

    record_testflight("v1.0.0-rc2")

    assert_empty @github.calls.select { |kind, *| kind == :update_issue }
    assert_includes @out.string, "has no iOS track"
  end

  def test_record_testflight_for_an_unknown_version_says_so
    record_testflight("v9.9.9-rc1")

    assert_includes @out.string, "no release issue for 9.9.9"
  end

  def test_record_testflight_rejects_a_tag_that_is_not_an_rc
    assert_raises(ArgumentError) { record_testflight("v1.0.0") }
  end

  # #623: the RC job and the Sunday step each read the marker, then write it back whole. When
  # the other lands between a writer's read and its write, neither change may be lost.
  def test_a_testflight_record_does_not_undo_a_sunday_step_that_landed_after_its_read
    sunday = ReleaseStages.new_state("1.1.0", CUT).merge("stage" => "beta", "beta_done_on" => "2026-10-18",
                                                         "rc_tag" => "v1.1.0-rc3")
    @github.foreign_write = ->(gh) { gh.issues.find { |i| i["title"] == "Release 1.1.0" }["body"] = ReleaseStages.render(sunday) }

    record_testflight("v1.1.0-rc3")

    state = state_of("1.1.0")
    assert_equal "beta", state["stage"], "a stale RC write must not move the version back to internal"
    assert_equal "2026-10-18", state["beta_done_on"]
    assert_equal "v1.1.0-rc3", state["ios"]["testflight_rc"]
  end

  def test_a_sunday_step_keeps_a_testflight_record_that_landed_after_its_read
    foreign_testflight("v1.1.0-rc3")

    run_on(SUNDAY_BETA)

    state = state_of("1.1.0")
    assert_equal "beta", state["stage"], "the promotion itself still happens"
    assert_equal "v1.1.0-rc3", state["ios"]["testflight_rc"], "a stale Sunday write must not erase the upload"
  end

  def test_a_late_testflight_record_never_replaces_a_newer_upload
    foreign_testflight("v1.1.0-rc3")

    record_testflight("v1.1.0-rc2")

    assert_equal "v1.1.0-rc3", state_of("1.1.0")["ios"]["testflight_rc"]
  end

  def foreign_testflight(tag)
    @github.foreign_write = lambda { |gh|
      issue = gh.issues.find { |i| i["title"] == "Release 1.1.0" }
      state = ReleaseStages.parse(issue["body"])
      issue["body"] = ReleaseStages.render(state.merge(ReleaseStages::IOS_KEY => state[ReleaseStages::IOS_KEY].merge("testflight_rc" => tag)))
    }
  end

  def record_testflight(tag)
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 12), apply: true, out: @out).record_testflight(tag)
  end

  def record_rc(tag)
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 12), apply: true, out: @out).record_rc(tag)
  end

  def test_record_rc_names_the_newest_candidate_on_the_issue
    @github.issues.clear
    add_version("1.1.0", "internal")
    record_rc("v1.1.0-rc2")
    state = ReleaseStages.parse(issue_for("1.1.0")["body"])
    assert_equal "v1.1.0-rc2", state["rc_tag"]
    assert_includes issue_for("1.1.0")["body"], "Latest RC: v1.1.0-rc2."
    assert_empty @github.calls.select { |kind, *| kind == :comment }, "one comment per candidate would be noise"
  end

  def test_record_rc_never_replaces_a_newer_candidate_with_an_older_one
    @github.issues.clear
    add_version("1.1.0", "internal", "rc_tag" => "v1.1.0-rc3")
    record_rc("v1.1.0-rc2")
    assert_equal "v1.1.0-rc3", ReleaseStages.parse(issue_for("1.1.0")["body"])["rc_tag"]
    assert_empty @github.calls.select { |kind, *| kind == :update_issue }
  end

  def test_record_rc_is_a_no_op_for_a_rerun_on_the_same_candidate
    @github.issues.clear
    add_version("1.1.0", "internal", "rc_tag" => "v1.1.0-rc2")
    record_rc("v1.1.0-rc2")
    assert_empty @github.calls.select { |kind, *| kind == :update_issue }
  end

  def test_record_rc_for_a_hotfix_with_no_release_issue_records_nothing
    record_rc("v1.0.1-rc1")
    assert_includes @out.string, "no release issue for 1.0.1"
    assert_empty @github.calls.select { |kind, *| kind == :update_issue }
  end

  def test_record_rc_rejects_a_tag_that_is_not_a_candidate
    assert_raises(ArgumentError) { record_rc("v1.1.0") }
  end

  def test_complete_closes_when_ios_already_finished_or_was_superseded
    done = ReleaseStages.new_ios_state.merge("stage" => "done", "rc_tag" => "v1.0.0-rc1")
    add_version("1.0.0", "production", "ios" => done)
    superseded = ReleaseStages.new_ios_state.merge("stage" => "beta", "rc_tag" => "v1.0.1-rc1", "superseded_on" => "2026-10-05")
    add_version("1.0.1", "production", "ios" => superseded)

    promote_complete("1.0.0")
    promote_complete("1.0.1")

    assert issue_for("1.0.0")["closed"]
    assert issue_for("1.0.1")["closed"]
  end

  def test_record_production_marks_a_promotion_done_outside_the_sunday_step
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 25), apply: true, out: @out)
    promotion.record_production("1.1.0")
    state = state_of("1.1.0")
    assert_equal "production", state["stage"]
    assert_equal "2026-10-25", state["production_started_on"]
  end

  def test_record_production_for_an_unknown_version_says_so
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 25), apply: true, out: @out)
    promotion.record_production("9.9.9")
    assert_includes @out.string, "no release issue for 9.9.9"
  end

  def test_a_hand_broken_marker_skips_that_version_and_still_promotes_the_others
    add_version("1.0.0", "beta", "beta_done_on" => "2026-10-11")
    broken = @github.issues.find { |i| i["title"] == "Release 1.0.0" }
    broken["body"] = broken["body"].sub(/\}(\s*-->)/, ',}\\1')
    outcomes = run_on(SUNDAY_BETA)
    assert_nil outcome_for(outcomes, "1.0.0")
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
    assert_includes @out.string, "\"Release 1.0.0\" is not valid JSON"
  end

  def test_complete_on_a_hand_broken_marker_says_so_instead_of_crashing
    add_version("1.0.0", "production")
    broken = @github.issues.find { |i| i["title"] == "Release 1.0.0" }
    broken["body"] = broken["body"].sub(/\}(\s*-->)/, ',}\\1')
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 25), apply: true, out: @out)
    promotion.complete("1.0.0")
    assert_includes @out.string, "no readable marker; nothing to close"
    refute broken["closed"]
  end

  def test_an_unrecorded_merge_retries_only_the_promotion
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @git.heads.delete("1.1.0") # release.yml deleted the branch after the merge
    @github.merged_prs["1.1.0"] = 41
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :done, outcome.status
    assert_equal :play_retry, outcome.step
    refute_includes @github.calls.map(&:first), :merge
    refute_includes @github.calls.map(&:first), :open_release_pr
    assert_equal [[:production, 1_010_003]], @play.calls
    state = state_of("1.1.0")
    assert_equal "production", state["stage"]
    assert_equal 41, state["release_pr"]
  end

  # #1606: a retirement that lands after the run chose the version. The marker is read again before the merge, so a
  # retired version is neither merged into main nor promoted, and nothing is written to its (closed) issue.
  def retire_on_next_read(version, by)
    @github.foreign_write = lambda do |_github|
      issue = issue_for(version)
      issue["body"] = ReleaseStages.render(ReleaseStages.parse(issue["body"]).merge("stage" => "done", "retired_in" => by))
    end
  end

  def test_a_retirement_landing_after_selection_stops_the_sunday_merge_and_promotion
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    retire_on_next_read("1.1.0", "1.1.1")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :retired, outcome.status
    assert_equal :production, outcome.step
    refute_includes @github.calls.map(&:first), :open_release_pr
    refute_includes @github.calls.map(&:first), :merge
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_equal [], @play.calls
    state = state_of("1.1.0")
    assert_equal "done", state["stage"]
    assert_nil state["production_started_on"]
  end

  # An unrecorded merge is reconciled only after the marker is read again (#1622): a retirement that landed after the
  # run chose the version gets no merge record and no comment on its closed issue, and Play is not asked.
  def test_a_retirement_landing_before_the_unrecorded_merge_is_reconciled_writes_nothing
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @git.heads.delete("1.1.0")
    @github.merged_prs["1.1.0"] = 41
    retire_on_next_read("1.1.0", "1.1.1")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :retired, outcome.status
    assert_equal :play_retry, outcome.step
    refute_match(/nothing was merged/, outcome.reasons.first)
    assert_match(/promotion to production was refused/, outcome.reasons.first)
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_equal [], @play.calls
    state = state_of("1.1.0")
    assert_equal "done", state["stage"]
    assert_equal "1.1.1", state["retired_in"]
    assert_nil state["merged_on"]
    assert_nil state["release_pr"]
    assert_nil state["production_started_on"]
  end

  # A retirement that lands after that check but before the reconciliation's save reads the marker (the save's own fresh
  # read, the second read): the save refuses on what it read, so the retired issue gets no merge record and no comment,
  # and Play is not asked (#1622).
  def test_a_retirement_landing_during_the_reconciliation_record_writes_nothing_and_stops_play
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @git.heads.delete("1.1.0")
    @github.merged_prs["1.1.0"] = 41
    @github.foreign_write = ->(_github) { retire_on_next_read("1.1.0", "1.1.1") }
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :retired, outcome.status
    assert_equal :play_retry, outcome.step
    refute_match(/nothing was merged/, outcome.reasons.first)
    assert_match(/retired in 1\.1\.1; promotion to production was refused/, outcome.reasons.first)
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_equal [], @play.calls
    state = state_of("1.1.0")
    assert_equal "done", state["stage"]
    assert_nil state["merged_on"]
    assert_nil state["release_pr"]
    assert_nil state["production_started_on"]
  end

  # A marker that turns unreadable between the reconciliation's check and its save's fresh read: the save raises
  # MarkerConflict before any write, the version is held for the next run, Play is not asked, and the run goes on to
  # the next version instead of stopping (#1622).
  def test_a_marker_turning_unreadable_at_the_reconciliation_save_holds_and_the_run_goes_on
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    add_version("1.2.0", "internal")
    @git.heads.delete("1.1.0")
    @github.merged_prs["1.1.0"] = 41
    @github.foreign_write = lambda do |_github|
      @github.foreign_write = ->(_gh) { issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->" }
    end
    outcomes = run_on(Date.new(2026, 10, 25))
    outcome = outcome_for(outcomes, "1.1.0")
    assert_equal :held, outcome.status
    assert_equal :play_retry, outcome.step
    assert_match(/could not be confirmed on its release marker \(MarkerConflict\)/, outcome.reasons.first)
    assert_match(/promotion to production was refused/, outcome.reasons.first)
    refute_match(/nothing was/, outcome.reasons.first)
    number = issue_for("1.1.0")["number"]
    assert_empty(@github.calls.select { |c| %i[update_issue comment].include?(c.first) && c[1] == number })
    refute(@play.calls.any? { |c| c.first == :production })
    refute_nil outcome_for(outcomes, "1.2.0"), "a later version still gets its outcome"
  end

  # The save's refusal is opt-in: without `refuse` a save writes as before, and a live marker is not refused.
  def test_a_save_refuses_only_when_its_fresh_read_matches
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    issue = issue_for("1.1.0")
    state = ReleaseStages.parse(issue["body"]).merge("merged_on" => "2026-10-25")
    ReleaseStages.save(@github, issue, state, refuse: ->(fresh) { fresh["stage"] == "done" })
    assert_equal "2026-10-25", state_of("1.1.0")["merged_on"]
    retire_on_next_read("1.1.0", "1.1.1")
    later = ReleaseStages.parse(issue["body"]).merge("release_pr" => 41)
    error = assert_raises(ReleaseStages::SaveRefused) do
      ReleaseStages.save(@github, issue, later, refuse: ->(fresh) { fresh["stage"] == "done" })
    end
    assert_equal "1.1.1", error.fresh["retired_in"]
    assert_nil state_of("1.1.0")["release_pr"]
  end

  # The refusal right before Play follows this run's own merge, so its reason must not deny that merge (#1622).
  def test_a_retirement_landing_after_this_runs_merge_says_the_merge_stands
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    # First read: the check before the merge (live). Second: the merge record's save, where the retirement lands.
    @github.foreign_write = ->(_github) { retire_on_next_read("1.1.0", "1.1.1") }
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :retired, outcome.status
    assert_includes @github.calls.map(&:first), :merge
    assert_equal [], @play.calls
    reason = outcome.reasons.first
    refute_match(/nothing was merged/, reason)
    assert_match(/retired in 1\.1\.1; promotion to production was refused before Play was asked; the merge into main stands/, reason)
    # The merge record's save refuses on its own read (review on #1622): nothing is written to the retired issue.
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    state = state_of("1.1.0")
    assert_nil state["merged_on"]
    assert_nil state["release_pr"]
    assert_nil state["production_started_on"]
  end

  # All three branches carry the boundary's wording: retired, unreadable, and a read that raised.
  def test_each_refusal_branch_words_its_boundary
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    issue = issue_for("1.1.0")
    live = issue["body"]
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 25), apply: true, out: @out)
    reasons = lambda do |before|
      issue["body"] = live
      assert_nil promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      retire_on_next_read("1.1.0", "1.1.1")
      retired = promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      issue["body"] = "<!-- muviss-release: {broken -->"
      unreadable = promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      @github.foreign_write = ->(_github) { raise "boom" }
      raised = promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      assert_equal %i[retired held held], [retired, unreadable, raised].map(&:status)
      assert_match(/cannot be read again/, unreadable.reason)
      assert_match(/could not re-read/, raised.reason)
      [retired, unreadable, raised].map(&:reason)
    end
    reasons.call(:merge).each { |r| assert_match(/; nothing was merged or promoted\z/, r) }
    reasons.call(:play).each do |r|
      refute_match(/nothing was merged/, r)
      assert_match(/; promotion to production was refused before Play was asked; the merge into main stands\z/, r)
    end
  end

  # Fails closed: a marker that cannot be read again refuses the merge and the promotion, and holds without a write.
  def test_an_unreadable_marker_at_the_production_write_refuses_it
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @github.foreign_write = ->(_github) { issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->" }
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_match(/cannot be read again|could not re-read/, outcome.reasons.first)
    refute_includes @github.calls.map(&:first), :open_release_pr
    refute_includes @github.calls.map(&:first), :merge
    refute_includes @github.calls.map(&:first), :update_issue
    assert_equal [], @play.calls
  end

  # A live version still merges and promotes: the re-read refuses only a retirement.
  def test_the_production_write_rereads_the_marker_and_goes_ahead_for_a_live_version
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    assert_equal :done, outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0").status
    assert_equal [[:production, 1_010_003]], @play.calls
  end

  def test_an_unreadable_version_code_holds_before_play_is_asked
    @git.codes.delete("v1.1.0-rc3")
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons, "the versionCode of v1.1.0-rc3 could not be read"
    assert_equal [], @play.calls
  end

  def test_complete_twice_closes_once
    add_version("1.0.0", "production")
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 12), apply: true, out: @out)
    promotion.complete("1.0.0")
    promotion.complete("1.0.0")
    assert_equal 1, @github.calls.count { |c| c.first == :close_issue }
    assert_includes @out.string, "1.0.0 is already done"
  end

  def test_production_waits_while_the_beta_track_carries_another_build
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @play.beta_latest = 1_010_002 # an older candidate is still the beta build
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons, "the beta track's newest build is not v1.1.0-rc3 (versionCode 1010003): production promotes from beta"
    refute_includes @github.calls.map(&:first), :merge, "nothing is merged into main while Play could not follow (#349)"
    assert_equal "beta", state_of("1.1.0")["stage"]
  end

  def test_production_waits_when_the_beta_track_cannot_be_read
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @play.track_error = RuntimeError.new("Play is down")
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons, "the beta track could not be read"
    refute_includes @github.calls.map(&:first), :merge
  end

  # A candidate uploaded to beta by hand is never recorded as on beta (only the RC workflow records its track), so
  # the beta step asks Play first (#1572). When the track cannot be read it holds, and promotes nothing.
  def test_the_beta_step_holds_when_the_beta_track_cannot_be_read
    @github.issues.clear
    add_version("1.1.0", "internal")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @play.track_error = RuntimeError.new("not asked")
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :held, outcome.status
    assert_includes outcome.reasons, "the beta track could not be read"
    assert_empty @play.calls
    assert_equal "internal", state_of("1.1.0")["stage"]
  end

  # The owner's tracker case: a candidate already on Play beta (uploaded by hand, unrecorded) is recorded as done by the
  # Sunday step, with no second upload, and the next Sunday does not record it again.
  def test_a_candidate_already_on_beta_is_recorded_once_with_no_second_upload
    @github.issues.clear
    add_version("1.1.0", "internal")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @play.beta_latest = 1_010_003
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :done, outcome.status
    assert_empty @play.calls, "the beta track already carries this build: no second upload"
    state = state_of("1.1.0")
    assert_equal "beta", state["stage"]
    assert_equal SUNDAY_BETA.iso8601, state["beta_done_on"]
    assert(@github.calls.any? { |c| c.first == :comment && c.last.include?("already on open beta") })
    comments_before = @github.calls.count { |c| c.first == :comment }
    run_on(SUNDAY_BETA + 3) # midweek: the beta step is not due again, and production is not due until the next Sunday
    assert_empty @play.calls, "nothing is promoted or recorded again"
    assert_equal SUNDAY_BETA.iso8601, state_of("1.1.0")["beta_done_on"]
    assert_equal comments_before, @github.calls.count { |c| c.first == :comment }, "and says nothing new"
  end

  def test_the_sentry_release_name_is_the_one_the_app_reports
    @sentry.answer = nil
    run_on(SUNDAY_BETA)
    assert_equal ["com.codingpit.muviss@1.1.0+1010003"], @sentry.asked
  end

  # ---- the due rule on its own --------------------------------------------

  def test_due_step_for_each_stage
    internal = ReleaseStages.new_state("1.1.0", CUT)
    assert_nil ReleaseGates.due_step(internal, Date.new(2026, 10, 17))
    assert_equal :beta, ReleaseGates.due_step(internal, SUNDAY_BETA)
    beta = internal.merge("stage" => "beta", "beta_done_on" => "2026-10-18")
    assert_nil ReleaseGates.due_step(beta, Date.new(2026, 10, 24))
    assert_equal :production, ReleaseGates.due_step(beta, Date.new(2026, 10, 25))
    assert_nil ReleaseGates.due_step(internal.merge("stage" => "production"), Date.new(2027, 1, 1))
  end

  # #1231: the Play readers of a hand-edited date (ReleaseGates.due_step) and the run that holds on it.

  def test_an_impossible_beta_on_or_beta_done_on_is_not_due_and_does_not_raise
    internal = ReleaseStages.new_state("1.1.0", CUT).merge("stage" => "internal", "beta_on" => "2026-13-01")
    assert_nil ReleaseGates.due_step(internal, SUNDAY_BETA)
    beta = ReleaseStages.new_state("1.1.0", CUT).merge("stage" => "beta", "beta_done_on" => "2026-02-30")
    assert_nil ReleaseGates.due_step(beta, Date.new(2026, 12, 31))
  end

  def test_an_impossible_beta_on_holds_that_version_and_says_why_without_promoting_it
    @play.beta_latest = 1_000_000 # the beta track carries an older build, so the candidate is promoted
    add_version("1.0.0", "internal", "beta_on" => "2026-13-01")
    outcomes = run_on(SUNDAY_BETA)
    outcome = outcome_for(outcomes, "1.0.0")
    assert_equal :held, outcome.status
    assert_nil outcome.step
    assert_includes outcome.reasons.first, "beta_on \"2026-13-01\""
    assert_includes state_of("1.0.0")["holds"].first, "not a real YYYY-MM-DD"
    assert_equal "internal", state_of("1.0.0")["stage"]
    assert_equal [1_010_003], @play.calls # only 1.1.0 reached Play
  end

  def test_an_impossible_beta_done_on_holds_that_version_before_production_is_considered
    add_version("1.0.0", "beta", "beta_done_on" => "2026-13-01")
    outcomes = run_on(Date.new(2026, 12, 31))
    assert_equal :held, outcome_for(outcomes, "1.0.0").status
    assert_includes outcome_for(outcomes, "1.0.0").reasons.first, "beta_done_on"
    assert_equal "beta", state_of("1.0.0")["stage"]
  end

  # An iOS-only date is read by the iOS track, not by Play: a bad one must not hold the Play step.
  def test_an_impossible_ios_only_date_does_not_hold_play
    state = ReleaseStages.new_state("1.0.0", CUT).merge("stage" => "internal")
    state["ios"]["beta_done_on"] = "2026-02-30"
    state["ios"]["ramp"]["paused_on"] = "2026-13-01"
    @github.issues << { "number" => 200, "title" => ReleaseStages.title("1.0.0"), "body" => ReleaseStages.render(state) }
    add_rc("1.0.0", rc: 1, code: 1_000_001)
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.0.0")
    refute_includes outcome.reasons.join(" "), "not a real YYYY-MM-DD"
    refute_includes outcome.reasons.join(" "), "ios."
  end

  # ---- the Play track a candidate reached (#1519) --------------------------

  def promotion_for_tracks
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 18), apply: true, out: @out)
  end

  def track_for(version, branch_kind)
    promotion_for_tracks.rc_track(version, branch_kind)
  end

  def test_a_release_in_internal_stage_is_uploaded_to_internal
    @github.issues.clear
    add_version("1.1.0", "internal")
    assert_equal "internal", track_for("1.1.0", "release")
  end

  def test_a_release_in_beta_stage_is_uploaded_to_beta_for_its_fix
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    assert_equal "beta", track_for("1.1.0", "release")
  end

  def test_a_hotfix_is_not_uploaded_when_pushed
    @github.issues.clear
    add_version("1.1.0", "production")
    assert_equal "none", track_for("1.1.0", "hotfix")
  end

  def test_a_release_already_in_production_is_not_uploaded_when_pushed
    @github.issues.clear
    add_version("1.1.0", "production")
    assert_output(nil, /not uploaded to a track/) do
      assert_equal "none", track_for("1.1.0", "release")
    end
  end

  def test_a_version_with_no_release_issue_goes_to_internal
    @github.issues.clear
    assert_equal "internal", track_for("9.9.9", "release")
  end

  def test_record_track_writes_the_track_on_the_marker
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18")
    promotion_for_tracks.record_track("v1.1.0-rc4", "beta")
    assert_equal({ "tag" => "v1.1.0-rc4", "track" => "beta" }, state_of("1.1.0")["rc_track"])
  end

  def test_record_track_rejects_production_and_unknown_tracks
    assert_raises(ArgumentError) { promotion_for_tracks.record_track("v1.1.0-rc4", "production") }
    assert_raises(ArgumentError) { promotion_for_tracks.record_track("v1.1.0", "beta") }
  end

  def test_an_rc_recorded_on_beta_makes_the_internal_stage_beta_step_a_no_op
    @github.issues.clear
    add_version("1.1.0", "internal", "rc_track" => { "tag" => "v1.1.0-rc3", "track" => "beta" })
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :done, outcome.status
    refute(@play.calls.any? { |c| c.is_a?(Integer) }, "the candidate is not promoted to beta again")
    state = state_of("1.1.0")
    assert_equal "beta", state["stage"]
    assert_equal SUNDAY_BETA.iso8601, state["beta_done_on"]
    comments = @github.calls.select { |c| c.first == :comment }.map(&:last)
    assert(comments.any? { |text| text.include?("already on open beta") }, "the issue says so")
  end

  def test_a_recorded_track_for_an_older_candidate_is_ignored
    @play.beta_latest = 1_000_000 # the beta track carries an older build, so the candidate is promoted
    @github.issues.clear
    add_version("1.1.0", "internal", "rc_track" => { "tag" => "v1.1.0-rc2", "track" => "beta" })
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :done, outcome.status
    assert_includes @play.calls, 1_010_003, "rc3 was never on beta, so it is promoted"
  end

  def test_a_beta_fix_does_not_reset_the_beta_week
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18",
                "rc_track" => { "tag" => "v1.1.0-rc4", "track" => "beta" })
    add_rc("1.1.0", rc: 4, code: 1_010_004)
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :done, outcome.status
    assert_equal "2026-10-18", state_of("1.1.0")["beta_done_on"],
                 "a fix RC on beta is not a new beta step"
    assert_equal "2026-10-25", state_of("1.1.0")["production_on"], "production stays on the original beta week"
  end

  # ---- retire a version that never reached production (#1571) ---------------

  def retire(version, by, ios_never_built: false)
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 12, 15), apply: true, out: @out, ios: @ios)
                    .retire(version, by, ios_never_built: ios_never_built)
  end

  def test_a_beta_only_version_retires_with_a_truthful_close_and_leaves_the_live_set
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.9.0", "internal")
    retire("1.8.0", "1.9.0")
    issue = issue_for("1.8.0")
    assert issue["closed"], "the retired version's issue closes"
    state = ReleaseStages.parse(issue["body"])
    assert_equal "done", state["stage"]
    assert_equal "1.9.0", state["retired_in"]
    assert_equal [], state["holds"]
    closes = @github.calls.select { |kind, _n, _body| kind == :close_issue }.map(&:last)
    assert(closes.any? { |body| body.include?("retired without reaching production") && body.include?("its changes ship in 1.9.0") },
           "the close says it never shipped and where its changes ship")
    refute(closes.any? { |body| body.include?("superseded") }, "the close does not claim a production replacement")
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 12, 15), apply: true, out: @out)
    refute_includes promotion.send(:others_in_beta, "1.9.0"), "1.8.0", "1.9.0's beta hold no longer counts 1.8.0"
    refute_includes promotion.send(:live_records).map { |_, s| s["version"] }, "1.8.0", "the nightly set drops it"
  end

  def test_retire_refuses_a_version_that_reached_production
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    add_version("1.8.1", "internal")
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/superseded, not retired/, error.message)
    refute issue_for("1.8.0")["closed"], "nothing is closed on a refusal"
  end

  # The retire workflow's dry run (DRY_RUN=true): every check runs, and what it would do is printed. Nothing is saved or closed.
  def test_a_dry_run_retire_saves_and_closes_nothing_and_says_what_it_would_do
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.9.0", "internal")
    before = issue_for("1.8.0")["body"]
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry, today: Date.new(2026, 12, 15),
                         apply: false, out: @out, ios: @ios).retire("1.8.0", "1.9.0")
    assert_includes @out.string, "dry run: 1.8.0 would be retired in favour of 1.9.0"
    assert_equal before, issue_for("1.8.0")["body"], "the marker is not saved"
    refute issue_for("1.8.0")["closed"], "the issue is not closed"
    assert_empty @github.calls.select { |kind, *| %i[close_issue save].include?(kind) }, "no write reaches GitHub"
  end

  def test_a_dry_run_retire_still_refuses_what_an_apply_would_refuse
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    add_version("1.8.1", "internal")
    error = assert_raises(RuntimeError) do
      ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry, today: Date.new(2026, 12, 15),
                           apply: false, out: @out, ios: @ios).retire("1.8.0", "1.8.1")
    end
    assert_match(/superseded, not retired/, error.message)
  end

  # Retire review (#1572): an iOS-only override reaches production without a Play date, so the iOS track is checked too.
  def test_retire_refuses_a_version_whose_ios_track_has_begun_production
    @github.issues.clear
    add_version("1.8.0", "beta", "ios" => { "stage" => "production", "production_started_on" => "2026-12-06", "rc_tag" => "v1.8.0-rc1" })
    add_version("1.8.1", "internal")
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/iOS track has begun production/, error.message)
    refute issue_for("1.8.0")["closed"], "nothing is closed on a refusal"
  end

  def test_retire_refuses_a_version_whose_ios_track_is_still_in_flight
    @github.issues.clear
    add_version("1.8.0", "beta", "ios" => { "stage" => "beta", "rc_tag" => "v1.8.0-rc1" })
    add_version("1.8.1", "internal")
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/iOS track is still in flight/, error.message)
    refute issue_for("1.8.0")["closed"]
  end

  # The marker can lag Play: a promotion that succeeded with its marker save failing leaves the version in beta.
  # Root 1: a successful TestFlight upload whose marker save failed reads as an empty track. App Store Connect is asked
  # for the RC's build, so the track is not empty: it is refused, and nothing is ended.
  def test_retire_refuses_an_ios_track_whose_rc_is_on_testflight_without_a_record
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal" })
    add_version("1.8.1", "internal")
    add_rc("1.8.0", rc: 1, code: 1_080_001)
    @ios.listed = { 1_080_001 => true }
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/is on TestFlight but the iOS track has no record/, error.message)
    refute issue_for("1.8.0")["closed"]
    assert_equal "internal", ReleaseStages.ios_of(ReleaseStages.parse(issue_for("1.8.0")["body"]))["stage"]
  end

  # The confirmed-empty case: the RC is looked up in App Store Connect and is not there, so the dormant track retires.
  def test_retire_retires_an_ios_track_that_is_confirmed_empty_on_testflight
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal" })
    add_version("1.8.1", "internal")
    add_rc("1.8.0", rc: 1, code: 1_080_001)
    @ios.listed = {}
    retire("1.8.0", "1.8.1", ios_never_built: true)
    assert issue_for("1.8.0")["closed"]
    assert_equal [["1.8.0", 1_080_001]], @ios.checked
  end

  # ---- the RC set and the TestFlight answer (#1572 round 5) ----------------------------------------

  def stale_ios_track
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal" })
    add_version("1.8.1", "internal")
  end

  # The RC workflow pushed v1.8.0-rc1 and uploaded it, but its marker write failed: this checkout has no such tag.
  def test_retire_refuses_an_rc_only_origin_has_when_testflight_lists_no_build
    stale_ios_track
    @git.remote_by_version = { "1.8.0" => ["v1.8.0-rc1"] }
    @git.codes["v1.8.0-rc1"] = 1_080_001
    @ios.listed = {}
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/--ios-never-built/, error.message)
    refute issue_for("1.8.0")["closed"]
  end

  def test_retire_with_ios_never_built_retires_when_origin_has_an_rc_but_testflight_lists_none
    stale_ios_track
    @git.remote_by_version = { "1.8.0" => ["v1.8.0-rc1"] }
    @git.codes["v1.8.0-rc1"] = 1_080_001
    @ios.listed = {}
    retire("1.8.0", "1.8.1", ios_never_built: true)
    assert issue_for("1.8.0")["closed"]
  end

  def test_the_acknowledgement_never_retires_past_a_build_testflight_lists
    stale_ios_track
    @git.remote_by_version = { "1.8.0" => ["v1.8.0-rc1"] }
    @git.codes["v1.8.0-rc1"] = 1_080_001
    @ios.listed = { 1_080_001 => true }
    assert_raises(RuntimeError) { retire("1.8.0", "1.8.1", ios_never_built: true) }
    refute issue_for("1.8.0")["closed"]
  end

  def test_an_unreadable_origin_refuses_the_retirement_without_asking_testflight
    stale_ios_track
    @git.remote_error = "git ls-remote exited 128"
    @ios.listed = {}
    assert_raises(RuntimeError) { retire("1.8.0", "1.8.1", ios_never_built: true) }
    refute issue_for("1.8.0")["closed"]
    assert_empty @ios.checked
  end

  def test_a_version_with_no_rc_tag_anywhere_retires_without_asking_testflight
    stale_ios_track
    @ios.listed = {}
    retire("1.8.0", "1.8.1")
    assert issue_for("1.8.0")["closed"]
    assert_empty @ios.checked
  end

  # The adapter's own reading of git: local tags and origin's ls-remote lines, the peeled and non-RC names dropped.
  def test_retire_rc_tags_unions_local_and_origin_and_keeps_only_rc_names
    answers = {
      ["git", "tag", "-l", "v1.8.0-rc*"] => "v1.8.0-rc1\n",
      ["git", "ls-remote", "--tags", "origin", "refs/tags/v1.8.0-rc*"] =>
        "aaa\trefs/tags/v1.8.0-rc2\naaa\trefs/tags/v1.8.0-rc2^{}\naaa\trefs/tags/v1.8.0-rc2-beta\n" \
        "bbb\trefs/tags/v1.8.0-rc1\n",
    }
    shell = ReleasePromotionAdapters::Shell
    original = shell.method(:capture)
    shell.define_singleton_method(:capture) { |*cmd, **_options| answers.fetch(cmd) }
    assert_equal ["v1.8.0-rc1", "v1.8.0-rc2"], ReleasePromotionAdapters::Git.new.retire_rc_tags("1.8.0")
  ensure
    shell.define_singleton_method(:capture, original) if original
  end

  def test_retire_rc_tags_raises_when_origin_cannot_be_read
    shell = ReleasePromotionAdapters::Shell
    original = shell.method(:capture)
    shell.define_singleton_method(:capture) do |*cmd, **_options|
      raise "git exited 128" if cmd[1] == "ls-remote"

      "v1.8.0-rc1\n"
    end
    assert_raises(RuntimeError) { ReleasePromotionAdapters::Git.new.retire_rc_tags("1.8.0") }
  ensure
    shell.define_singleton_method(:capture, original) if original
  end

  # The real App Store Connect adapter over a scripted transport: /v1/apps answers one app, /v1/builds answers what each
  # test gives. No network and no key: the token source is a fixed string.
  class ScriptedAsc
    attr_reader :paths

    def initialize(builds_status:, builds_body:)
      @builds_status = builds_status
      @builds_body = builds_body
      @paths = []
    end

    def call(_method, uri, _token, _body)
      @paths << uri.path
      case uri.path
      when "/v1/apps" then [200, JSON.generate("data" => [{ "id" => "app1" }])]
      when "/v1/builds" then [@builds_status, @builds_body]
      else raise "unexpected #{uri.path}"
      end
    end
  end

  def stale_track_with_a_remote_rc
    stale_ios_track
    add_rc("1.8.0", rc: 1, code: 1_080_001)
  end

  def retire_against_asc(status:, body:, ios_never_built:)
    env = { "APP_STORE_CONNECT_KEY_ID" => "k", "APP_STORE_CONNECT_ISSUER_ID" => "i", "APP_STORE_CONNECT_KEY_P8" => "p" }
    ios = ReleasePromotionAdapters::AppStore.new(env, transport: ScriptedAsc.new(builds_status: status, builds_body: body),
                                                      token_source: -> { "token" })
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry, today: Date.new(2026, 12, 15),
                         apply: true, out: @out, ios: ios).retire("1.8.0", "1.8.1", ios_never_built: ios_never_built)
  end

  # A failed build-list lookup is never "no build", so the acknowledgement cannot retire past it (CodeRabbit, #1572 r6).
  def test_a_404_on_the_build_list_refuses_even_with_the_acknowledgement
    stale_track_with_a_remote_rc
    assert_raises(StandardError) { retire_against_asc(status: 404, body: "", ios_never_built: true) }
    refute issue_for("1.8.0")["closed"]
  end

  def test_a_503_on_the_build_list_refuses_even_with_the_acknowledgement
    stale_track_with_a_remote_rc
    assert_raises(StandardError) { retire_against_asc(status: 503, body: "", ios_never_built: true) }
    refute issue_for("1.8.0")["closed"]
  end

  def test_a_successful_empty_build_list_with_the_acknowledgement_retires
    stale_track_with_a_remote_rc
    retire_against_asc(status: 200, body: JSON.generate("data" => []), ios_never_built: true)
    assert issue_for("1.8.0")["closed"]
  end

  def test_a_successful_empty_build_list_without_the_acknowledgement_refuses
    stale_track_with_a_remote_rc
    assert_raises(RuntimeError) { retire_against_asc(status: 200, body: JSON.generate("data" => []), ios_never_built: false) }
    refute issue_for("1.8.0")["closed"]
  end

  def test_a_listed_build_refuses_with_the_acknowledgement
    stale_track_with_a_remote_rc
    listed = JSON.generate("data" => [{ "id" => "b1", "type" => "builds" }])
    assert_raises(RuntimeError) { retire_against_asc(status: 200, body: listed, ios_never_built: true) }
    refute issue_for("1.8.0")["closed"]
  end

  def test_a_200_without_a_data_list_is_a_failed_lookup_not_an_empty_one
    stale_track_with_a_remote_rc
    assert_raises(StandardError) { retire_against_asc(status: 200, body: "{}", ios_never_built: true) }
    refute issue_for("1.8.0")["closed"]
  end

  def test_a_strict_build_list_raises_on_a_404_where_the_ios_run_reads_none
    transport = ->(_method, uri, _token, _body) { uri.path == "/v1/builds" ? [404, ""] : [200, "{}"] }
    client = AppStoreConnect::Client.new(key_id: "k", issuer_id: "i", key_pem: "p", transport: transport, token_source: -> { "t" })
    error = assert_raises(AppStoreConnect::Error) { client.build_ids("app1", "1.8.0", 1_080_001) }
    assert_match(/HTTP 404/, error.message)
  end

  # The iOS run keeps the reading it has always had: a 404 on the build lookup is nil there, and the client's strict
  # read is only for retirement. Pinned so that changing one does not silently change the other.
  def test_the_ios_run_build_lookup_still_reads_a_404_as_no_build
    transport = ->(_method, uri, _token, _body) { uri.path == "/v1/builds" ? [404, ""] : [200, JSON.generate("data" => [{ "id" => "app1" }])] }
    client = AppStoreConnect::Client.new(key_id: "k", issuer_id: "i", key_pem: "p", transport: transport, token_source: -> { "t" })
    assert_nil client.build_id("app1", "1.8.0", 1_080_001)
  end

  # A second session's replacement written after ours is not closed under ours (CodeRabbit round 7, #1572). The write
  # has no precondition, so the marker is re-read after it, and the issue closes only with the recorded replacement.
  def test_a_replacement_another_session_recorded_after_ours_closes_nothing
    stale_ios_track
    original = ReleaseStages.method(:save)
    ReleaseStages.define_singleton_method(:save) do |github, issue, state|
      original.call(github, issue, state)
      marker = ReleaseStages.parse(issue["body"])
      marker["retired_in"] = "1.9.1"
      github.update_issue(issue["number"], ReleaseStages.render(marker))
    end
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/records "1\.9\.1" as its replacement, not 1\.8\.1/, error.message)
    refute issue_for("1.8.0")["closed"]
  ensure
    ReleaseStages.define_singleton_method(:save, original) if original
  end

  def promotion_for_test
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry, today: Date.new(2026, 12, 15),
                         apply: true, out: @out, ios: @ios)
  end

  # The RC workflow's question before a TestFlight upload: true only for a version whose iOS track retire ended.
  def test_ios_retired_is_true_only_once_retire_has_ended_the_ios_track
    stale_ios_track
    refute promotion_for_test.ios_retired_answer("1.8.0")
    retire("1.8.0", "1.8.1")
    assert promotion_for_test.ios_retired_answer("1.8.0")
  end

  def test_ios_retired_is_false_for_a_version_with_no_release_issue
    refute promotion_for_test.ios_retired_answer("9.9.9")
  end

  # An unreadable marker answers false, so the upload goes on as it did before the check (fail open, not a stall).
  def test_an_unreadable_marker_answers_false_so_the_upload_is_not_stalled
    @github.define_singleton_method(:release_issues) { raise "gh exited 1" }
    refute promotion_for_test.ios_retired_answer("1.8.0")
  end

  # Review on #1572, round 8. A version cut before the iOS track has no track, so the RC workflow's upload leaves no
  # marker: the TestFlight build is the only record. Retirement checks TestFlight for such a version too.
  def pre_ios_beta(version = "1.8.0")
    @github.issues.clear
    add_version(version, "beta", "beta_done_on" => "2026-12-06", "ios" => nil)
    add_version("1.8.1", "internal", "ios" => nil)
  end

  def test_retire_refuses_a_pre_ios_version_whose_build_testflight_lists
    pre_ios_beta
    @git.remote_by_version = { "1.8.0" => ["v1.8.0-rc1"] }
    @git.codes["v1.8.0-rc1"] = 1_080_001
    @ios.listed = { 1_080_001 => true }
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/is on TestFlight/, error.message)
    refute issue_for("1.8.0")["closed"], "nothing is closed on a refusal"
  end

  def test_retire_refuses_a_pre_ios_version_with_an_rc_and_no_build_unless_the_operator_says_ios_never_built
    pre_ios_beta
    @git.remote_by_version = { "1.8.0" => ["v1.8.0-rc1"] }
    @git.codes["v1.8.0-rc1"] = 1_080_001
    @ios.listed = {}
    assert_match(/--ios-never-built/, assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }.message)
    refute issue_for("1.8.0")["closed"]

    retire("1.8.0", "1.8.1", ios_never_built: true)
    assert issue_for("1.8.0")["closed"]
  end

  # The retirement of a pre-iOS version ends on the top-level marker only: no iOS track is created for it.
  def test_retire_of_a_pre_ios_version_creates_no_ios_track
    pre_ios_beta
    retire("1.8.0", "1.8.1")
    assert_nil ReleaseStages.ios_of(ReleaseStages.parse(issue_for("1.8.0")["body"]))
  end

  # The RC workflow's question for a pre-iOS version: its top-level retirement answers true, so the upload is skipped.
  def test_ios_retired_is_true_for_a_pre_ios_version_retire_ended
    pre_ios_beta
    refute promotion_for_test.ios_retired_answer("1.8.0")
    retire("1.8.0", "1.8.1")
    assert promotion_for_test.ios_retired_answer("1.8.0")
  end

  # The production job's question at the promote boundary: a retired version is refused, an active one is not.
  def test_retired_is_true_once_retire_has_ended_the_version
    pre_ios_beta
    refute promotion_for_test.retired?("1.8.0")
    retire("1.8.0", "1.8.1")
    assert promotion_for_test.retired?("1.8.0")
  end

  def test_retired_is_false_for_a_version_with_no_release_issue
    refute promotion_for_test.retired?("9.9.9")
  end

  # Fails closed: a marker that cannot be read is not answered false, because a retired version must not be promoted.
  def test_retired_raises_for_an_unreadable_marker_so_nothing_is_promoted
    @github.issues.clear
    @github.issues << { "number" => 9, "title" => ReleaseStages.title("1.8.0"), "body" => "<!-- muviss-release: {broken -->" }
    assert_raises(RuntimeError) { promotion_for_test.retired?("1.8.0") }
  end

  # A marker filed under 1.1.0's title but naming another version is held by the write gate and not read as retired.
  def test_a_marker_naming_another_version_is_held_at_both_boundaries_and_not_retired
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    issue = issue_for("1.1.0")
    issue["body"] = ReleaseStages.render(ReleaseStages.parse(issue["body"]).merge("version" => "9.9.9"))
    promotion = promotion_for_test
    %i[merge play].each do |before|
      refusal = promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      assert_equal :held, refusal.status
      assert_match(/names 9\.9\.9; /, refusal.reason)
    end
    assert_raises(RuntimeError) { promotion.retired?("1.1.0") }
  end

  # A done marker with no retired_in is what completion and supersede write, so `retired?` stays false for it. Only the
  # write gate holds it, and only because a live version never reaches that gate in this state.
  def test_a_done_marker_without_retirement_is_held_by_the_write_gate_only
    @github.issues.clear
    add_version("1.1.0", "done", "completed_on" => "2026-10-18")
    issue = issue_for("1.1.0")
    promotion = promotion_for_test
    %i[merge play].each do |before|
      refusal = promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      assert_equal :held, refusal.status
      assert_match(/is done without a retirement; /, refusal.reason)
    end
    refute promotion.retired?("1.1.0")
  end

  # A conflicting marker that lands during the reconciliation save's fresh read is refused there too, not only a
  # retirement (#1622): no merge record, no comment, and Play is not asked. The reason names the conflict.
  # The rewrite lands on the SECOND read: the first is the check before the save, which must see a live marker, so
  # only the save's own predicate can refuse (review on #1622).
  def rewrite_on_next_read(version, rewrite)
    @github.foreign_write = lambda do |_github|
      issue = issue_for(version)
      issue["body"] = ReleaseStages.render(rewrite.call(ReleaseStages.parse(issue["body"])))
    end
  end

  def reconciliation_refused_by(rewrite)
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @git.heads.delete("1.1.0")
    @github.merged_prs["1.1.0"] = 41
    @github.foreign_write = ->(_github) { rewrite_on_next_read("1.1.0", rewrite) }
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_equal [], @play.calls
    [outcome, state_of("1.1.0")]
  end

  def test_a_fresh_marker_naming_another_version_refuses_the_reconciliation_save
    outcome, state = reconciliation_refused_by(->(s) { s.merge("version" => "9.9.9") })
    assert_equal :held, outcome.status
    assert_equal :play_retry, outcome.step
    assert_match(/names 9\.9\.9; promotion to production was refused/, outcome.reasons.first)
    assert_nil state["merged_on"]
    assert_nil state["release_pr"]
  end

  def test_a_fresh_done_marker_without_retirement_refuses_the_reconciliation_save
    outcome, state = reconciliation_refused_by(->(s) { s.merge("stage" => "done", "completed_on" => "2026-10-24") })
    assert_equal :held, outcome.status
    assert_match(/is done without a retirement; promotion to production was refused/, outcome.reasons.first)
    assert_nil state["merged_on"]
    assert_nil state["release_pr"]
  end

  # The merge record after this run's own merge refuses every conflict on its save's read, not only a retirement
  # (review on #1622). The check before the merge reads a live marker; the conflict lands on the save's read.
  def merge_record_refused_by(rewrite)
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @github.foreign_write = ->(_github) { rewrite_on_next_read("1.1.0", rewrite) }
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_includes @github.calls.map(&:first), :merge
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_equal [], @play.calls
    assert_equal :production, outcome.step
    assert_match(/; promotion to production was refused before Play was asked; the merge into main stands\z/, outcome.reasons.first)
    state = state_of("1.1.0")
    assert_nil state["merged_on"]
    assert_nil state["release_pr"]
    [outcome, state]
  end

  def test_a_fresh_marker_naming_another_version_refuses_the_merge_record
    outcome, = merge_record_refused_by(->(s) { s.merge("version" => "9.9.9") })
    assert_equal :held, outcome.status
    assert_match(/names 9\.9\.9; /, outcome.reasons.first)
  end

  def test_a_fresh_done_marker_without_retirement_refuses_the_merge_record
    outcome, = merge_record_refused_by(->(s) { s.merge("stage" => "done", "completed_on" => "2026-10-24") })
    assert_equal :held, outcome.status
    assert_match(/is done without a retirement; /, outcome.reasons.first)
  end

  # A marker that turns unreadable at the merge record's save: held with the boundary's wording, Play is not asked, and
  # the run goes on to the next version instead of leaving `run` (#1622).
  def test_a_marker_turning_unreadable_at_the_merge_record_holds_and_the_run_goes_on
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    add_version("1.2.0", "internal")
    @github.foreign_write = lambda do |_github|
      @github.foreign_write = ->(_gh) { issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->" }
    end
    outcomes = run_on(Date.new(2026, 10, 25))
    outcome = outcome_for(outcomes, "1.1.0")
    assert_equal :held, outcome.status
    assert_match(/the merge of 1\.1\.0 could not be confirmed on its release marker \(MarkerConflict\)/, outcome.reasons.first)
    assert_match(/the merge into main stands/, outcome.reasons.first)
    number = issue_for("1.1.0")["number"]
    assert_empty(@github.calls.select { |c| %i[update_issue comment].include?(c.first) && c[1] == number })
    assert_equal [], @play.calls
    refute_nil outcome_for(outcomes, "1.2.0"), "a later version still gets its outcome"
  end

  # A conflict landing after Play took the promotion: the production record refuses on its save's read, no comment goes
  # to the issue, and the reason says Play has it (#1622).
  def test_a_conflict_landing_after_play_promoted_refuses_the_production_record
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    github = @github
    test = self
    @play.define_singleton_method(:promote_to_production) do |code|
      calls << [:production, code]
      test.retire_on_next_read("1.1.0", "1.1.1")
    end
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :retired, outcome.status
    assert_equal [[:production, 1_010_003]], @play.calls
    assert_match(/retired in 1\.1\.1; Play accepted the promotion to production; its record on the marker could not be confirmed/, outcome.reasons.first)
    assert outcome.unrecorded_play, "Play took the promotion: the run must fail loudly"
    comments = github.calls.select { |c| c.first == :comment }.map(&:last)
    assert_equal 1, comments.size, "only the merge record's comment"
    refute(comments.any? { |c| c.include?("from beta to production") })
    refute_match(/not promoted/, @out.string)
    assert_match(/1\.1\.0 promoted, record not confirmed: /, @out.string)
    state = state_of("1.1.0")
    assert_equal "done", state["stage"]
    assert_nil state["production_started_on"]
  end

  # A production record whose PATCH lands but whose read back never matches (another writer keeps changing the field):
  # write_marker raises MarkerConflict after writing, so the reason says the record could not be confirmed, never that
  # it is absent (review on #1622).
  def test_a_production_record_written_but_never_confirmed_says_unconfirmed
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    github = @github
    test = self
    keep_changing = lambda do |_gh|
      issue = test.issue_for("1.1.0")
      issue["body"] = ReleaseStages.render(ReleaseStages.parse(issue["body"]).merge("production_started_on" => "1999-01-01"))
      github.foreign_write = keep_changing
    end
    @play.define_singleton_method(:promote_to_production) do |code|
      calls << [:production, code]
      github.foreign_write = keep_changing
    end
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    @github.foreign_write = nil
    assert_equal :held, outcome.status
    assert_equal [[:production, 1_010_003]], @play.calls
    reason = outcome.reasons.first
    assert_match(/the production promotion of 1\.1\.0 could not be confirmed on its release marker \(MarkerConflict\)/, reason)
    assert_match(/Play accepted the promotion to production; its record on the marker could not be confirmed\z/, reason)
    refute_match(/not recorded|was not written|nothing was/, reason)
    assert_operator @github.calls.count { |c| c.first == :update_issue }, :>=, 2, "the merge record and at least one production PATCH landed"
    assert_match(/1\.1\.0 promoted, record not confirmed: /, @out.string)
  end

  # ---- the beta reservation across one run (review on #1622) -----------------
  # The run goes on after a version fails, so the beta track stays reserved for a version this run selected on beta (or
  # put on beta) until Play takes it to production or a retirement refuses it, whatever its marker reads by then.

  # `beta_latest` is the build on the beta track, so the candidates below it are really promoted (not "already there").
  def beta_candidate(version, code, beta_latest: 1_010_003)
    add_version(version, "internal")
    add_rc(version, rc: 1, code: code)
    @play.beta_latest = beta_latest
  end

  def beta_promotions
    @play.calls.select { |c| c.is_a?(Integer) }
  end

  def retire_now(version, by)
    issue = issue_for(version)
    issue["body"] = ReleaseStages.render(ReleaseStages.parse(issue["body"]).merge("stage" => "done", "retired_in" => by))
  end

  # #1644: the beta step asks the marker before Play, as the production steps do. A retirement that landed after the run
  # chose the version is not promoted to open beta, and nothing is recorded as promoted.
  def test_a_version_retired_before_its_beta_step_is_not_promoted_to_open_beta
    @github.issues.clear
    beta_candidate("1.1.0", 1_010_001, beta_latest: 1_000_000)
    @github.foreign_write = ->(_gh) { retire_now("1.1.0", "1.1.1") }
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal %i[beta retired], [outcome.step, outcome.status]
    assert_match(/retired in 1\.1\.1; nothing was promoted to open beta or recorded as promoted/, outcome.reasons.first)
    assert_equal [], beta_promotions
    assert_nil state_of("1.1.0")["beta_done_on"]
    refute(@github.calls.any? { |c| c.first == :comment }, "no comment on a retired issue")
    refute outcome.unrecorded_play, "Play was never asked, so there is no unrecorded change"
  end

  # #1644: the beta record has the production record's predicate on its save. A retirement that lands after Play took the
  # candidate to open beta refuses the record, says Play has it, and the run is flagged.
  def test_a_retirement_landing_after_play_promoted_to_beta_refuses_the_beta_record
    @github.issues.clear
    beta_candidate("1.1.0", 1_010_001, beta_latest: 1_000_000)
    test = self
    @play.define_singleton_method(:promote_to_beta) do |code|
      calls << code
      test.retire_on_next_read("1.1.0", "1.1.1")
    end
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :retired, outcome.status
    assert_match(/retired in 1\.1\.1; Play accepted the promotion to open beta; its record on the marker could not be confirmed/, outcome.reasons.first)
    assert_equal [1_010_001], beta_promotions
    refute(@github.calls.any? { |c| c.first == :comment && c.last.include?("to open beta") }, "no beta comment on the issue")
    assert outcome.unrecorded_play, "Play took the candidate, so the run must fail loudly"
  end

  # #1644 and #1642: an unconfirmed beta record, after Play accepted the beta promotion, keeps the beta track reserved for
  # the rest of the run (the version is on beta), and the run is flagged, not passed off as a clean hold.
  def test_an_unconfirmed_beta_record_keeps_the_track_reserved_and_flags_the_run
    @github.issues.clear
    beta_candidate("1.1.0", 1_010_001, beta_latest: 1_000_000)
    beta_candidate("1.2.0", 1_020_001)
    test = self
    @play.define_singleton_method(:promote_to_beta) do |code|
      calls << code
      test.issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->"
    end
    outcomes = run_on(SUNDAY_BETA)
    first = outcome_for(outcomes, "1.1.0")
    assert_equal %i[beta held], [first.step, first.status]
    assert_match(/Play accepted the promotion to open beta; its record on the marker could not be confirmed/, first.reasons.first)
    assert first.unrecorded_play
    later = outcome_for(outcomes, "1.2.0")
    assert_equal %i[beta held], [later.step, later.status]
    assert_includes later.reasons, "1.1.0 is still on the beta track; it moves to production first"
    assert_equal [1_010_001], beta_promotions, "1.2.0 is not promoted to beta in the same run"
    assert ReleasePromotion.unrecorded_play?(outcomes)
  end

  # ---- #1646: one bad version, or one failed request, does not stop the others -----------------------------------------

  # A version no sort can order used to raise before any version had its turn.
  def test_an_invalid_marker_version_is_held_and_the_others_have_their_turn
    ["not-a-version", nil, 7, "1.0"].each do |bad|
      setup
      add_version("1.0.0", "internal", "version" => bad)
      outcomes = run_on(SUNDAY_BETA)
      assert_equal :held, outcome_for(outcomes, "1.0.0").status, bad.inspect
      assert_equal :done, outcome_for(outcomes, "1.1.0").status, bad.inspect
      number = issue_for("1.0.0")["number"]
      assert_empty(@github.calls.select { |c| %i[update_issue comment].include?(c.first) && c[1] == number })
    end
  end

  # Title and marker agree, and neither is a version.
  def test_a_title_and_marker_that_agree_on_an_invalid_version_are_held
    add_version("next", "internal")
    outcomes = run_on(SUNDAY_BETA)
    assert_match(/version that is not X\.Y\.Z/, outcome_for(outcomes, "next").reasons.first)
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
  end

  # The beta track is reserved under the version the issue is for, whatever its marker names.
  def test_an_invalid_marker_version_on_beta_keeps_the_track_reserved
    [nil, "1.1.0"].each do |named|
      setup
      add_version("1.0.0", "beta", "version" => named, "beta_done_on" => "2026-10-18")
      later = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
      assert_equal :held, later.status, named.inspect
      assert_includes later.reasons, "1.0.0 is still on the beta track; it moves to production first"
    end
  end

  # Play took 1.1.0 to production and its record never landed, so its marker still reads beta: it is off the beta track.
  def test_a_version_play_took_to_production_does_not_hold_beta_through_a_stale_marker
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    github = @github
    @play.define_singleton_method(:promote_to_production) do |code|
      calls << [:production, code]
      github.fail_once(:update_issue)
    end
    outcomes = run_on(Date.new(2026, 10, 25))
    first = outcome_for(outcomes, "1.1.0")
    assert_equal "beta", state_of("1.1.0")["stage"]
    assert_equal :held, first.status
    assert first.unrecorded_play
    assert_match(/Play accepted the promotion to production/, first.reasons.first)
    assert_equal :done, outcome_for(outcomes, "1.2.0").status
    assert_equal [1_020_001], beta_promotions
  end

  # A candidate that was already on beta holds the track too when its record is refused, although this run never asked Play.
  def test_a_candidate_already_on_beta_keeps_the_track_when_its_record_is_refused
    @github.issues.clear
    beta_candidate("1.1.0", 1_010_001)
    issue = issue_for("1.1.0")
    issue["body"] = ReleaseStages.render(ReleaseStages.parse(issue["body"]).merge("rc_track" => { "tag" => "v1.1.0-rc1", "track" => "beta" }))
    beta_candidate("1.2.0", 1_020_001)
    # The first read is the check before Play; the hand edit lands on the record's own read.
    @github.foreign_write = lambda do |_github|
      rewrite_on_next_read("1.1.0", ->(st) { st.merge("version" => "9.9.9") })
    end
    outcomes = run_on(SUNDAY_BETA)
    assert_equal :held, outcome_for(outcomes, "1.1.0").status
    later = outcome_for(outcomes, "1.2.0")
    assert_equal :held, later.status
    assert_includes later.reasons, "1.1.0 is still on the beta track; it moves to production first"
    assert_empty beta_promotions
  end

  # The marker is saved, so the step is recorded: a lost comment is a warning, not a failed step.
  def test_a_failed_comment_after_a_saved_record_does_not_stop_the_run
    beta_candidate("1.2.0", 1_020_001)
    @github.fail_once(:comment, ReleasePromotionAdapters::Shell::Failed.new("gh exited 1", "HTTP 502"))
    outcomes = run_on(SUNDAY_BETA)
    assert_equal :done, outcome_for(outcomes, "1.1.0").status
    assert_equal "beta", state_of("1.1.0")["stage"]
    assert_match(/::warning::1\.1\.0: the marker was saved, but its comment could not be posted/, @out.string)
    assert outcome_for(outcomes, "1.2.0"), "the later version has its turn"
    refute ReleasePromotion.failed?(outcomes)
  end

  # A request that fails before Play is asked: that version is held, the next has its turn, the run is red, and nothing
  # says Play took a promotion.
  def test_an_ordinary_failure_before_play_holds_that_version_only_and_fails_the_run
    beta_candidate("1.2.0", 1_020_001)
    @git.codes.delete("v1.1.0-rc3") # 1.1.0 is held on a gate, and the hold's save fails
    @github.fail_once(:update_issue, ReleasePromotionAdapters::Shell::Failed.new("gh exited 1", "HTTP 502"))
    outcomes = run_on(SUNDAY_BETA)
    first = outcome_for(outcomes, "1.1.0")
    assert_equal :held, first.status
    assert_match(/HTTP 502/, first.reasons.first)
    refute first.unrecorded_play
    assert ReleasePromotion.failed?(outcomes)
    refute ReleasePromotion.unrecorded_play?(outcomes)
    assert_equal :done, outcome_for(outcomes, "1.2.0").status, "1.1.0 never reached beta, so it reserves nothing"
  end

  def test_the_reason_of_an_unexpected_failure_carries_no_exception_message
    @git.codes.delete("v1.1.0-rc3")
    @github.fail_once(:update_issue, RuntimeError.new("https://example.test/?key=secret"))
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    refute_includes outcome.reasons.join + @out.string, "secret"
  end

  # ---- #1641: a beta release whose marker was already unreadable when the run started ----------------------------------

  def unreadable_issue(version, body = "<!-- muviss-release: {broken -->", state: "open")
    @github.issues << { "number" => 300, "title" => "Release #{version}", "body" => body, "state" => state }
  end

  def test_an_unreadable_marker_holds_the_beta_step_while_play_has_its_build_on_beta
    unknown_stage = ReleaseStages.render(ReleaseStages.new_state("1.0.0", CUT).merge("stage" => "Beta"))
    ["<!-- muviss-release: {broken -->", "no marker", unknown_stage].each do |body|
      setup
      unreadable_issue("1.0.0", body)
      @play.newest_codes = { "beta" => 1_000_002, "production" => 990_001 }
      @play.beta_latest = 1_000_002
      outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
      assert_equal :held, outcome.status, body
      assert_match(/release marker of 1\.0\.0 cannot be read, and Play has its build 1000002 on the beta track/, outcome.reasons.join)
      assert_empty beta_promotions
    end
  end

  def test_an_unreadable_marker_holds_nothing_once_play_shows_the_track_is_not_its
    [{ "beta" => 990_002 }, { "beta" => 1_000_002, "production" => 1_000_002 }, {}].each do |codes|
      setup
      unreadable_issue("1.0.0")
      @play.newest_codes = codes
      assert_equal :done, outcome_for(run_on(SUNDAY_BETA), "1.1.0").status, codes.inspect
    end
  end

  def test_an_unreadable_marker_holds_the_beta_step_when_play_cannot_be_read
    unreadable_issue("1.0.0")
    @play.newest_error = RuntimeError.new("fastlane exited 1")
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :held, outcome.status
    assert_match(/1\.0\.0 cannot be read, and Play could not say/, outcome.reasons.join)
  end

  # Every release issue ever made is listed, so a closed one with an old body, and an issue that is no release, are not asked about.
  def test_a_closed_or_unrelated_issue_without_a_marker_never_asks_play
    unreadable_issue("1.0.0", state: "closed")
    unreadable_issue("notes")
    @play.newest_error = RuntimeError.new("not asked")
    assert_equal :done, outcome_for(run_on(SUNDAY_BETA), "1.1.0").status
  end

  # #1642: a run is red when a Play change could not be recorded, whatever else it did; a refusal before Play is not.
  def test_the_run_is_flagged_only_for_a_play_change_that_could_not_be_recorded
    flagged = ReleasePromotion::Outcome.new("1.1.0", :production, :retired, ["x"], true)
    clean = ReleasePromotion::Outcome.new("1.1.0", :beta, :held, ["x"], false)
    untouched = ReleasePromotion::Outcome.new("1.1.0", :beta, :held, ["x"])
    assert ReleasePromotion.unrecorded_play?([clean, flagged])
    refute ReleasePromotion.unrecorded_play?([clean, untouched])
    refute ReleasePromotion.unrecorded_play?([])
  end

  # 1.1.0 is on beta and its unrecorded merge cannot be confirmed (the marker turns unreadable): 1.2.0 must not take the
  # beta track in the same run, although 1.1.0's marker no longer reads beta.
  def test_an_unconfirmed_reconciliation_keeps_the_beta_track_reserved
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    @git.heads.delete("1.1.0")
    @github.merged_prs["1.1.0"] = 41
    @github.foreign_write = lambda do |_github|
      @github.foreign_write = ->(_gh) { issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->" }
    end
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :held, outcome_for(outcomes, "1.1.0").status
    later = outcome_for(outcomes, "1.2.0")
    assert_equal :held, later.status
    assert_equal :beta, later.step
    assert_includes later.reasons, "1.1.0 is still on the beta track; it moves to production first"
    assert_equal [], beta_promotions
  end

  # 1.1.0's beta promotion is accepted by Play but its record cannot be confirmed: 1.2.0's beta step in the same run is
  # held, naming 1.1.0, instead of replacing it on the beta track.
  def test_an_unconfirmed_beta_record_holds_later_beta_steps_in_the_run
    beta_candidate("1.2.0", 1_020_001, beta_latest: 1_000_000)
    # The first read is the retirement check before Play; the break lands on the record's own save, after Play took it (#1644).
    @github.foreign_write = lambda do |_github|
      @github.foreign_write = ->(_gh) { issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->" }
    end
    outcomes = run_on(SUNDAY_BETA)
    first = outcome_for(outcomes, "1.1.0")
    assert_equal [:beta, :held], [first.step, first.status]
    later = outcome_for(outcomes, "1.2.0")
    assert_equal [:beta, :held], [later.step, later.status]
    assert_includes later.reasons, "1.1.0 is still on the beta track; it moves to production first"
    assert_equal [1_010_003], beta_promotions
  end

  # Released by Play taking the version to production even when that record is refused: the later beta step goes on.
  def test_a_production_promotion_with_an_unconfirmed_record_frees_the_beta_track
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    test = self
    @play.define_singleton_method(:promote_to_production) do |code|
      calls << [:production, code]
      test.retire_on_next_read("1.1.0", "1.1.1")
    end
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :retired, outcome_for(outcomes, "1.1.0").status
    assert_equal :done, outcome_for(outcomes, "1.2.0").status
    assert_equal [1_020_001], beta_promotions
  end

  # Released by a retirement refusing the version before anything moved: the later beta step goes on.
  def test_a_retirement_refusal_frees_the_beta_track
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    retire_on_next_read("1.1.0", "1.1.1")
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :retired, outcome_for(outcomes, "1.1.0").status
    assert_equal :done, outcome_for(outcomes, "1.2.0").status
    assert_equal [1_020_001], beta_promotions
  end

  # The same for an unrecorded merge whose reconciliation a retirement refuses, at the check or at the save's own read.
  def test_a_retirement_refusing_the_reconciliation_frees_the_beta_track
    [->(t) { t.retire_on_next_read("1.1.0", "1.1.1") },
     ->(t) { t.instance_variable_get(:@github).foreign_write = ->(_gh) { t.retire_on_next_read("1.1.0", "1.1.1") } }].each do |retire|
      setup
      @github.issues.clear
      add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
      add_rc("1.1.0", rc: 3, code: 1_010_003)
      beta_candidate("1.2.0", 1_020_001)
      @git.heads.delete("1.1.0")
      @github.merged_prs["1.1.0"] = 41
      retire.call(self)
      outcomes = run_on(Date.new(2026, 10, 25))
      assert_equal :retired, outcome_for(outcomes, "1.1.0").status
      assert_equal :done, outcome_for(outcomes, "1.2.0").status
      assert_equal [1_020_001], beta_promotions
    end
  end

  # This run merged 1.1.0, then its merge record could not be confirmed (held, Play not asked): 1.1.0 keeps the beta
  # track, and 1.2.0's beta step is held although 1.1.0's marker no longer reads beta.
  def test_an_unconfirmed_merge_record_keeps_the_beta_track_reserved
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    @github.foreign_write = lambda do |_github|
      @github.foreign_write = ->(_gh) { issue_for("1.1.0")["body"] = "<!-- muviss-release: {broken -->" }
    end
    outcomes = run_on(Date.new(2026, 10, 25))
    first = outcome_for(outcomes, "1.1.0")
    assert_equal [:production, :held], [first.step, first.status]
    assert_includes @github.calls.map(&:first), :merge
    later = outcome_for(outcomes, "1.2.0")
    assert_equal [:beta, :held], [later.step, later.status]
    assert_includes later.reasons, "1.1.0 is still on the beta track; it moves to production first"
    assert_equal [], @play.calls
  end

  # A production step that holds on its gates keeps the reservation (its marker still reads beta, too).
  def test_a_held_production_step_keeps_the_beta_track_reserved
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    @git.codes.delete("v1.1.0-rc3")
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :held, outcome_for(outcomes, "1.1.0").status
    assert_equal :held, outcome_for(outcomes, "1.2.0").status
    assert_equal [], beta_promotions
  end

  # A beta version held on its gates whose hold save reads its own retirement releases the beta track: the later beta
  # step goes on in the same run (review on #1622).
  def test_a_retirement_met_by_a_hold_save_frees_the_beta_track
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    @git.codes.delete("v1.1.0-rc3")
    retire_on_next_read("1.1.0", "1.1.1")
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :retired, outcome_for(outcomes, "1.1.0").status
    assert_equal :done, outcome_for(outcomes, "1.2.0").status
    assert_equal [1_020_001], beta_promotions
  end

  # A conflict that is not this version's retirement, met by the same hold save, keeps the reservation.
  def test_a_conflict_met_by_a_hold_save_keeps_the_beta_track_reserved
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    @git.codes.delete("v1.1.0-rc3")
    rewrite_on_next_read("1.1.0", ->(st) { st.merge("version" => "9.9.9", "stage" => "done", "retired_in" => "9.9.10") })
    outcomes = run_on(Date.new(2026, 10, 25))
    assert_equal :held, outcome_for(outcomes, "1.1.0").status
    later = outcome_for(outcomes, "1.2.0")
    assert_equal [:beta, :held], [later.step, later.status]
    assert_includes later.reasons, "1.1.0 is still on the beta track; it moves to production first"
    assert_equal [], beta_promotions
  end

  # Identity before classification: a fresh marker that names another version and records that version's retirement is
  # not 1.1.0's retirement. The write gate holds it as :another_version and 1.1.0 keeps the beta track.
  def test_a_retirement_on_a_marker_naming_another_version_keeps_the_beta_track_reserved
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    beta_candidate("1.2.0", 1_020_001)
    rewrite_on_next_read("1.1.0", ->(st) { st.merge("version" => "9.9.9", "stage" => "done", "retired_in" => "9.9.10") })
    outcomes = run_on(Date.new(2026, 10, 25))
    first = outcome_for(outcomes, "1.1.0")
    assert_equal :held, first.status
    assert_match(/the release marker of 1\.1\.0 names 9\.9\.9; nothing was merged or promoted/, first.reasons.first)
    assert_equal :held, outcome_for(outcomes, "1.2.0").status
    assert_equal [], @play.calls
    refute_includes @github.calls.map(&:first), :merge
  end

  def test_marker_conflict_checks_identity_and_stage_before_retirement
    promotion = promotion_for_test
    retired = { "version" => "1.1.0", "stage" => "done", "retired_in" => "1.1.1" }
    assert_equal :retired, promotion.send(:marker_conflict, retired, "1.1.0")
    assert_equal :another_version, promotion.send(:marker_conflict, retired.merge("version" => "9.9.9"), "1.1.0")
    assert_equal :unknown_stage, promotion.send(:marker_conflict, retired.merge("stage" => "Done"), "1.1.0")
    assert_equal :unknown_stage, promotion.send(:marker_conflict, retired.merge("stage" => nil), "1.1.0")
    assert_nil promotion.send(:marker_conflict, { "version" => "1.1.0", "stage" => "beta" }, "1.1.0")
  end

  # A retired marker with a stage no writer produces ("Done") fails closed: `retired?` raises (the promote step stops),
  # and the Sunday write gate holds it, naming the stage, instead of reading it as live.
  def test_an_unknown_stage_fails_closed_at_both_gates
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3")
    issue = issue_for("1.1.0")
    issue["body"] = ReleaseStages.render(ReleaseStages.parse(issue["body"]).merge("stage" => "Done", "retired_in" => "1.1.1"))
    promotion = promotion_for_test
    error = assert_raises(RuntimeError) { promotion.retired?("1.1.0") }
    assert_match(/has no known stage \("Done"\); nothing is promoted/, error.message)
    %i[merge play].each do |before|
      refusal = promotion.send(:retirement_refusal, issue, "1.1.0", before: before)
      assert_equal :held, refusal.status
      assert_match(/has no known stage \("Done"\); /, refusal.reason)
    end
  end

  # A marker under 1.1.0's title naming another version is held at selection: nothing is written to it.
  def test_a_marker_naming_another_version_at_selection_is_held_without_a_write
    @github.issues.clear
    add_version("1.1.0", "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc3", "version" => "1.1.5")
    add_rc("1.1.5", rc: 3, code: 1_010_003)
    @git.codes.delete("v1.1.5-rc3") # a gate hold would otherwise be written onto the wrong issue
    outcome = outcome_for(run_on(Date.new(2026, 10, 25)), "1.1.0")
    assert_equal :held, outcome.status
    assert_match(/the release marker of 1\.1\.0 names 1\.1\.5; nothing was promoted or recorded/, outcome.reasons.first)
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_equal [], @play.calls
  end

  # A hold whose save reads a retirement writes nothing and posts no comment (#1622); the outcome reports the retirement.
  def test_a_retirement_landing_at_a_hold_save_writes_nothing
    @git.codes.delete("v1.1.0-rc3")
    retire_on_next_read("1.1.0", "1.1.1")
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :retired, outcome.status
    assert_equal ["1.1.0 was retired in 1.1.1"], outcome.reasons
    number = issue_for("1.1.0")["number"]
    assert_empty(@github.calls.select { |c| %i[update_issue comment].include?(c.first) && c[1] == number })
    assert_match(/1\.1\.0 hold not confirmed: 1\.1\.0 was retired in 1\.1\.1/, @out.string)
    assert_nil state_of("1.1.0")["holds"]&.first
  end

  # The manual path's record refuses a conflict landing after it read the marker: no record, no comment, a warning.
  def test_record_production_refuses_a_conflict_on_its_save_read
    retire_on_next_read("1.1.0", "1.1.1")
    promotion = ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                                     today: Date.new(2026, 10, 25), apply: true, out: @out)
    promotion.record_production("1.1.0")
    refute_includes @github.calls.map(&:first), :update_issue
    refute_includes @github.calls.map(&:first), :comment
    assert_nil state_of("1.1.0")["production_started_on"]
    assert_match(/::warning::1\.1\.0 was retired in 1\.1\.1; Play accepted the promotion to production; its record on the marker could not be confirmed/, @out.string)
  end

  # An unreadable App Store Connect answer refuses: the track is never called empty on a guess.
  def test_retire_refuses_when_testflight_cannot_be_read
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal" })
    add_version("1.8.1", "internal")
    add_rc("1.8.0", rc: 1, code: 1_080_001)
    @ios.error = RuntimeError.new("App Store Connect is unreachable")
    assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    refute issue_for("1.8.0")["closed"]
  end

  # Root 2: an RC upload that records its marker while the retire is deciding. The check saw no upload (the read came
  # before the record), so the fresh re-read before the save is what refuses; DONE is not written over the upload.
  def test_a_testflight_record_landing_between_the_check_and_the_save_refuses_the_retirement
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal" })
    add_version("1.8.1", "internal")
    add_rc("1.8.0", rc: 1, code: 1_080_001)
    @ios.listed = {}
    @ios.on_check = lambda do
      issue = issue_for("1.8.0")
      state = ReleaseStages.parse(issue["body"])
      state["ios"] = state["ios"].merge("testflight_rc" => "v1.8.0-rc1")
      issue["body"] = ReleaseStages.render(state)
    end
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1", ios_never_built: true) }
    assert_match(/took an upload while it was being retired/, error.message)
    refute issue_for("1.8.0")["closed"]
    ios = ReleaseStages.ios_of(ReleaseStages.parse(issue_for("1.8.0")["body"]))
    assert_equal "v1.8.0-rc1", ios["testflight_rc"]
    refute_equal ReleaseStages::DONE, ios["stage"]
  end

  def test_retire_refuses_a_version_whose_code_is_on_production_even_though_its_marker_says_beta
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.8.1", "internal")
    @play.newest_codes = { "production" => 1_080_002 }
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/on production or behind it/, error.message)
    refute issue_for("1.8.0")["closed"]
  end

  def test_retire_refuses_a_version_that_a_later_release_has_already_passed_on_production
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.8.1", "internal")
    @play.newest_codes = { "production" => 1_090_001 }
    assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    refute issue_for("1.8.0")["closed"]
  end

  def test_retire_fails_closed_when_production_cannot_be_read
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.8.1", "internal")
    @play.newest_error = RuntimeError.new("the production track's newest versionCode could not be read")
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/could not be read/, error.message)
    refute issue_for("1.8.0")["closed"]
  end

  # An empty production track (no release has reached production yet) is a confirmed 0, not an unreadable answer.
  def test_retire_proceeds_when_production_has_no_release_yet
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.8.1", "internal")
    retire("1.8.0", "1.8.1")
    assert issue_for("1.8.0")["closed"]
  end

  def test_newest_reads_an_empty_track_as_zero_and_refuses_unreadable_output
    assert_equal 0, ReleasePromotionAdapters::Play.parse_newest("production", "0\n")
    assert_equal 1_090_001, ReleasePromotionAdapters::Play.parse_newest("production", "1090001")
    ["", "  ", "12abc", "n/a"].each do |text|
      assert_raises(RuntimeError, text.inspect) { ReleasePromotionAdapters::Play.parse_newest("production", text) }
    end
  end

  # A retirement saved while production was behind the version, whose close then failed. Production later moves past
  # the version (1.9.0 reached production); the rerun must still finish the close, not refuse on production.
  def test_a_recorded_retirement_finishes_closing_after_production_moves_past_it
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.9.0", "internal")
    @play.newest_codes = { "production" => 1_070_103 }
    @github.fail_once(:close_issue)
    assert_raises(RuntimeError) { retire("1.8.0", "1.9.0") }
    refute issue_for("1.8.0")["closed"]
    @play.newest_codes = { "production" => 1_090_001 }
    retire("1.8.0", "1.9.0")
    assert issue_for("1.8.0")["closed"]
  end

  # The sequence from review of #1572 (round 10): the close fails after the save, the recorded replacement then retires
  # into a newer release, and the rerun names either the recorded replacement or that release. Both must close the issue,
  # and the marker must stay coherent: it keeps the replacement it recorded, which the newer release succeeds.
  def retire_then_replacement_retires
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.9.0", "internal")
    add_version("1.10.0", "internal")
    @play.newest_codes = { "production" => 1_070_103 }
    @github.fail_once(:close_issue)
    assert_raises(RuntimeError) { retire("1.8.0", "1.9.0") }
    refute issue_for("1.8.0")["closed"], "the first close failed"
    retire("1.9.0", "1.10.0")
    assert_equal "1.9.0", state_of("1.8.0")["retired_in"]
  end

  def test_a_failed_close_is_finished_when_retried_with_the_recorded_replacement_after_it_retires
    retire_then_replacement_retires
    retire("1.8.0", "1.9.0")
    assert issue_for("1.8.0")["closed"], "the retry with the recorded replacement closes the issue"
    assert_equal "1.9.0", state_of("1.8.0")["retired_in"], "the marker keeps the replacement it recorded"
    assert_equal "done", state_of("1.8.0")["stage"]
  end

  def test_a_failed_close_is_finished_when_retried_with_the_live_release_the_replacement_retired_into
    retire_then_replacement_retires
    retire("1.8.0", "1.10.0")
    assert issue_for("1.8.0")["closed"], "the retry with the live release closes the issue"
    assert_equal "1.9.0", state_of("1.8.0")["retired_in"], "the marker stays coherent with the chain it recorded"
    assert_equal "done", state_of("1.8.0")["stage"]
  end

  # A NEW retirement naming an already-retired replacement is still refused: only a recorded retirement is finished.
  def test_a_new_retirement_naming_a_retired_replacement_is_still_refused
    retire_then_replacement_retires
    add_version("1.8.1", "internal")
    error = assert_raises(RuntimeError) { retire("1.8.1", "1.9.0") }
    assert_match(/was retired in favour of 1\.10\.0/, error.message)
    refute issue_for("1.8.1")["closed"]
  end

  def test_a_version_below_production_retires_once_production_is_read
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06")
    add_version("1.8.1", "internal")
    @play.newest_codes = { "production" => 1_070_103 }
    retire("1.8.0", "1.8.1")
    assert issue_for("1.8.0")["closed"]
  end

  # Without the App Store Connect key the TestFlight check cannot run, so it refuses by name (never an empty answer).
  def test_the_app_store_check_refuses_without_its_key
    error = assert_raises(RuntimeError) { ReleasePromotionAdapters::AppStore.new({}).build_listed?("1.8.0", 1_080_001) }
    assert_match(/App Store Connect key is not set/, error.message)
  end

  def test_the_version_code_floor_follows_the_documented_formula
    assert_equal 1_070_100, ReleasePromotion.version_code_floor("1.7.1")
    assert_equal 1_080_000, ReleasePromotion.version_code_floor("1.8.0")
    assert_equal 1_080_002, ReleasePromotion.version_code_floor("1.8.0") + 2, "1.8.0-rc2 is versionCode 1080002"
  end

  # A dormant iOS track (internal, nothing uploaded) is ended by the retirement, so no later iOS run selects it.
  def test_retire_ends_a_dormant_ios_track_so_no_later_ios_run_selects_it
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal" })
    add_version("1.8.1", "internal")
    retire("1.8.0", "1.8.1")
    ios = ReleaseStages.ios_of(ReleaseStages.parse(issue_for("1.8.0")["body"]))
    assert_equal ReleaseStages::DONE, ios["stage"]
    assert_equal "1.8.1", ios["retired_in"]
  end

  # An iOS track whose RC is already uploaded is in flight, so retirement still refuses (the existing iOS safety check).
  def test_retire_still_refuses_an_ios_track_in_flight
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => { "stage" => "internal", "rc_tag" => "v1.8.0-rc1" })
    add_version("1.8.1", "internal")
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/iOS track is still in flight/, error.message)
  end

  # Review on #1572 (round 9): a replacement the train already retired ships nothing. A retirement naming it would point
  # the changes at a version the guarded promotion refuses, so the retirement names the live release, or refuses.
  def test_retire_refuses_a_replacement_that_was_itself_retired_and_names_the_live_successor
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => nil)
    add_version("1.8.1", "done", "retired_in" => "1.8.2", "ios" => nil)
    add_version("1.8.2", "internal", "ios" => nil)
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    assert_match(/retire names 1\.8\.2, the live release/, error.message)
    refute issue_for("1.8.0")["closed"], "nothing is closed on a refusal"
  end

  # The happy path through the same chain: naming the live release retires the version, and the marker records it.
  def test_retire_names_the_live_release_at_the_end_of_a_retirement_chain
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => nil)
    add_version("1.8.1", "done", "retired_in" => "1.8.2", "ios" => nil)
    add_version("1.8.2", "internal", "ios" => nil)
    retire("1.8.0", "1.8.2")
    assert issue_for("1.8.0")["closed"]
    assert_equal "1.8.2", ReleaseStages.parse(issue_for("1.8.0")["body"])["retired_in"]
  end

  # Review on #1616: a close that failed after 1.8.0 recorded 1.9.0, and 1.9.0 was later retired into 1.10.0. A rerun naming
  # 1.10.0 is valid, and apply keeps the replacement the marker records (1.9.0). The dry run reports that value, not `by`.
  def recovery_fixture
    @github.issues.clear
    add_version("1.8.0", "done", "retired_in" => "1.9.0", "ios" => nil)
    add_version("1.9.0", "done", "retired_in" => "1.10.0", "ios" => nil)
    add_version("1.10.0", "internal", "ios" => nil)
  end

  def test_a_dry_run_of_a_recovery_reports_the_replacement_apply_keeps_not_the_one_named
    recovery_fixture
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry, today: Date.new(2026, 12, 15),
                         apply: false, out: @out, ios: @ios).retire("1.8.0", "1.10.0")
    assert_includes @out.string, "would be retired in favour of 1.9.0"
    refute_includes @out.string, "would record 1.10.0", "the marker would keep 1.9.0, so the report does not say 1.10.0"
    refute issue_for("1.8.0")["closed"], "a dry run closes nothing"
  end

  def test_apply_of_that_recovery_closes_with_the_replacement_it_keeps
    recovery_fixture
    retire("1.8.0", "1.10.0")
    assert issue_for("1.8.0")["closed"]
    body = issue_for("1.8.0")["body"]
    assert_equal "1.9.0", ReleaseStages.parse(body)["retired_in"], "the marker keeps 1.9.0"
    closes = @github.calls.select { |kind, _n, _body| kind == :close_issue }.map(&:last)
    assert(closes.any? { |text| text.include?("its changes ship in 1.9.0") }, "the close names 1.9.0, not 1.10.0")
  end

  # The close is followed by a read of the marker (review on #1616): a writer that read before the close and wrote a whole
  # body after it leaves a marker that no longer records the retirement, and the job must fail rather than report success.
  def test_a_marker_overwritten_after_the_close_fails_the_retirement_visibly
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => nil)
    add_version("1.9.0", "internal", "ios" => nil)
    @github.singleton_class.prepend(Module.new do
      def close_issue(number, body)
        super
        issue = issues.find { |i| i["number"] == number }
        state = ReleaseStages.parse(issue["body"])
        state["retired_in"] = "1.10.0"
        issue["body"] = ReleaseStages.render(state)
      end
    end)
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.9.0") }
    assert_match(/was closed, but its marker now records "1\.10\.0", not 1\.9\.0/, error.message)
  end

  # A replacement whose marker cannot be read is not guessed at: nothing is retired.
  def test_retire_refuses_when_the_replacements_marker_cannot_be_read
    @github.issues.clear
    add_version("1.8.0", "beta", "beta_done_on" => "2026-12-06", "ios" => nil)
    @github.issues << { "number" => 9, "title" => ReleaseStages.title("1.8.1"), "body" => "<!-- muviss-release: {broken -->" }
    assert_raises(RuntimeError) { retire("1.8.0", "1.8.1") }
    refute issue_for("1.8.0")["closed"]
  end

  def test_retire_refuses_a_target_that_is_not_newer_or_has_no_issue
    @github.issues.clear
    add_version("1.8.0", "beta")
    add_version("1.7.9", "internal")
    assert_raises(ArgumentError) { retire("1.8.0", "1.7.9") }
    error = assert_raises(RuntimeError) { retire("1.8.0", "1.9.0") }
    assert_match(/no release issue for 1.9.0/, error.message)
    refute issue_for("1.8.0")["closed"]
  end

  def test_a_rerun_after_the_save_says_nothing_new_and_closes_nothing_twice
    @github.issues.clear
    add_version("1.8.0", "beta")
    add_version("1.9.0", "internal")
    retire("1.8.0", "1.9.0")
    retire("1.8.0", "1.9.0")
    assert_equal 1, @github.calls.count { |kind, _n, _body| kind == :close_issue }
    assert_includes @out.string, "already retired in 1.9.0"
  end

  # ---- a hotfix that took over a staged release (CodeRabbit, #1518) --------

  def supersede(version, by, today: Date.new(2026, 10, 12))
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: today, apply: true, out: @out).record_superseded(version, by)
  end

  def test_a_hotfix_that_replaces_1_8_0_closes_its_issue_as_superseded
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    supersede("1.8.0", "1.8.1")
    issue = issue_for("1.8.0")
    assert issue["closed"], "the replaced release is no longer rolled out, so its issue closes"
    assert_equal "done", ReleaseStages.stage_of(issue["body"])
    assert_equal "1.8.1", ReleaseStages.parse(issue["body"])["superseded_by"]
    assert(@github.calls.any? { |kind, _n, body| kind == :close_issue && body.include?("superseded in production by 1.8.1") })
  end

  # An rc over its own release (1.8.0-rc1 under 1.8.0-rc2) names the release as its own replacement: it marks nothing,
  # records nothing, and a mark left by an earlier build is dropped without closing the issue.
  def test_a_mark_naming_the_release_itself_is_not_written
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.0", 1_080_002)
    assert_nil ReleaseStages.parse(issue_for("1.8.0")["body"])["superseding"]
    refute issue_for("1.8.0")["closed"]
  end

  def test_finalize_drops_an_earlier_self_mark_and_closes_nothing
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    issue = issue_for("1.8.0")
    state = ReleaseStages.parse(issue["body"]).merge("superseding" => { "by" => "1.8.0", "code" => 1_080_002 })
    ReleaseStages.save(@github, issue, state)
    finalize([1_080_002])
    assert_nil ReleaseStages.parse(issue_for("1.8.0")["body"])["superseding"]
    refute issue_for("1.8.0")["closed"]
    assert_equal 0, closes
  end

  def test_record_superseded_refuses_a_release_superseded_by_itself
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 12), apply: true, out: @out).record_superseded("1.8.0", "1.8.0")
    refute issue_for("1.8.0")["closed"]
    assert_equal 0, closes
  end

  def test_a_hotfix_over_1_8_0_is_still_marked_and_finalized
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    assert_equal "1.8.1", ReleaseStages.parse(issue_for("1.8.0")["body"])["superseding"]["by"]
    finalize([HOTFIX_CODE])
    assert issue_for("1.8.0")["closed"]
  end

  def test_superseding_keeps_the_issue_open_while_ios_is_still_ramping
    @github.issues.clear
    ios = ReleaseStages.new_ios_state.merge("stage" => "production", "rc_tag" => "v1.8.0-rc2")
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)
    supersede("1.8.0", "1.8.1")
    refute issue_for("1.8.0")["closed"], "iOS keeps its own track, as complete does"
    assert_equal "done", ReleaseStages.stage_of(issue_for("1.8.0")["body"])
  end

  def test_superseding_a_release_already_done_records_nothing
    @github.issues.clear
    add_version("1.8.0", "done", "completed_on" => "2026-10-20")
    issue_for("1.8.0")["state"] = "closed"
    supersede("1.8.0", "1.8.1")
    assert_includes @out.string, "already done"
    assert_empty @github.calls.select { |c| c.first == :close_issue }
  end

  def test_superseding_a_version_with_no_issue_records_nothing
    supersede("9.9.9", "9.9.10")
    assert_includes @out.string, "no release issue for 9.9.9"
  end

  # ---- the supersede path from every partial state (CodeRabbit round 2, #1518) -------------
  # A hotfix's lane runs mark-superseding, the upload, then finalize-superseded. A kill can land
  # between any two of those, or inside either command, and a rerun is a fresh process with only
  # the GitHub state to go on. Each test starts from one such state and checks the end state.

  HOTFIX_CODE = 1_080_100 # 1.8.1's candidate

  def mark(version, by, code = HOTFIX_CODE)
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 12), apply: true, out: @out).mark_superseding(version, by, code)
  end

  # Finalize with the codes Play lists on production (the lane passes exactly these).
  def finalize(codes)
    codes = Array(codes)
    codes = [HOTFIX_CODE] if codes == ["1.8.1"]
    ReleasePromotion.new(github: @github, git: @git, play: @play, sentry: @sentry,
                         today: Date.new(2026, 10, 12), apply: true, out: @out).finalize_superseded(codes)
  end

  def closes
    @github.calls.count { |c| c.first == :close_issue }
  end

  def test_killed_after_the_mark_before_any_upload_changes_nothing_visible
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    issue = issue_for("1.8.0")
    refute issue["closed"], "a mark alone closes nothing"
    assert_equal "production", ReleaseStages.stage_of(issue["body"])
    assert_equal({ "by" => "1.8.1", "code" => HOTFIX_CODE }, ReleaseStages.parse(issue["body"])["superseding"])
    assert_equal 0, closes
  end

  def test_a_noop_rerun_after_an_upload_that_was_killed_before_finalize_still_closes
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    # The upload landed; the process died before finalize. The rerun is a noop: finalize only.
    finalize(HOTFIX_CODE)
    issue = issue_for("1.8.0")
    assert issue["closed"]
    assert_equal "1.8.1", ReleaseStages.parse(issue["body"])["superseded_by"]
    assert_equal 1, closes
  end

  def test_a_close_that_fails_after_the_save_is_finished_by_the_rerun
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    @github.fail_once(:close_issue)
    assert_raises(RuntimeError) { finalize(HOTFIX_CODE) }
    issue = issue_for("1.8.0")
    assert_equal "done", ReleaseStages.stage_of(issue["body"]), "the save landed before the close failed"
    refute issue["closed"]
    finalize(HOTFIX_CODE)
    assert issue_for("1.8.0")["closed"], "the rerun closes the issue the earlier run saved as done"
  end

  def test_a_rerun_after_everything_finished_closes_nothing_more
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    finalize(HOTFIX_CODE)
    before = closes
    finalize(HOTFIX_CODE)
    finalize(HOTFIX_CODE)
    assert_equal before, closes
  end

  def test_a_failed_save_leaves_the_mark_and_the_rerun_finishes_it
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    @github.fail_once(:update_issue)
    assert_raises(RuntimeError) { finalize(HOTFIX_CODE) }
    refute issue_for("1.8.0")["closed"]
    assert_equal "1.8.1", ReleaseStages.parse(issue_for("1.8.0")["body"])["superseding"]["by"]
    finalize(HOTFIX_CODE)
    assert issue_for("1.8.0")["closed"]
  end

  def test_an_ios_held_supersede_stays_open_and_is_not_commented_twice
    @github.issues.clear
    ios = ReleaseStages.new_ios_state.merge("stage" => "production", "rc_tag" => "v1.8.0-rc2")
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08", "ios" => ios)
    mark("1.8.0", "1.8.1")
    finalize(HOTFIX_CODE)
    finalize(HOTFIX_CODE)
    refute issue_for("1.8.0")["closed"], "iOS keeps its own track"
    assert_equal 1, @github.calls.count { |c| c.first == :comment && c[2].include?("still on its own track") }
    assert_equal 0, closes
  end

  def test_a_mark_is_not_finalized_while_production_does_not_list_its_code
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.8.1")
    finalize([1_090_000]) # production lists some other code: the 1.8.1 change never reached it
    refute issue_for("1.8.0")["closed"]
    assert_equal "production", ReleaseStages.stage_of(issue_for("1.8.0")["body"])
  end

  # CodeRabbit round 3 (#1518): a later hotfix must finish an earlier one's confirmed mark, not just its own.
  def test_a_later_change_finishes_an_earlier_confirmed_mark_too
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    add_version("1.7.5", "production", "production_started_on" => "2026-10-01")
    mark("1.8.0", "1.7.1", 1_070_102)
    mark("1.7.5", "1.8.1", HOTFIX_CODE) # later change displaced the other one
    finalize([1_070_102, HOTFIX_CODE]) # production lists both
    assert issue_for("1.8.0")["closed"], "the confirmed mark of the earlier change is finished"
    assert issue_for("1.7.5")["closed"]
  end

  def test_a_mark_whose_change_never_reached_production_stays_pending
    @github.issues.clear
    add_version("1.8.0", "production", "production_started_on" => "2026-10-08")
    mark("1.8.0", "1.7.1", 1_070_102) # its upload failed; production never listed 1_070_102
    finalize([HOTFIX_CODE])
    refute issue_for("1.8.0")["closed"]
    assert_equal({ "by" => "1.7.1", "code" => 1_070_102 }, ReleaseStages.parse(issue_for("1.8.0")["body"])["superseding"])
  end

  # CodeRabbit round 3 (#1518): an unreadable marker must stop the change, not report a mark that was never saved.
  def test_a_mark_on_an_unreadable_marker_fails_and_saves_nothing
    @github.issues.clear
    @github.issues << { "number" => 300, "title" => ReleaseStages.title("1.8.0"), "body" => "a hand edit, no marker" }
    assert_raises(RuntimeError) { mark("1.8.0", "1.8.1") }
    assert_empty @github.calls.select { |c| c.first == :update_issue }
  end

  def test_an_open_done_issue_from_an_earlier_save_is_closed_by_record_superseded_too
    @github.issues.clear
    add_version("1.8.0", "done", "superseded_by" => "1.8.1")
    issue_for("1.8.0")["state"] = "open"
    supersede("1.8.0", "1.8.1")
    assert issue_for("1.8.0")["closed"], "DONE with the issue open is an interrupted close, not a finished one"
  end

  # A missing issue and an issue whose marker cannot be read are different: only the first may default to internal
  # (CodeRabbit round 1, #1530). The second names the issue and chooses nothing.
  def test_a_missing_issue_defaults_the_track_to_internal
    @github.issues.clear
    assert_equal "internal", track_for("1.1.0", "release")
  end

  def test_an_issue_whose_marker_cannot_be_read_chooses_no_track
    ["", "not json", "{broken"].each do |body|
      @github.issues.clear
      @github.issues << { "number" => 200, "title" => ReleaseStages.title("1.1.0"), "body" => body }
      err = assert_raises(RuntimeError, "body #{body.inspect}") { track_for("1.1.0", "release") }
      assert_includes err.message, "#200", "the error names the issue"
      assert_includes err.message, "unreadable marker"
    end
  end

  def test_record_track_names_a_missing_issue_and_refuses_an_unreadable_marker
    @github.issues.clear
    record("v1.1.0-rc3", "beta")
    assert_includes @out.string, "no release issue for 1.1.0; nothing to record"

    @github.issues.clear
    @github.issues << { "number" => 201, "title" => ReleaseStages.title("1.1.0"), "body" => "not json" }
    err = assert_raises(RuntimeError) { record("v1.1.0-rc3", "beta") }
    assert_includes err.message, "#201"
    assert_includes err.message, "rerun this job", "the failed record is retried, not finished green"
    assert_equal "not json", @github.issues.first["body"], "the unreadable marker is left as it was"
  end

  # ---- record-track from every partial state (#1519 audit, round 3) ------------------------
  # The record job runs only after the upload (uploaded=true), and a failed record is finished
  # by rerunning the job. The marker it writes is what the Sunday beta step reads.

  def record(tag, track)
    promotion_for_tracks.record_track(tag, track)
  end

  def test_a_record_that_fails_after_the_upload_is_finished_by_a_rerun
    @github.issues.clear
    add_version("1.1.0", "internal")
    @github.fail_once(:update_issue)
    assert_raises(RuntimeError) { record("v1.1.0-rc3", "beta") }
    assert_nil state_of("1.1.0")["rc_track"], "the write that failed changed nothing"
    record("v1.1.0-rc3", "beta")
    assert_equal({ "tag" => "v1.1.0-rc3", "track" => "beta" }, state_of("1.1.0")["rc_track"])
  end

  def test_a_replayed_older_record_does_not_take_the_track_back_from_a_newer_candidate
    @github.issues.clear
    add_version("1.1.0", "internal")
    record("v1.1.0-rc3", "internal")
    record("v1.1.0-rc2", "beta") # an older run's record job, rerun after rc3 landed
    assert_equal({ "tag" => "v1.1.0-rc3", "track" => "internal" }, state_of("1.1.0")["rc_track"])
    assert_includes @out.string, "older than the recorded v1.1.0-rc3"
  end

  def test_recording_the_same_candidate_again_writes_nothing
    @github.issues.clear
    add_version("1.1.0", "internal")
    record("v1.1.0-rc3", "beta")
    writes = @github.calls.count { |c| c.first == :update_issue }
    record("v1.1.0-rc3", "beta")
    assert_equal writes, @github.calls.count { |c| c.first == :update_issue }
    assert_includes @out.string, "already recorded"
  end

  def test_a_newer_candidate_is_recorded_over_an_older_one
    @github.issues.clear
    add_version("1.1.0", "internal")
    record("v1.1.0-rc2", "beta")
    record("v1.1.0-rc3", "internal")
    assert_equal({ "tag" => "v1.1.0-rc3", "track" => "internal" }, state_of("1.1.0")["rc_track"])
  end

  def test_a_beta_step_rerun_after_its_persist_failed_does_not_promote_again
    @github.issues.clear
    add_version("1.1.0", "internal", "rc_track" => { "tag" => "v1.1.0-rc3", "track" => "beta" })
    add_rc("1.1.0", rc: 3, code: 1_010_003)
    @github.fail_once(:update_issue)
    failed = run_on(SUNDAY_BETA) # the persist fails; the run goes on and is red (#1646)
    assert ReleasePromotion.failed?(failed)
    assert_equal "internal", state_of("1.1.0")["stage"], "nothing was saved"
    outcome = outcome_for(run_on(SUNDAY_BETA), "1.1.0")
    assert_equal :done, outcome.status
    assert_equal "beta", state_of("1.1.0")["stage"]
    refute(@play.calls.any? { |c| c.is_a?(Integer) }, "the recorded beta candidate is not promoted again")
  end
end

# The workflows read release_promote.rb's stdout into variables and GITHUB_OUTPUT (review on #1572). Pinned against the
# workflows themselves: a command a workflow captures must be on the list, and nothing else may be.
class CapturedAnswersTest < Minitest::Test
  WORKFLOWS = Dir[File.expand_path("../../.github/workflows/*.yml", __dir__)].freeze

  def test_the_commands_the_workflows_capture_are_exactly_the_captured_answers
    captured = WORKFLOWS.flat_map { |path| File.read(path).scan(/\$\(ruby fastlane\/release_promote\.rb (\S+)/).flatten }
    refute_empty captured
    assert_equal captured.uniq.sort, ReleasePromotion::CAPTURED_ANSWERS.sort
  end
end

# The workflow's own answer, run as a process with a gh on the PATH (the real CLI, stdout as the workflow reads it).
class RetirementAnswerProcessTest < Minitest::Test
  SCRIPT = File.expand_path("../release_promote.rb", __dir__)
  BROKEN_MARKER = { "number" => 5, "title" => "Release 1.8.0", "body" => "<!-- muviss-release: {\"version\":\"1.8.0\",} -->", "state" => "open" }.freeze

  # A gh that lists one release issue whose marker is malformed: the warning the CLI prints for it must not reach stdout.
  def run_cli(*args)
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "listing.json"), "#{JSON.generate(BROKEN_MARKER)}\n")
      File.write(File.join(dir, "gh"), "#!/bin/sh\ncat \"#{dir}/listing.json\"\n")
      File.chmod(0o755, File.join(dir, "gh"))
      env = { "PATH" => "#{dir}:#{ENV.fetch('PATH')}", "GH_REPO" => "muviss/app", "GH_TOKEN" => "test-token" }
      Open3.capture3(env, RbConfig.ruby, SCRIPT, *args)
    end
  end

  # The workflow assigns the answer to GITHUB_OUTPUT, so stdout is exactly the answer and nothing else.
  def test_ios_retired_stdout_is_exactly_the_boolean_and_the_warning_goes_to_stderr
    out, err, status = run_cli("ios-retired", "1.8.0")
    assert status.success?, err
    assert_equal "false\n", out
    assert_includes err, "not valid JSON"
  end

  # Unreadable is a failed step for the production job: its stdout is empty and its exit status is nonzero.
  def test_retired_fails_closed_with_empty_stdout_when_the_marker_cannot_be_read
    out, err, status = run_cli("retired", "1.8.0")
    refute status.success?
    assert_equal "", out
    assert_includes err, "cannot be read"
  end
end

# The production job checks retirement before either promote path, and fails closed (review on #1572, body).
class ProductionRetirementPinTest < Minitest::Test
  def steps
    YAML.load_file(File.expand_path("../../.github/workflows/release.yml", __dir__)).fetch("jobs").fetch("promote").fetch("steps")
  end

  def test_the_retirement_check_runs_before_either_promote_step
    names = steps.map { |step| step["name"].to_s }
    check = names.index("Refuse to promote a retired version")
    assert check, "the production job must check retirement"
    assert check < names.index("Promote the beta RC to production (20%)")
    assert check < names.index("Promote the hotfix candidate straight to production")
    run = steps[check]["run"]
    assert_includes run, "release_promote.rb retired"
    assert_includes run, "set -euo pipefail"
  end
end

# The manual production path refuses a retired version (#1600), the check release.yml's production job makes (#1572).
# The step runs in promote-production before the lane, for promote and upload, and fails CLOSED: only an answer of
# `false` goes on. No permission is added: the job's issues: write already covers the marker read.
class ManualProductionRetirementPinTest < Minitest::Test
  ROOT = File.expand_path("../..", __dir__)
  STEP = "Refuse to promote a retired version".freeze

  def workflow(name)
    YAML.load_file(File.join(ROOT, ".github/workflows/#{name}"))
  end

  def jobs
    workflow("play-promote.yml").fetch("jobs")
  end

  def check_step
    jobs.fetch("promote-production").fetch("steps").find { |s| s["name"] == STEP } || flunk("promote-production has no retirement check")
  end

  def test_the_check_runs_before_the_lane_for_promote_and_upload
    names = jobs.fetch("promote-production").fetch("steps").map { |s| s["name"].to_s }
    assert names.index(STEP) < names.index("Run fastlane"), "the check must come before any Play change"
    assert_equal "inputs.action == 'promote' || inputs.action == 'upload'", check_step["if"]
    run = check_step["run"]
    assert_includes run, "set -euo pipefail"
    assert_includes run, 'ruby fastlane/release_promote.rb retired "$VERSION"'
    # Positive match: empty or unexpected output fails too, not only `true`.
    assert_includes run, '[ "$RETIRED" = false ] ||'
    refute_includes run, '[ "$RETIRED" = true ]'
  end

  # A halt must never wait on a marker read; only the production job checks.
  def test_the_ungated_job_has_no_retirement_check
    refute(jobs.fetch("promote-ungated").fetch("steps").any? { |s| s["name"] == STEP })
  end

  def test_no_permission_is_added
    assert_equal({ "contents" => "read" }, workflow("play-promote.yml").fetch("permissions"))
    assert_equal({ "contents" => "read" }, jobs.fetch("approve-production").fetch("permissions"))
    assert_equal({ "contents" => "read", "actions" => "read", "issues" => "write" }, jobs.fetch("promote-production").fetch("permissions"))
    assert_equal({ "contents" => "read", "actions" => "read", "issues" => "write" }, jobs.fetch("promote-ungated").fetch("permissions"))
    sunday = workflow("release-promote.yml")
    assert_equal({ "contents" => "read", "actions" => "read", "issues" => "write" }, sunday.fetch("permissions"))
    refute sunday.fetch("jobs").fetch("promote").key?("permissions")
  end

  # The step's script, run with ruby's answer and fastlane's beta read faked.
  def run_check(action:, tag: "", answer: "false", status: 0, beta: "1080002")
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      log = File.join(dir, "asked")
      File.write(File.join(bin, "ruby"), <<~SH)
        #!/usr/bin/env bash
        if [ "$1" = fastlane/release_promote.rb ]; then
          echo "$2 $3" >> "#{log}"
          printf '%s' "$FAKE_ANSWER"
          exit "$FAKE_STATUS"
        fi
        exec "#{RbConfig.ruby}" "$@"
      SH
      File.write(File.join(bin, "bundle"), <<~SH)
        #!/usr/bin/env bash
        printf '%s' "$FAKE_BETA" > "$TRACK_RESULT_FILE"
      SH
      File.chmod(0o755, File.join(bin, "ruby"), File.join(bin, "bundle"))
      @step_output = File.join(dir, "github_output")
      File.write(@step_output, "")
      env = { "PATH" => "#{bin}:#{ENV['PATH']}", "ACTION" => action, "TAG" => tag, "RUNNER_TEMP" => dir, "GITHUB_OUTPUT" => @step_output,
              "FAKE_ANSWER" => answer, "FAKE_STATUS" => status.to_s, "FAKE_BETA" => beta }
      _out, err, st = Open3.capture3(env, "bash", "-c", check_step["run"], chdir: ROOT)
      @step_output = File.read(@step_output)
      [st.success?, File.exist?(log) ? File.read(log).strip : nil, err]
    end
  end

  def test_upload_asks_about_its_tags_version_and_goes_on_only_on_false
    ok, asked, = run_check(action: "upload", tag: "v1.8.0-rc2")
    assert ok
    assert_equal "retired 1.8.0", asked
  end

  def test_promote_asks_about_betas_newest_build
    ok, asked, = run_check(action: "promote", beta: "1080002")
    assert ok
    assert_equal "retired 1.8.0", asked
  end

  def test_a_retired_version_fails
    refute run_check(action: "upload", tag: "v1.8.0-rc2", answer: "true").first
    refute run_check(action: "promote", answer: "true").first
    assert_empty @step_output, "a refused build is not handed to the lane"
  end

  # #1641: the build that was checked is the build that is promoted. Without a code, Supply picks beta's release by status.
  def test_promote_hands_the_checked_build_to_the_lane
    assert run_check(action: "promote", beta: "1080002").first
    assert_equal "version_code=1080002\n", @step_output
    lane = jobs.fetch("promote-production").fetch("steps").find { |s| s["name"] == "Run fastlane" }
    assert_equal "retirement", check_step["id"]
    assert_equal "${{ steps.retirement.outputs.version_code }}", lane["env"]["CHECKED_CODE"]
    assert_equal ["android promote rollout:0.2 version_code:1080002", true], run_lane(lane, "1080002")
    assert_equal [nil, false], run_lane(lane, ""), "no checked build, no promotion"
  end

  # The lane step's script with a bundle that records how it was called.
  def run_lane(lane, code)
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "bundle"), "#!/usr/bin/env bash\nshift 2\necho \"$*\" > \"#{dir}/called\"\n")
      File.chmod(0o755, File.join(dir, "bundle"))
      env = { "PATH" => "#{dir}:#{ENV['PATH']}", "ACTION" => "promote", "FRACTION" => "0.2", "CHECKED_CODE" => code }
      _out, _err, st = Open3.capture3(env, "bash", "-e", "-c", lane["run"], chdir: dir)
      called = File.join(dir, "called")
      [File.exist?(called) ? File.read(called).strip : nil, st.success?]
    end
  end

  def test_an_unreadable_marker_or_an_unexpected_answer_fails_closed
    refute run_check(action: "upload", tag: "v1.8.0-rc2", answer: "", status: 1).first
    refute run_check(action: "upload", tag: "v1.8.0-rc2", answer: "").first
    refute run_check(action: "upload", tag: "v1.8.0-rc2", answer: "maybe").first
  end

  def test_an_empty_beta_or_a_bad_tag_fails_before_asking
    ok, asked, = run_check(action: "promote", beta: "0")
    refute ok
    assert_nil asked
    ok, asked, = run_check(action: "upload", tag: "1.8.0")
    refute ok
    assert_nil asked
  end
end
