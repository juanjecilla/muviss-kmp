# dependabot-approve.yml (#1385) approves a Dependabot PR once CI and PR guards are green for the tested
# commit. The race it closes is in the shape: the required-checks lookup lists only the contexts that have
# already reported, so the approval has to wait for each workflow's own run for that commit. This test
# reads the workflow and pins that shape: the run check exists, names both workflows, comes before the
# required-checks lookup, and the job can read Actions for it.
#
#   ruby scripts/ci/test/dependabot_approve_test.rb
require "minitest/autorun"
require "yaml"
require "date"

WORKFLOW = File.expand_path("../../../.github/workflows/dependabot-approve.yml", __dir__)

class DependabotApproveTest < Minitest::Test
  def workflow
    @workflow ||= YAML.safe_load(File.read(WORKFLOW), permitted_classes: [Symbol, Date, Time], aliases: true)
  end

  def job
    workflow.fetch("jobs").fetch("approve")
  end

  def decide_script
    job.fetch("steps").find { |step| step["id"] == "decide" }.fetch("run")
  end

  def test_the_job_can_read_actions_to_see_the_runs
    assert_equal "read", job.fetch("permissions").fetch("actions")
  end

  def test_the_approval_waits_for_both_workflows_to_finish_green_for_the_tested_commit
    assert_match(/for workflow in ci\.yml pr-guards\.yml; do/, decide_script)
    assert_includes decide_script, %(--commit "$TESTED_SHA")
    assert_includes decide_script, %(--event pull_request)
    assert_includes decide_script, %("completed/success")
  end

  def test_the_run_check_comes_before_the_required_checks_lookup
    run_check = decide_script.index("for workflow in ci.yml pr-guards.yml")
    lookup = decide_script.index("gh pr checks")
    refute_nil run_check
    refute_nil lookup
    assert_operator run_check, :<, lookup, "the required-checks lookup must not be the only gate (#1385)"
  end

  def test_the_approval_step_still_runs_only_after_a_decision_to_approve
    approve = job.fetch("steps").find { |step| step["name"] == "Approve as the approver App" }
    assert_equal "steps.decide.outputs.number != ''", approve.fetch("if")
  end
end
