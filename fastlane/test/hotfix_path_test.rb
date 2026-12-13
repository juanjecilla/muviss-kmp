# Text and structure tests for the hotfix path (ADR 0030, amendment 2026-12-12): the workflows that send a hotfix
# to production, and the upload lane that does it. Run: ruby fastlane/test/hotfix_path_test.rb
require "minitest/autorun"
require "yaml"

class HotfixPathTest < Minitest::Test
  REPO = File.expand_path("../..", __dir__)

  def read(rel)
    File.read(File.join(REPO, rel))
  end

  def workflow(name)
    YAML.safe_load(read(".github/workflows/#{name}"), permitted_classes: [Symbol], aliases: true)
  end

  def steps(job)
    job.fetch("steps")
  end

  def step_named(list, name)
    list.find { |st| st["name"] == name } || raise("no step named #{name.inspect}")
  end

  def upload_lane
    read("fastlane/Fastfile")[/  lane :upload do.*?\n  end\n/m]
  end

  def test_release_candidates_for_a_hotfix_are_not_uploaded_to_internal
    job = workflow("release-rc.yml").dig("jobs", "build")
    assert_equal "${{ !startsWith(github.ref_name, 'hotfix/') }}", job.dig("with", "upload_internal")
  end

  def test_the_promote_job_shares_the_play_promote_group_and_is_not_cancelled
    job = workflow("release.yml").dig("jobs", "promote")
    assert_equal "play-promote", job.dig("concurrency", "group")
    assert_equal false, job.dig("concurrency", "cancel-in-progress")
  end

  def test_the_beta_promotion_skips_a_hotfix
    job = workflow("release.yml").dig("jobs", "promote")
    beta = step_named(steps(job), "Promote the beta RC to production (20%)")
    assert_equal "${{ !startsWith(github.head_ref, 'hotfix/') }}", beta["if"]
  end

  def test_the_hotfix_step_uploads_the_prerelease_aab_straight_to_production
    job = workflow("release.yml").dig("jobs", "promote")
    step = step_named(steps(job), "Promote the hotfix candidate straight to production")
    assert_equal "${{ startsWith(github.head_ref, 'hotfix/') }}", step["if"]
    script = step["run"]
    assert_includes script, %(gh release download "$RC_TAG" --pattern '*.aab')
    assert_includes script, "fastlane android upload track:production branch:hotfix"
    # Fastlane lanes run under fastlane/: the AAB is an absolute path, or it does not resolve.
    assert_includes script, %(aabs=("$PWD"/artifacts/*.aab))
    refute_includes script, "aabs=(artifacts/*.aab)"
    # Sent to production at the staged fraction or 100%, never the 20% the beta step uses.
    refute_includes script, "rollout:0.2"
  end

  def test_the_upload_lane_resolves_a_repo_relative_aab_against_the_repo_root
    assert_includes upload_lane, "aab_path = File.expand_path(aab, REPO_ROOT)"
    assert_includes upload_lane, 'UI.user_error!("No AAB at #{aab_path}") unless File.exist?(aab_path)'
  end

  def test_the_upload_lane_decides_with_the_play_target_and_the_staged_fraction
    lane = upload_lane
    assert_includes lane, "PlayTarget.decide("
    assert_includes lane, "production_staged: staged"
    assert_includes lane, "staged = track == \"production\" ? staged_production_fraction : nil"
    assert_includes lane, "UI.user_error!(decision[:reason]) if decision[:action] == :refuse"
  end

  def test_a_code_already_on_another_track_is_promoted_not_uploaded_again
    lane = upload_lane
    assert_includes lane, "when :promote"
    assert_includes lane, "track: decision[:from],"
    assert_includes lane, "track_promote_to: track,"
  end

  def test_the_staged_fraction_read_is_read_only
    fastfile = read("fastlane/Fastfile")
    helper = fastfile[/  def staged_production_fraction.*?\n  end\n/m]
    assert helper, "the helper exists"
    assert_includes helper, "client.abort_current_edit"
    assert_includes helper, "[PlayRollout::IN_PROGRESS, PlayRollout::HALTED]"
    refute_includes helper, "commit_current_edit"
    refute_includes helper, "update_track"
  end

  def test_the_hotfix_step_names_the_rc_tag_so_the_lane_does_not_read_head
    # The promote job checks out the merged ref, not the RC commit: RELEASE_TAG is what keeps the version code right.
    job = workflow("release.yml").dig("jobs", "promote")
    step = step_named(steps(job), "Promote the hotfix candidate straight to production")
    assert_equal "${{ needs.tag.outputs.rc_tag }}", step.dig("env", "RELEASE_TAG")
  end

  def test_the_promote_branch_of_upload_passes_the_candidate_code_to_supply
    # Without version_code Supply takes the production source release whose status is `completed`, not the candidate.
    lane = upload_lane
    promote = lane[/when :promote\n.*?\n    else/m]
    assert promote, "the promote branch exists"
    assert_includes promote, "version_code: code,"
  end

  def test_the_develop_promote_and_beta_lanes_pass_the_expected_code_to_supply
    fastfile = read("fastlane/Fastfile")
    %w[beta promote].each do |name|
      lane = fastfile[/  lane :#{name} do.*?\n  end\n/m]
      assert lane, "the #{name} lane exists"
      assert_includes lane, "version_code_opt = options[:version_code] ? { version_code: Integer(options[:version_code]) } : {}"
      assert_includes lane, "**version_code_opt,"
    end
  end

  def test_the_upload_lane_records_nothing_on_its_own
    # The supersede bookkeeping is not part of the minimal hotfix path: the lane writes no release-issue state.
    refute_includes upload_lane, "release_promote("
    refute_includes upload_lane, "superseding"
  end

  def test_the_pr_guards_run_this_test_and_the_play_target_table
    text = read(".github/workflows/pr-guards.yml")
    assert_includes text, "ruby fastlane/test/hotfix_path_test.rb"
    assert_includes text, "ruby fastlane/test/play_target_test.rb"
  end
end
