# The iOS runner with fakes for every adapter (GitHub, git, App Store Connect,
# the lanes, Sentry): run with  ruby -Ifastlane fastlane/test/ios_promote_test.rb
require "minitest/autorun"
require "date"
require "stringio"
require "yaml"
require_relative "../ios_promote"

class FakeIosGitHub
  attr_accessor :issues, :blockers_by_version, :merged_prs, :merge_error
  attr_reader :updates, :comments, :closed, :merges

  def initialize(issues: [])
    @issues = issues
    @updates = []
    @comments = []
    @closed = []
    @merges = []
    @blockers_by_version = Hash.new { [] }
    @merged_prs = {}
  end

  def release_issues = @issues
  def issue_body(number) = @issues.find { |i| i["number"] == number }["body"]
  def blockers(version) = @blockers_by_version[version]
  def open_prs_into(_branch) = []
  def run_conclusion(_sha, _workflow) = "success"
  def checks_green?(_sha) = true
  def merged_release_pr(version) = @merged_prs[version]
  def release_pr(_version) = 7
  def open_release_pr(_version) = 7

  def merge(pr, head)
    raise "merge refused" if @merge_error
    @merges << [pr, head]
    @merged_prs[pr] = pr
  end

  def update_issue(number, body)
    @updates << [number, body]
    @issues.each { |i| i["body"] = body if i["number"] == number }
  end

  def comment(number, body) = @comments << [number, body]
  def close_issue(number, body) = @closed << [number, body]
end

class FakeIosGit
  def latest_rc(_version) = "v1.1.0-rc1"
  def sha_of(_ref) = "rc-sha"
  def branch_head(_version) = "rc-sha"
  def version_code(_tag) = 1_001_000
end

# After the merge into main: release.yml deleted the branch, and a later RC
# tag must not replace the one that was merged.
class FakeMergedIosGit < FakeIosGit
  def latest_rc(_version) = "v1.1.0-rc9"
  def branch_head(_version) = raise("no such branch")
end

# App Store Connect as the runner reads it. `status` is the 1.0.0 version's state;
# `phased` is its phased release's state.
class FakeAsc
  attr_accessor :versions, :phased, :build_listed, :beta_review, :removable
  attr_reader :calls

  def initialize
    @versions = {}
    @phased = {}
    @build_listed = true
    @beta_review = "APPROVED"
    @removable = true
    @calls = []
  end

  def app_id(_bundle) = "app-1"

  def version(_app, version_string)
    row = @versions[version_string]
    row && { "id" => "v-#{version_string}", "state" => row }
  end

  def phased_release(version_id)
    state = @phased[version_id]
    state && { "id" => "p-#{version_id}", "state" => state }
  end

  def set_phased_state(phased_id, state)
    @calls << [:set_phased_state, phased_id, state]
  end

  def build_id(_app, _version, _code) = @build_listed ? "b-1" : nil
  def beta_review_state(_build) = @beta_review

  def remove_from_review(_app, version_id)
    @calls << [:remove_from_review, version_id]
    @removable
  end
end

class FakeIosLanes
  attr_reader :calls

  def initialize = @calls = []
  def beta_external(tag) = @calls << [:beta_external, tag]
  def submit(tag) = @calls << [:submit, tag]
end

class FakeIosSentry
  attr_accessor :hold_reason
  attr_reader :releases

  def initialize = @releases = []
  def hold(release)
    @releases << release
    @hold_reason
  end
end

class IosPromoteTest < Minitest::Test
  SUNDAY = Date.new(2026, 10, 18)

  def issue_for(state, number: 5)
    { "number" => number, "title" => ReleaseStages.title(state["version"]), "body" => ReleaseStages.render(state), "state" => "open" }
  end

  def internal_state
    ReleaseStages.new_state("1.1.0", "2026-10-12")
  end

  def beta_state(merged: false)
    state = internal_state
    state["ios"] = state["ios"].merge("stage" => "beta", "beta_done_on" => "2026-10-18", "rc_tag" => "v1.1.0-rc1")
    state["stage"] = "beta"
    state["beta_done_on"] = "2026-10-18"
    state["merged_on"] = "2026-10-25" if merged
    state
  end

  def production_state
    state = beta_state
    state["ios"] = state["ios"].merge("stage" => "production", "production_started_on" => "2026-10-25")
    state
  end

  def build(issues:, asc: FakeAsc.new, sentry: FakeIosSentry.new, apply: true, today: SUNDAY, github: nil, git: FakeIosGit.new, lanes: FakeIosLanes.new)
    out = StringIO.new
    gh = github || FakeIosGitHub.new(issues: issues)
    promotion = IosPromotion.new(github: gh, git: git, asc: asc, lanes: lanes, sentry: sentry, today: today, apply: apply, out: out)
    [promotion, gh, asc, lanes, sentry, out]
  end

  # Sunday beta

  def test_the_sunday_beta_sends_the_rc_to_external_testing_and_records_it
    issue = issue_for(internal_state)
    promotion, gh, _asc, lanes, _sentry, _out = build(issues: [issue])
    outcomes = promotion.run
    assert_equal [[:beta_external, "v1.1.0-rc1"]], lanes.calls
    assert_equal :done, outcomes.first.status
    assert_equal "beta", ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))["stage"]
  end

  # #2001: a hand-edited marker version that Gem::Version cannot sort must not stop the run for every other version.
  def test_an_invalid_marker_version_is_held_and_reported_and_the_others_proceed
    ["v1.1.0", "abc", nil].each do |bad|
      broken = issue_for(internal_state.merge("version" => bad), number: 4).merge("title" => ReleaseStages.title("1.0.9"))
      promotion, gh, _asc, lanes, _sentry, out = build(issues: [broken, issue_for(internal_state)])
      outcomes = promotion.run
      assert_equal [["1.0.9", :held], ["1.1.0", :done]], outcomes.map { |o| [o.version, o.status] }, bad.inspect
      assert_equal [[:beta_external, "v1.1.0-rc1"]], lanes.calls
      assert_match(/::warning::.*1\.0\.9.*#{Regexp.escape(bad.inspect)}/, out.string)
      assert_empty gh.updates.select { |number, _| number == 4 }, "nothing is written to the broken marker"
      assert_empty gh.comments.select { |number, _| number == 4 }
    end
  end

  def test_a_one_version_run_still_reports_that_versions_invalid_marker
    broken = issue_for(internal_state.merge("version" => "abc"), number: 4).merge("title" => ReleaseStages.title("1.0.9"))
    promotion, _gh, _asc, lanes, = build(issues: [broken, issue_for(internal_state)])
    assert_equal [["1.0.9", :held]], promotion.run(only: "1.0.9").map { |o| [o.version, o.status] }
    assert_empty lanes.calls
    assert_equal ["1.1.0"], promotion.run(only: "1.1.0").map(&:version)
  end

  # #2000: a failed Play step must not skip iOS, which holds on its own gates. It still runs
  # only when the App token and Ruby were set up, and the job stays red.
  def test_the_workflow_runs_the_ios_step_after_a_red_play_step
    path = File.expand_path("../../.github/workflows/release-promote.yml", __dir__)
    steps = YAML.load_file(path).dig("jobs", "promote", "steps")
    index = ->(fragment) { steps.index { |s| s["name"].to_s.include?(fragment) || s["uses"].to_s.start_with?(fragment) } }
    play = index.call("Promote what is due")
    ios = index.call("iOS track")
    ruby = index.call("ruby/setup-ruby@")
    token = index.call("actions/create-github-app-token@")
    assert play && ios && ruby && token, "the promote job has the four steps"
    assert_operator token, :<, ruby
    assert_operator ruby, :<, play
    assert_operator play, :<, ios
    assert_equal "app", steps[token]["id"]
    assert_equal "ruby", steps[ruby]["id"]
    assert_equal "${{ !cancelled() && steps.app.outcome == 'success' && steps.ruby.outcome == 'success' }}", steps[ios]["if"]
    assert_nil steps[play]["continue-on-error"], "a red Play step keeps the job red"
    assert_nil steps[ios]["continue-on-error"]
  end

  def test_a_monday_ios_beta_step_is_stamped_with_the_sunday_before
    issue = issue_for(internal_state)
    promotion, gh, = build(issues: [issue], today: SUNDAY + 1)
    assert_equal :done, promotion.run.first.status
    ios = ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))
    assert_equal SUNDAY.iso8601, ios["beta_done_on"]
  end

  def test_the_beta_step_is_held_by_the_ios_crash_gate_only_for_ios
    sentry = FakeIosSentry.new
    sentry.hold_reason = "2 new crash issue(s) first seen in this release"
    promotion, _gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(internal_state)], sentry: sentry)
    outcome = promotion.run.first
    assert_equal :held, outcome.status
    assert_empty lanes.calls
    assert_equal ["com.codingpit.muviss.ios@1.1.0+1001000"], sentry.releases
  end

  def test_a_dry_run_changes_nothing
    promotion, gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(internal_state)], apply: false)
    outcome = promotion.run.first
    assert_equal :would_do, outcome.status
    assert_empty lanes.calls
    assert_empty gh.updates
  end

  # Retirement ends a dormant iOS track, but a retirement recorded before that (the iOS track still internal) must
  # not be picked up again: no hold, no comment on the closed issue, no upload.
  def test_a_retired_version_with_a_dormant_internal_ios_track_is_neither_selected_nor_posted_on
    retired = internal_state.merge("stage" => "done", "retired_in" => "1.1.2")
    promotion, gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(retired)])
    assert_empty promotion.run
    assert_empty gh.comments
    assert_empty gh.updates
    assert_empty lanes.calls
  end

  def test_a_version_without_an_ios_track_is_left_alone
    state = internal_state
    state.delete("ios")
    promotion, _gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(state)])
    assert_empty promotion.run
    assert_empty lanes.calls
  end

  # Production (Sunday + 7) with the merge and Beta App Review

  def test_production_waits_for_the_merge_into_main
    promotion, _gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(beta_state)], today: SUNDAY + 7)
    outcome = promotion.run.first
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "is not merged into main yet"
    assert_empty lanes.calls
  end

  def test_production_submits_once_merged_and_approved
    promotion, gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(beta_state(merged: true))], today: SUNDAY + 7)
    outcome = promotion.run.first
    assert_equal :done, outcome.status
    assert_equal [[:submit, "v1.1.0-rc1"]], lanes.calls
    assert_equal "production", ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))["stage"]
  end

  def test_production_holds_while_beta_review_has_not_approved
    asc = FakeAsc.new
    asc.beta_review = "WAITING_FOR_REVIEW"
    promotion, _gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(beta_state(merged: true))], asc: asc, today: SUNDAY + 7)
    assert_includes promotion.run.first.reasons.join, "Beta App Review has not approved"
    assert_empty lanes.calls
  end

  def test_a_version_in_review_is_removed_from_review_before_the_next_submits
    asc = FakeAsc.new
    asc.versions = { "1.0.0" => "IN_REVIEW" }
    # 1.0.0 is in the train at production, so the supersede knows about it.
    issues = [issue_for(beta_state(merged: true)), issue_for(production_state_for("1.0.0"), number: 4)]
    promotion, _gh, _asc2, lanes, _sentry, _out = build(issues: issues, asc: asc, today: SUNDAY + 7)
    outcome = promotion.run.find { |o| o.version == "1.1.0" }
    assert_equal :done, outcome.status
    assert_includes asc.calls.map(&:first), :remove_from_review
    assert_equal [[:submit, "v1.1.0-rc1"]], lanes.calls
  end

  def test_a_merged_release_submits_its_merged_rc_without_the_deleted_branch
    state = beta_state(merged: true)
    state["rc_tag"] = "v1.1.0-rc1"
    promotion, _gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(state)], git: FakeMergedIosGit.new, today: SUNDAY + 7)
    outcome = promotion.run.first
    assert_equal :done, outcome.status, outcome.reasons.join("; ")
    assert_equal [[:submit, "v1.1.0-rc1"]], lanes.calls
  end

  def test_the_superseded_version_ends_its_own_track_not_the_new_one
    asc = FakeAsc.new
    asc.versions = { "1.0.0" => "IN_REVIEW" }
    issues = [issue_for(beta_state(merged: true)), issue_for(production_state_for("1.0.0"), number: 4)]
    promotion, gh, _asc2, _lanes, _sentry, _out = build(issues: issues, asc: asc, today: SUNDAY + 7)
    promotion.run
    old_track = ReleaseStages.ios_of(ReleaseStages.parse(gh.issues.find { |i| i["number"] == 4 }["body"]))
    new_track = ReleaseStages.ios_of(ReleaseStages.parse(gh.issues.find { |i| i["number"] == 5 }["body"]))
    assert_equal "done", old_track["stage"]
    assert_equal (SUNDAY + 7).iso8601, old_track["superseded_on"]
    assert_nil new_track["superseded_on"]
    assert_includes gh.comments.select { |n, _| n == 5 }.map(&:last).join, "1.0.0 was superseded (removed from review)"
  end

  def test_a_rejected_previous_version_is_not_described_as_removed_from_review
    asc = FakeAsc.new
    asc.versions = { "1.0.0" => "REJECTED" }
    issues = [issue_for(beta_state(merged: true)), issue_for(production_state_for("1.0.0"), number: 4)]
    promotion, gh, _asc2, _lanes, _sentry, _out = build(issues: issues, asc: asc, today: SUNDAY + 7)
    promotion.run
    note = gh.comments.select { |n, _| n == 5 }.map(&:last).join
    assert_includes note, "1.0.0 was superseded (rejected, not resubmitted)"
    refute_includes asc.calls.map(&:first), :remove_from_review
  end

  def test_a_removal_that_finds_no_submission_holds_the_submit
    asc = FakeAsc.new
    asc.versions = { "1.0.0" => "IN_REVIEW" }
    asc.removable = false
    issues = [issue_for(beta_state(merged: true)), issue_for(production_state_for("1.0.0"), number: 4)]
    promotion, _gh, _asc2, lanes, _sentry, _out = build(issues: issues, asc: asc, today: SUNDAY + 7)
    outcome = promotion.run.find { |o| o.version == "1.1.0" }
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "not removed from review"
    assert_empty lanes.calls
  end

  def test_a_pending_release_previous_version_holds_the_submit
    asc = FakeAsc.new
    asc.versions = { "1.0.0" => "PENDING_DEVELOPER_RELEASE" }
    issues = [issue_for(beta_state(merged: true)), issue_for(production_state_for("1.0.0"), number: 4)]
    promotion, _gh, _asc2, lanes, _sentry, _out = build(issues: issues, asc: asc, today: SUNDAY + 7)
    outcome = promotion.run.find { |o| o.version == "1.1.0" }
    assert_equal :held, outcome.status
    assert_includes outcome.reasons.join, "1.0.0"
    assert_empty lanes.calls
  end

  def production_state_for(version)
    state = ReleaseStages.new_state(version, "2026-10-05")
    state["ios"] = state["ios"].merge("stage" => "production", "rc_tag" => "v#{version}-rc3", "beta_done_on" => "2026-10-11",
                                      "production_started_on" => "2026-10-18")
    state["stage"] = "production"
    state
  end

  # The daily ramp

  def ramp_issue(phased_state)
    state = production_state
    issue = issue_for(state)
    asc = FakeAsc.new
    asc.versions = { "1.1.0" => "READY_FOR_SALE" }
    asc.phased = { "v-1.1.0" => phased_state }
    [issue, asc]
  end

  def test_the_daily_ramp_pauses_a_live_rollout_when_the_ios_gate_fails
    issue, asc = ramp_issue("ACTIVE")
    sentry = FakeIosSentry.new
    sentry.hold_reason = "1 new crash issue(s) first seen in this release"
    promotion, gh, _asc2, _lanes, _s, _out = build(issues: [issue], asc: asc, sentry: sentry)
    promotion.ramp
    assert_includes asc.calls.map(&:last), "PAUSED"
    track = ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))
    assert_equal "gate", track["ramp"]["paused_by"]
  end

  def test_the_daily_ramp_resumes_its_own_pause_once_the_gate_passes
    issue, asc = ramp_issue("PAUSED")
    state = ReleaseStages.parse(issue["body"])
    state["ios"]["ramp"] = { "phased_state" => "PAUSED", "paused_by" => "gate", "paused_on" => "2026-10-17", "paused_days" => 0 }
    issue["body"] = ReleaseStages.render(state)
    promotion, gh, _asc2, _l, _s, _o = build(issues: [issue], asc: asc)
    promotion.ramp
    assert_equal [[:set_phased_state, "p-v-1.1.0", "ACTIVE"]], asc.calls
    assert_nil ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))["ramp"]["paused_by"]
  end

  def test_the_ramp_never_touches_a_brake_pause
    issue, asc = ramp_issue("PAUSED")
    state = ReleaseStages.parse(issue["body"])
    state["ios"]["ramp"] = { "phased_state" => "PAUSED", "paused_by" => "brake", "paused_on" => "2026-10-17", "paused_days" => 0 }
    issue["body"] = ReleaseStages.render(state)
    promotion, _gh, _asc2, _l, _s, _o = build(issues: [issue], asc: asc)
    promotion.ramp
    assert_empty asc.calls
  end

  def test_a_dry_ramp_pauses_nothing
    issue, asc = ramp_issue("ACTIVE")
    sentry = FakeIosSentry.new
    sentry.hold_reason = "crash"
    promotion, _gh, _asc2, _l, _s, out = build(issues: [issue], asc: asc, sentry: sentry, apply: false)
    promotion.ramp
    assert_empty asc.calls
    assert_includes out.string, "would pause"
  end

  def test_an_unreadable_sentry_pauses_nothing
    issue, asc = ramp_issue("ACTIVE")
    sentry = FakeIosSentry.new
    sentry.hold_reason = SentryGate.unreadable_reason("SocketError")
    promotion, _gh, _asc2, _l, _s, out = build(issues: [issue], asc: asc, sentry: sentry)
    outcome = promotion.ramp.first
    assert_empty asc.calls
    assert_includes out.string, "left as it is"
    assert_equal :not_due, outcome.status
  end

  def test_a_completed_phased_release_closes_the_ios_track
    issue, asc = ramp_issue("COMPLETE")
    promotion, gh, _asc2, _l, _s, _o = build(issues: [issue], asc: asc)
    promotion.ramp
    assert_equal "done", ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))["stage"]
  end

  # The brake

  def test_the_brake_pauses_and_the_gate_will_not_resume_it
    issue, asc = ramp_issue("ACTIVE")
    promotion, gh, _asc2, _l, _s, _o = build(issues: [issue], asc: asc)
    promotion.brake("pause", "1.1.0")
    assert_equal [[:set_phased_state, "p-v-1.1.0", "PAUSED"]], asc.calls
    assert_equal "brake", ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))["ramp"]["paused_by"]
  end

  # The iOS-only override (ADR 0033)

  def test_the_override_merges_submits_and_marks_play_as_waiting
    promotion, gh, _asc, lanes, _s, _o = build(issues: [issue_for(beta_state)], today: SUNDAY + 2)
    outcome = promotion.override("1.1.0")
    assert_equal :done, outcome.status
    assert_equal [[7, "rc-sha"]], gh.merges
    assert_equal [[:submit, "v1.1.0-rc1"]], lanes.calls
    marker = ReleaseStages.parse(gh.updates.first[1])
    assert_equal "2026-10-20", marker["ios_override_on"]
  end

  def test_the_override_does_not_submit_when_the_merge_fails
    github = FakeIosGitHub.new(issues: [issue_for(beta_state)])
    github.merge_error = true
    promotion, _gh, _asc, lanes, _s, _o = build(issues: nil, github: github, today: SUNDAY + 2)
    outcome = promotion.override("1.1.0")
    assert_equal :held, outcome.status
    assert_empty lanes.calls
  end

  def test_the_override_is_refused_before_the_ios_beta_was_submitted
    promotion, gh, _asc, lanes, _s, _o = build(issues: [issue_for(internal_state)], today: SUNDAY + 9)
    assert_equal :held, promotion.override("1.1.0").status
    assert_empty gh.merges
    assert_empty lanes.calls
  end

  def test_play_does_not_retry_a_version_the_ios_override_merged
    state = beta_state(merged: true)
    state["ios_override_on"] = "2026-10-18"
    assert_nil ReleaseGates.due_step(state, SUNDAY + 14)
    state.delete("ios_override_on")
    assert_equal :play_retry, ReleaseGates.due_step(state, SUNDAY + 14)
  end

  # A Play-only date (top-level beta_done_on) is not read by the iOS track: a bad one must not block the
  # iOS external beta, which reads the shared beta_on and its own ios.beta_done_on.
  def test_a_play_only_beta_done_on_does_not_hold_the_ios_beta
    state = internal_state
    state["beta_done_on"] = "2026-13-01"
    promotion, _gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(state)])
    outcome = promotion.run.first
    assert_equal [[:beta_external, "v1.1.0-rc1"]], lanes.calls
    refute_includes outcome.reasons.join(" "), "not a real YYYY-MM-DD"
  end

  # #1231: an impossible date on the iOS step holds the version and submits nothing.
  def test_an_impossible_beta_on_holds_the_ios_step_and_sends_nothing
    state = internal_state
    state["beta_on"] = "2026-13-01"
    promotion, gh, _asc, lanes, _sentry, _out = build(issues: [issue_for(state)])
    outcome = promotion.run.first
    assert_equal :held, outcome.status
    assert_empty lanes.calls
    assert_includes ReleaseStages.ios_of(ReleaseStages.parse(gh.updates.last[1]))["holds"].first, "beta_on"
  end
end
