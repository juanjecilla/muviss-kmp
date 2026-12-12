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
    assert_includes script, "Google Play's production track at 20%"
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
    assert_includes lane, "staged_production_fraction"
  end

  def test_the_internal_lane_still_owns_listing_and_screenshots
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :internal do.*?\n  end\n/m]
    assert_includes lane, 'track: "internal"'
    assert_includes lane, "check-listing"
  end
end
