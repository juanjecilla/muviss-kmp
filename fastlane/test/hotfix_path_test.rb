# The hotfix path (ADR 0030, amendment 2026-12-12): a hotfix/* candidate skips
# Play's internal track, and merging it sends its AAB straight to production.
# The workflows are YAML, so these tests read them as data and pin the routing
# the way pr_guards_test.rb pins its job names: a rename or a dropped guard fails
# here, not on a 1.x.y release day.
#   ruby fastlane/test/hotfix_path_test.rb
require "minitest/autorun"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class HotfixPathTest < Minitest::Test
  def workflow(name)
    YAML.load_file(File.join(REPO, ".github/workflows", name))
  end

  def steps(job)
    job.fetch("steps")
  end

  def step_named(steps, fragment)
    found = steps.select { |s| s["name"].to_s.include?(fragment) }
    assert_equal 1, found.size, "expected exactly one step named like #{fragment.inspect}"
    found.first
  end

  def test_release_candidate_skips_internal_for_hotfixes_only
    build = workflow("release-rc.yml").dig("jobs", "build", "with")
    assert_equal "${{ !startsWith(github.ref_name, 'hotfix/') }}", build["upload_internal"]
  end

  def test_release_candidate_pre_release_says_a_hotfix_is_not_on_internal
    script = steps(workflow("release-rc.yml").dig("jobs", "prerelease")).find { |s| s["name"] == "Publish the GitHub pre-release" }["run"]
    assert_includes script, "not on Play's internal track"
    assert_includes script, "Google Play's production track"
    assert_includes script, "100% when none is staged"
    refute_includes script, "at 20%"
    assert_includes script, "Google Play's internal track.\""
  end

  def test_release_candidate_builds_and_publishes_a_hotfix_pre_release
    rc = workflow("release-rc.yml")
    assert_equal "${{ needs.tag.outputs.tag }}", rc.dig("jobs", "prerelease", "steps")
                                                  .find { |s| s["uses"].to_s.start_with?("actions/checkout") }["with"]["ref"]
    assert_equal "./.github/workflows/android-release-build.yml", rc.dig("jobs", "build", "uses")
    assert_includes rc.dig("jobs", "prerelease", "needs"), "build"
  end

  def test_the_beta_promotion_skips_hotfixes
    promote = workflow("release.yml").dig("jobs", "promote")
    step = step_named(steps(promote), "Promote the beta RC")
    assert_equal "${{ !startsWith(github.head_ref, 'hotfix/') }}", step["if"]
  end

  def test_a_hotfix_is_promoted_from_its_pre_release_to_production
    promote = workflow("release.yml").dig("jobs", "promote")
    step = step_named(steps(promote), "Promote the hotfix candidate")
    assert_equal "${{ startsWith(github.head_ref, 'hotfix/') }}", step["if"]
    script = step.dig("run")
    assert_includes script, %(gh release download "$RC_TAG" --pattern '*.aab')
    assert_includes script, "fastlane android upload track:production branch:hotfix"
    # Fastlane lanes run under fastlane/: the AAB must be an absolute path (CodeRabbit, #1518).
    assert_includes script, %(aabs=("$PWD"/artifacts/*.aab))
    refute_includes script, "aabs=(artifacts/*.aab)"
    # The release the hotfix took over is closed as superseded (#1521). The lane owns the whole
    # sequence (mark before the upload, finalize after), so the step passes the version and no
    # result file; a file lost between the two steps was the round 2 hole.
    assert_includes script, "by:$VERSION"
    refute_includes script, "REPLACED"
    refute_includes script, "record-superseded"
    refute_includes script, "rollout:0.2" # the fraction is the track check's, not the step's
    assert_includes script, "record-production"
    refute_includes script, "allow_internal"
    refute_includes script, "android promote"
    env = step["env"]
    assert_equal "${{ needs.tag.outputs.rc_tag }}", env["RC_TAG"]
    assert_equal "${{ needs.tag.outputs.rc_version_code }}", env["VERSION_CODE"]
  end

  def test_the_hotfix_step_still_needs_the_production_environment
    promote = workflow("release.yml").dig("jobs", "promote")
    assert_equal "production", promote["environment"]
  end

  def test_the_upload_lane_checks_the_track_before_uploading
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :upload do.*?\n  end\n/m]
    refute_nil lane, "the upload lane exists"
    assert_includes lane, "PlayTarget.decide"
    assert_includes lane, "UI.user_error!(decision[:reason])"
    assert_includes lane, "skip_upload_metadata: !listing"
    assert_includes lane, "stage_changelogs!(code)"
    assert_includes lane, "staged_production_release"
  end

  def test_the_upload_lane_resolves_its_aab_against_the_repo_root
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :upload do.*?\n  end\n/m]
    # Lanes run under fastlane/, so the existence check and the upload use the same resolved path.
    assert_includes lane, "aab_path = File.expand_path(aab, REPO_ROOT)"
    assert_includes lane, "File.exist?(aab_path)"
    assert_includes lane, "aab: aab_path"
    refute_includes lane, "File.exist?(aab)\n"
  end

  def test_the_upload_lane_marks_the_displaced_release_before_the_upload_and_finalizes_after_it
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :upload do.*?\n  end\n/m]
    mark_at = lane.index('release_promote("mark-superseding"')
    upload_at = lane.index("upload_to_play_store(")
    finalize_at = lane.rindex('release_promote("finalize-superseded"')
    assert mark_at && upload_at && finalize_at, "the lane has all three steps"
    assert mark_at < upload_at && upload_at < finalize_at, "mark, upload, finalize, in that order"
    refute_includes lane, "REPLACED_RESULT_FILE", "no result file: the mark is durable on its own"
  end

  def test_finalize_runs_on_the_noop_path_as_well_as_after_an_upload
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :upload do.*?\n  end\n/m]
    # Outside the if/else, so a noop (production already holds the candidate) finishes a supersede
    # whose upload landed before a kill (round 2: a rerun saw noop and lost the replaced identity).
    assert_match(/\n    release_promote\("finalize-superseded", \(track_codes\["production"\] .*\) if track == "production"\n  end\n/, lane)
    # A no-op marks nothing (CodeRabbit round 3): the mark belongs to the change that happened.
    assert_match(/if changes && displaced\n/, lane)
    assert_includes lane, "when :noop"
  end

  def test_the_promote_job_shares_the_play_promote_group_with_the_ramp
    job = File.read(File.join(REPO, ".github/workflows/release.yml"))[/^  promote:\n.*?(?=^  android-dispatch:)/m]
    assert_includes job, "group: play-promote"
    assert_includes job, "cancel-in-progress: false"
  end

  def test_the_internal_lane_still_owns_listing_and_screenshots
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :internal do.*?\n  end\n/m]
    assert_includes lane, 'track: "internal"'
    assert_includes lane, "check-listing"
  end
end
