# ci.yml runs the macOS `ios` job only on pushes and on pull requests that are not drafts (#1901).
# GitHub counts a skipped job as passing for a required check, so a draft's skipped `ios` must never
# be what a ready pull request is judged by. This holds the shape that keeps that true, and runs the
# `iOS gate` step's own shell over every result it can be given.
#
#   ruby scripts/ci/test/ci_workflow_test.rb
require "minitest/autorun"
require "open3"
require "yaml"

CI_WORKFLOW = File.expand_path("../../../.github/workflows/ci.yml", __dir__)

class CiWorkflowTest < Minitest::Test
  NOT_A_DRAFT = "(github.event_name != 'pull_request' || !github.event.pull_request.draft)".freeze

  def workflow
    @workflow ||= YAML.safe_load(File.read(CI_WORKFLOW), aliases: true)
  end

  # YAML 1.1 reads an unquoted `on:` as the boolean key true.
  def triggers
    workflow.fetch("on") { workflow.fetch(true) }
  end

  def jobs
    workflow.fetch("jobs")
  end

  def gate
    jobs.fetch("ios-gate")
  end

  # Naming `types` replaces the defaults, so the three defaults are listed with the new one.
  def test_marking_a_pull_request_ready_starts_a_run
    assert_equal %w[opened synchronize reopened ready_for_review], triggers.fetch("pull_request").fetch("types")
  end

  def test_ios_runs_on_pushes_and_on_pull_requests_that_are_not_drafts
    condition = jobs.fetch("ios").fetch("if")
    assert_includes condition, NOT_A_DRAFT
    assert_includes condition, "needs.changes.outputs.ios == 'true'"
  end

  # `build` and `desktop` are required. A newer skipped twin on the same commit would stand in for a red
  # or unfinished one, so neither may skip on a draft or on the ready_for_review run.
  def test_no_other_job_depends_on_the_draft_state
    (jobs.keys - %w[ios ios-gate]).each do |name|
      refute_match(/draft|ready_for_review|event\.action/, jobs.fetch(name)["if"].to_s, "#{name} must not skip by draft state")
    end
  end

  # The ready run is on the same commit as the draft's run: cancelling either leaves CANCELLED twins of
  # required checks. A group of its own means it neither cancels nor is cancelled.
  def test_a_ready_for_review_run_has_its_own_concurrency_group
    group = workflow.fetch("concurrency").fetch("group")
    assert_equal "${{ github.workflow }}-${{ github.event_name == 'pull_request' && " \
                 "github.event.action != 'ready_for_review' && github.ref || github.run_id }}", group
  end

  # always(), not !cancelled(): a gate skipped by a cancelled run would count as passing.
  def test_the_gate_always_runs_after_ios
    assert_equal "always()", gate.fetch("if")
    assert_equal %w[changes ios], gate.fetch("needs")
    refute gate.key?("continue-on-error")
  end

  # The name is the check a ruleset may require. A draft's run reports under another one, so on a ready
  # pull request the check is missing (which blocks) until the ready run's own gate has finished.
  def test_a_draft_never_reports_under_the_gate_name
    assert_equal "${{ github.event.pull_request.draft && 'iOS gate (draft, not run)' || 'iOS gate' }}", gate.fetch("name")
  end

  def run_gate(draft:, changes:, lane:, ios:)
    step = gate.fetch("steps").fetch(0)
    assert_equal({ "DRAFT" => "${{ github.event.pull_request.draft }}",
                   "CHANGES" => "${{ needs.changes.result }}",
                   "LANE" => "${{ needs.changes.outputs.ios }}",
                   "IOS" => "${{ needs.ios.result }}" }, step.fetch("env"))
    _out, status = Open3.capture2e({ "DRAFT" => draft, "CHANGES" => changes, "LANE" => lane, "IOS" => ios },
                                   "bash", "-e", "-c", step.fetch("run"))
    status.success?
  end

  # DRAFT is "false" on a pull request and empty on a push.
  def test_the_gate_passes_only_on_an_ios_success_or_a_lane_that_is_off
    ["false", ""].each do |draft|
      %w[success failure cancelled skipped].each do |changes|
        ["true", "false", ""].each do |lane|
          ["success", "failure", "cancelled", "skipped", ""].each do |ios|
            green = changes == "success" && [%w[true success], %w[false skipped]].include?([lane, ios])
            assert_equal green, run_gate(draft: draft, changes: changes, lane: lane, ios: ios),
                         "draft=#{draft.inspect} changes=#{changes} lane=#{lane.inspect} ios=#{ios.inspect}"
          end
        end
      end
    end
  end

  # Red on every draft is the noise #1901 is about.
  def test_a_draft_is_not_red
    assert run_gate(draft: "true", changes: "success", lane: "true", ios: "skipped")
  end
end
