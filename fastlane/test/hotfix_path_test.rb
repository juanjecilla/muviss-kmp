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

  def test_release_candidate_uploads_to_the_track_its_stage_chose
    build = workflow("release-rc.yml").dig("jobs", "build", "with")
    assert_equal "${{ needs.tag.outputs.track }}", build["upload_track"]
    assert_nil build["upload_internal"], "the old boolean is gone"
  end

  def test_the_tag_job_chooses_the_track_and_fails_rather_than_guess
    rc = workflow("release-rc.yml")
    assert_equal "${{ steps.track.outputs.track }}", rc.dig("jobs", "tag", "outputs", "track")
    step = step_named(steps(rc.dig("jobs", "tag")), "Choose the Play track")
    assert_equal "track", step["id"]
    assert_includes step["run"], "rc-track"
    assert_includes step["run"], "hotfix/*"
    assert_includes step["run"], "$GITHUB_OUTPUT"
    assert_equal "read", rc.dig("jobs", "tag", "permissions", "issues")
  end

  def test_a_candidate_is_recorded_on_its_track_only_after_the_upload
    rc = workflow("release-rc.yml")
    job = rc.dig("jobs", "record-track")
    assert_equal "needs.build.outputs.uploaded == 'true'", job["if"]
    assert_includes job["needs"], "build"
    assert_equal "write", job.dig("permissions", "issues")
    assert_includes step_named(steps(job), "Record the candidate's track")["run"], "record-track"
  end

  def test_the_reusable_build_uploads_to_the_named_track_and_reports_it
    build = YAML.load_file(File.join(REPO, ".github/workflows/android-release-build.yml"))
    assert_equal "none", build.dig(true, "workflow_call", "inputs", "upload_track", "default")
    assert_equal "${{ jobs.build.outputs.uploaded }}", build.dig(true, "workflow_call", "outputs", "uploaded", "value")
    step = step_named(steps(build.dig("jobs", "build")), "Upload to Google Play")
    assert_includes step["run"], "fastlane android upload track:"
    assert_equal "${{ steps.play.outputs.uploaded }}", build.dig("jobs", "build", "outputs", "uploaded")
    assert_includes step["run"], %(echo "uploaded=true" >> "$GITHUB_OUTPUT")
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
    assert_match(/\n    if track == "production" && !validate_only\n.*release_promote\("finalize-superseded", after\.join\(","\)\)\n    end\n  end\n/m, lane)
    # A no-op marks nothing (CodeRabbit round 3): the mark belongs to the change that happened.
    assert_match(/if changes && displaced && !validate_only\n/, lane)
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

  def test_play_promote_has_an_upload_action_that_goes_through_the_upload_lane
    dispatch = workflow("play-promote.yml").dig(true, "workflow_dispatch", "inputs")
    assert_includes dispatch["action"]["options"], "upload"
    assert_equal %w[internal beta production], dispatch["track"]["options"]
    assert_equal "", dispatch["run_id"]["default"]
    run = step_named(steps(workflow("play-promote.yml").dig("jobs", "promote")), "Run fastlane")["run"]
    assert_includes run, "fastlane android upload \"track:$TRACK\""
    assert_includes run, "gh run download"
    assert_includes run, "gh release download"
    assert_includes run, "muviss-android-$TAG"
    # Fastlane lanes run under fastlane/: the AAB is absolute (#1518 review).
    assert_includes run, %(aabs=("$PWD"/artifacts/*.aab))
    refute_includes run, "aabs=(artifacts/*.aab)"
    # The supersede belongs to the lane (mark before, finalize after), not to a result file.
    refute_includes run, "REPLACED"
    refute_includes run, "record-superseded"
    assert_includes run, %(by:${BY#v})
  end

  def test_the_promote_and_beta_lanes_are_idempotent
    fastfile = File.read(File.join(REPO, "fastlane/Fastfile"))
    beta = fastfile[/  lane :beta do \|options\|.*?\n  end\n/m]
    promote = fastfile[/  lane :promote do \|options\|.*?\n  end\n/m]
    assert_includes beta, "PlayTarget.already_on?"
    assert_includes beta, "nothing to promote"
    assert_includes promote, "PlayTarget.already_on?"
    assert_includes promote, 'track: "production"'
  end

  def test_the_release_pr_is_approved_by_the_approver_app_for_the_judged_head_only
    wf = workflow("release-pr-approve.yml")
    job = wf.dig("jobs", "approve")
    assert_equal "release-approval", job["environment"]
    names = steps(job).map { |st| st["name"] }
    judge = step_named(steps(job), "Judge the commits")
    assert_includes judge["run"], "release_approval.rb check"
    approve = step_named(steps(job), "Approve the head")
    assert_includes approve["run"], "event=APPROVE"
    assert_includes approve["run"], "commit_id=\"$HEAD_SHA\""
    assert_equal "${{ github.event.pull_request.head.sha }}", approve["env"]["HEAD_SHA"]
    assert_equal "${{ steps.approver.outputs.token }}", approve["env"]["GH_TOKEN"]
    # The judgement reads the script from the base branch, never from the PR head.
    checkout = steps(job).find { |st| st["uses"].to_s.start_with?("actions/checkout") }
    assert_equal "${{ github.event.pull_request.base.sha }}", checkout["with"]["ref"]
    refute_includes names.join(" "), "pull_request_target"
  end

  def test_a_release_pr_is_judged_only_for_release_or_hotfix_branches
    job = workflow("release-pr-approve.yml").dig("jobs", "approve")
    assert_includes job["if"], "startsWith(github.head_ref, 'release/')"
    assert_includes job["if"], "startsWith(github.head_ref, 'hotfix/')"
    assert_includes job["if"], "!github.event.pull_request.draft"
  end

  # CodeRabbit round 4 (#1518): SUPPLY_VALIDATE_ONLY publishes nothing, so the lane must not record a supersede for
  # it, and the finalize after a change must use what Play lists then, not the candidate's code.
  def test_the_upload_lane_writes_no_supersede_under_validate_only_and_reads_production_after_the_change
    lane = File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :upload do.*?\n  end\n/m]
    assert_includes lane, "SUPPLY_VALIDATE_ONLY"
    assert_includes lane, "if changes && displaced && !validate_only"
    refute_includes lane, "+ [code]", "the candidate's code is not assumed to be on production"
    finalize_at = lane.rindex('release_promote("finalize-superseded"')
    reread_at = lane.rindex('google_play_track_version_codes(track: "production"')
    assert reread_at && finalize_at && reread_at < finalize_at, "production is read before it is finalized"
    assert_includes lane[(reread_at - 200)...reread_at], "begin", "a failed re-read stops the finalize"
  end
end
