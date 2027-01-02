require "minitest/autorun"
require "yaml"

# The manual retire workflow (#1571, #1582): its trigger, inputs, permissions, the Play serialisation group, the production
# approval job ahead of the apply job, the pinned actions, and the secrets it reads, which must be ones release-promote
# already reads.
class RetireReleaseWorkflowTest < Minitest::Test
  REPO = File.expand_path("../..", __dir__)

  def workflow(name)
    YAML.load_file(File.join(REPO, ".github/workflows", name))
  end

  def retire
    @retire ||= workflow("retire-release.yml")
  end

  def trigger
    retire["on"] || retire[true]
  end

  def job(name)
    retire.fetch("jobs").fetch(name)
  end

  def test_the_only_trigger_is_a_manual_dispatch
    assert_equal %w[workflow_dispatch], trigger.keys
  end

  def test_the_inputs_are_the_two_versions_the_two_overrides_and_dry_run
    inputs = trigger.fetch("workflow_dispatch").fetch("inputs")
    assert_equal %w[accept_not_carried by dry_run ios_never_built version], inputs.keys.sort
    assert inputs["version"]["required"], "version is required"
    assert inputs["by"]["required"], "by is required"
    assert_equal "boolean", inputs["ios_never_built"]["type"]
    assert_equal false, inputs["ios_never_built"]["default"]
    assert_match(/truly lists no build/, inputs["ios_never_built"]["description"])
    assert_equal "boolean", inputs["dry_run"]["type"]
    assert_equal true, inputs["dry_run"]["default"], "a dispatch is a dry run until dry_run is unticked"
  end

  # The override of the carried-commits check (#1879) names commits, so it cannot accept one the operator has not seen.
  def test_the_accepted_commits_are_an_optional_list_that_both_jobs_check_and_pass_on
    input = trigger.fetch("workflow_dispatch").fetch("inputs").fetch("accept_not_carried")
    assert_equal "string", input["type"]
    assert_equal "", input["default"]
    { "retire-dry-run" => "Print what the retirement would do", "retire" => "Retire the version" }.each do |name, title|
      step = job(name)["steps"].find { |s| s["name"] == title }
      assert_equal "${{ inputs.accept_not_carried }}", step.dig("env", "ACCEPT_NOT_CARRIED"), name
      refute_includes step["run"], "inputs.", "#{name}: the input reaches the shell through env only"
      assert_includes step["run"], '^[0-9a-f]{40}(,[0-9a-f]{40})*$', name
      assert_includes step["run"], 'ARGS+=("--accept-not-carried=$ACCEPT_NOT_CARRIED")', name
    end
  end

  def test_the_workflow_grants_only_contents_read_and_the_apply_job_issues_write
    assert_equal({ "contents" => "read" }, retire["permissions"])
    assert_equal({ "contents" => "read", "actions" => "read", "issues" => "write" }, job("retire")["permissions"],
                 "the retire command edits and closes the release issue, reads the release-rc runs (#1589), and nothing more")
    assert_equal({ "contents" => "read", "actions" => "read", "issues" => "read" }, job("retire-dry-run")["permissions"],
                 "the dry run only reads the issue and the release-rc runs")
  end

  # Only the apply job is serialised with the Play writers (#1582). The dry run must not take the group: a pending Play halt
  # in play-promote would be replaced by a queued preview, and the replaced-run reporter does not watch play-promote.yml.
  def test_only_the_apply_job_takes_the_play_promote_group_and_never_cancels
    concurrency = job("retire").fetch("concurrency")
    assert_equal "play-promote", concurrency["group"], "the apply job takes the group every Play writer takes (#1582)"
    assert_equal false, concurrency["cancel-in-progress"], "the apply job never cancels a run queued behind it"
  end

  def test_the_dry_run_takes_no_concurrency_group_so_it_cannot_replace_a_queued_halt
    refute job("retire-dry-run").key?("concurrency"), "a preview in play-promote could replace a pending Play halt"
  end

  def test_no_job_but_apply_takes_a_concurrency_group
    grouped = retire.fetch("jobs").select { |_, j| j.key?("concurrency") }.keys
    assert_equal %w[retire], grouped
    refute retire.key?("concurrency"), "a workflow-level group would hold play-promote during the approval too"
  end

  # The approval is a job of its own with no concurrency group, as in play-promote.yml (review on #1616): a run waiting for
  # approval must hold nothing, or a Play halt queued on play-promote waits behind it until approval or GitHub's timeout.
  def test_the_approval_job_waits_for_production_outside_the_group_and_only_on_apply
    approve = job("approve-production")
    assert_equal "production", approve["environment"]
    refute approve.key?("concurrency"), "a pending approval in play-promote would hold back a Play halt"
    assert_equal({ "contents" => "read" }, approve["permissions"], "the approval job writes nothing")
    assert_equal "${{ !inputs.dry_run }}", approve["if"], "a dry run asks for no approval"
  end

  def test_the_apply_job_needs_the_approval_and_waits_for_no_second_one
    assert_equal "approve-production", job("retire")["needs"]
    refute job("retire").key?("environment"), "the apply job must not hold the group while waiting for an approval"
    assert_equal "${{ !inputs.dry_run }}", job("retire")["if"]
  end

  def test_the_dry_run_waits_for_no_approval
    refute job("retire-dry-run").key?("environment"), "the dry run needs no approval: it changes nothing"
    refute job("retire-dry-run").key?("needs"), "the dry run does not wait on the approval job"
    assert_equal "${{ inputs.dry_run }}", job("retire-dry-run")["if"]
  end

  def test_only_the_apply_job_writes_issues
    writers = retire.fetch("jobs").select { |_, j| (j["permissions"] || {}).value?("write") }.keys
    assert_equal %w[retire], writers, "the apply job is the only job with a write scope"
  end

  def test_every_action_is_pinned_to_a_full_commit_sha
    retire.fetch("jobs").each_value do |j|
      j.fetch("steps").each do |step|
        next unless step["uses"]
        assert_match(/@[0-9a-f]{40}\z/, step["uses"], "#{step['uses']} is pinned to a full sha")
      end
    end
  end

  def test_the_secrets_read_are_ones_release_promote_already_reads
    promote = workflow("release-promote.yml").fetch("jobs").fetch("promote").fetch("steps")
    known = promote.flat_map { |s| (s["env"] || {}).values }.grep(/secrets\./).uniq
    used = retire.fetch("jobs").values.flat_map { |j| j.fetch("steps") }.flat_map { |s| (s["env"] || {}).values }
                 .grep(/secrets\./).uniq
    assert_empty used - known, "retire reads only secrets the promote job already reads"
    refute_includes used, "${{ secrets.RELEASE_APP_PRIVATE_KEY }}", "no App key: the command needs no App token"
    refute_includes used, "${{ secrets.RELEASE_APP_ID }}", "no App id: the command needs no App token"
  end

  def test_the_run_steps_print_no_secret_and_write_the_summary_from_the_command_log
    retire.fetch("jobs").each_value do |j|
      j.fetch("steps").each do |step|
        next unless step["run"]
        refute_match(/echo\s+.*secrets\./, step["run"], "no step echoes a secret")
        refute_match(/set -x/, step["run"], "no step traces its commands")
      end
    end
    run = job("retire")["steps"].find { |s| s["name"] == "Retire the version" }.fetch("run")
    assert_match(/ruby fastlane\/release_promote\.rb "\$\{ARGS\[@\]\}"/, run)
    assert_match(/ARGS=\(retire "\$VERSION" "\$BY"\)/, run)
    assert_match(/--ios-never-built/, run)
    assert_match(/GITHUB_STEP_SUMMARY/, run)
  end

  def test_the_dry_run_sets_dry_run_true_and_the_apply_job_sets_it_false
    dry = job("retire-dry-run")["steps"].find { |s| s["name"] == "Print what the retirement would do" }
    assert_equal "true", dry.dig("env", "DRY_RUN")
    apply = job("retire")["steps"].find { |s| s["name"] == "Retire the version" }
    assert_equal "false", apply.dig("env", "DRY_RUN")
  end
end
