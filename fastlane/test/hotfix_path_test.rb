# The hotfix path (ADR 0030, amendment 2026-12-12): a hotfix/* candidate skips
# Play's internal track, and merging it sends its AAB straight to production.
# The workflows are YAML, so these tests read them as data and pin the routing
# the way pr_guards_test.rb pins its job names: a rename or a dropped guard fails
# here, not on a 1.x.y release day.
#   ruby fastlane/test/hotfix_path_test.rb
require "minitest/autorun"
require "fileutils"
require "open3"
require "tmpdir"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class HotfixPathTest < Minitest::Test
  def workflow(name)
    YAML.load_file(File.join(REPO, ".github/workflows", name))
  end

  # The iOS job is skipped once the retire command has ended the version's iOS track, and the tag job asks the marker
  # with the issues read it already has (no permission added).
  def test_the_rc_workflow_skips_the_ios_upload_for_a_retired_version
    rc = workflow("release-rc.yml")
    tag_steps = steps(rc.dig("jobs", "tag"))
    check = tag_steps.find { |s| s["id"] == "ios-retired" }
    refute_nil check, "the tag job asks whether the iOS track was retired"
    assert_match(/release_promote\.rb ios-retired "\$VERSION"/, check["run"])
    assert_equal "${{ steps.ios-retired.outputs.retired }}", rc.dig("jobs", "tag", "outputs", "ios_retired")
    assert_includes rc.dig("jobs", "ios", "if"), "needs.tag.outputs.ios_retired != 'true'"
    assert_equal "read", rc.dig("jobs", "tag", "permissions", "issues"), "the check reads issues the tag job already had"
    assert_nil rc.dig("jobs", "ios", "permissions"), "the iOS job gains no permission"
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
    assert_includes script, "uploaded to Google Play's $TRACK track", "the description names the track it reached, not a fixed one"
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
    run = step_named(steps(workflow("play-promote.yml").dig("jobs", "promote-ungated")), "Run fastlane")["run"]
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
    # The production check decides before any source track is required (CodeRabbit round 1, #1531): the plan is
    # PlayTarget.promotion_plan, and it reads production before the lane refuses for a missing source.
    assert_includes promote, "plan = PlayTarget.promotion_plan("
    assert_operator promote.index('google_play_track_version_codes(track: "production"'), :<, promote.index("plan = PlayTarget.promotion_plan(")
  end

  # The approver's key is an environment secret. The workflow that reaches it is trusted only if no pull request
  # can change what runs: a workflow_run runs the definition from the default branch, and the environment allows
  # that branch alone (#1532, CodeRabbit round 1). These tests pin that shape.
  def test_the_release_pr_approver_runs_only_from_a_completed_check_on_the_default_branch
    wf = workflow("release-pr-approve.yml")
    on_events = wf[true] || wf["on"]
    assert_equal %w[workflow_run], on_events.keys, "no pull_request trigger: a PR must not run this job"
    assert_equal ["CI", "PR guards"], on_events["workflow_run"]["workflows"]
    assert_equal ["completed"], on_events["workflow_run"]["types"]
    assert_equal({ "contents" => "read" }, wf["permissions"])
  end

  def test_the_approver_job_is_gated_to_its_environment_and_to_same_repository_heads
    job = workflow("release-pr-approve.yml").dig("jobs", "approve")
    assert_equal "release-approval", job["environment"]
    assert_equal "github.event.workflow_run.head_repository.full_name == github.repository", job["if"]
    assert_equal({ "contents" => "read", "pull-requests" => "read" }, job["permissions"])
  end

  def test_the_approver_checks_out_the_default_branch_and_never_the_pr
    job = workflow("release-pr-approve.yml").dig("jobs", "approve")
    checkout = steps(job).find { |st| st["uses"].to_s.start_with?("actions/checkout") }
    assert_equal "${{ github.event.repository.default_branch }}", checkout["with"]["ref"]
    text = YAML.dump(job)
    refute_includes text, "github.event.pull_request", "nothing in the job reads the PR event"
  end

  def test_the_approver_judges_and_approves_only_the_head_it_checked_and_only_release_shapes
    job = workflow("release-pr-approve.yml").dig("jobs", "approve")
    run = step_named(steps(job), "Judge and approve the release PRs on this head")["run"]
    assert_includes run, "ruby fastlane/release_approval.rb check"
    assert_includes run, 'main:release/*|main:hotfix/*|develop:back-merge/*|*:forward/pr-*)'
    assert_includes run, 'check "$number" "$HEAD_SHA"'
    assert_includes run, 'commit_id="$HEAD_SHA" -f event=APPROVE'
    env = step_named(steps(job), "Judge and approve the release PRs on this head")["env"]
    assert_equal "${{ github.event.workflow_run.head_sha }}", env["HEAD_SHA"]
    assert_equal "${{ steps.approver.outputs.token }}", env["GH_TOKEN"]
    # The head is re-read before the judgement and again before the approval: a push in between is not approved.
    assert_operator run.index('"$live" != "$HEAD_SHA"'), :<, run.index("ruby fastlane/release_approval.rb check")
    assert_operator run.index("release_approval.rb still"), :>, run.index("ruby fastlane/release_approval.rb check")
    assert_operator run.index("release_approval.rb still"), :<, run.index('commit_id="$HEAD_SHA"')
    # #1521 invalidation: stale approvals go before judging, every approval goes on a refusal, a hold or a moved head,
    # and a failed dismissal fails the job (the dismiss helper exits 1).
    assert_includes run, 'ruby fastlane/release_approval.rb dismiss "$1" "$2" "$3" "$4" "$5"'
    assert_operator run.index('dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean'), :<, run.index("ruby fastlane/release_approval.rb check")
    assert_includes run, 'dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" refused'
    assert_operator run.rindex('dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" refused'), :>, run.index("ruby fastlane/release_approval.rb check")
    # A PR that is closed or a draft at the final read (still exit 4) is skipped: no approval, and no review POST after it.
    # The skip is written to the job summary, which already says "Approvable" (review on #1558, round 13).
    assert_includes run, %q{
      echo "- #$number: it is closed or a draft now; not approved." >> "$GITHUB_STEP_SUMMARY"
      continue ;;}
    # The 4) arm must belong to the dispatch on the final read's exit, not to any other case (review on #1558, round 18).
    assert_includes run, 'ruby fastlane/release_approval.rb still "$number" "$HEAD_SHA" "$base" "$base_sha" >/dev/null || still=$?'
    still_case = run[/^ *case "\$still" in\n.*?^ *esac/m] or flunk "no dispatch on the final read's exit"
    assert_match(/^ *4\)\n(?: *#.*\n)* *echo "- #\$number: it is closed or a draft now; not approved\." >> "\$GITHUB_STEP_SUMMARY"\n *continue ;;/, still_case)
    # A failed read of the existing approvals fails the job: it is captured before the decision, not piped into grep.
    assert_includes run, 'existing="$(BASE_MARKER="<!-- release-approval: base=$base_sha ref=$base -->" gh api --paginate'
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

  # CodeRabbit round 5 (#1518): every finalize site and every mark is guarded, one test per site.
  def upload_lane
    File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :upload do.*?\n  end\n/m]
  end

  def promote_lane
    File.read(File.join(REPO, "fastlane/Fastfile"))[/  lane :promote do.*?\n  end\n/m]
  end

  # A promotion to production displaces the staged release (round 8, #1518): the mark is written before the change,
  # the finalize after it, both skipped under SUPPLY_VALIDATE_ONLY, and only when the caller names a code.
  def test_the_promote_lane_marks_the_displaced_release_before_the_change
    lane = promote_lane
    mark_at = lane.index('release_promote("mark-superseding"')
    upload_at = lane.index("upload_to_play_store(")
    refute_nil mark_at, "promote never marks what it displaces"
    assert mark_at < upload_at, "the mark must be written before production changes"
  end

  def test_the_promote_lane_finalizes_against_production_after_the_change
    lane = promote_lane
    upload_at = lane.index("upload_to_play_store(")
    finalize_at = lane.rindex('release_promote("finalize-superseded"') # the last finalize is the one after the change
    refute_nil finalize_at, "promote never finalizes a confirmed mark"
    assert finalize_at > upload_at, "finalize reads production after the change"
    read_at = lane.rindex('google_play_track_version_codes(track: "production"') # the last read is the one after the change
    refute_nil read_at, "finalize reads the production codes Play lists"
    assert read_at < finalize_at && read_at > upload_at, "the codes are read after the change, then finalized"
  end

  # A failed post-change read leaves a mark pending while its code is still listed; the next promotion must finish it
  # before it can change the list (round 9, #1518). The reconcile reads production before the change, under the
  # validate-only guard, and a failed read stops the promotion rather than running it blind.
  def test_the_promote_lane_reconciles_before_the_change
    lane = promote_lane
    reconcile_at = lane.index('release_promote("finalize-superseded", listed.join')
    mark_at = lane.index('release_promote("mark-superseding"')
    upload_at = lane.index("upload_to_play_store(")
    refute_nil reconcile_at, "promote never finishes the marks a failed read left pending"
    assert reconcile_at < mark_at && mark_at < upload_at, "reconcile, then mark, then the change"
    refute_nil lane.rindex("unless validate_only", reconcile_at), "the reconcile is skipped under validate-only"
    assert_includes lane, "not promoting blind"
  end

  def test_the_promote_mark_needs_a_code_and_no_validate_only
    lane = promote_lane
    assert_includes lane, "if options[:version_code] && !validate_only"
    assert_includes lane, "unless validate_only"
  end

  def test_both_lanes_read_validate_only_through_one_helper
    fastfile = File.read(File.join(REPO, "fastlane/Fastfile"))
    assert_equal 2, fastfile.scan("validate_only = supply_validate_only?").size
    assert_equal 1, fastfile.scan('ENV["SUPPLY_VALIDATE_ONLY"]').size, "the env check lives only in the helper"
  end

  def test_the_pre_change_finalize_is_skipped_under_validate_only
    lane = upload_lane
    pre = lane.index('release_promote("finalize-superseded", track_codes["production"]')
    assert pre, "the reconcile finalize before the change exists"
    assert_includes lane[pre, 200], "if track == \"production\" && !validate_only"
    assert lane.index("validate_only = ") < pre, "validate_only is defined before the first use"
  end

  def test_the_post_change_finalize_is_skipped_under_validate_only
    lane = upload_lane
    assert_includes lane, "if track == \"production\" && !validate_only\n      after = begin"
  end

  def test_the_mark_is_skipped_under_validate_only
    assert_includes upload_lane, "if changes && displaced && !validate_only"
  end

  def test_every_lane_side_effect_is_after_validate_only_is_defined
    lane = upload_lane
    defined_at = lane.index("validate_only = ")
    %w[release_promote( stage_changelogs! upload_to_play_store(].each do |effect|
      at = lane.index(effect)
      assert at && at > defined_at, "#{effect} comes after validate_only is defined"
    end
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
    fastfile = File.read(File.expand_path("../Fastfile", __dir__))
    %w[beta promote].each do |name|
      lane = fastfile[/  lane :#{name} do.*?\n  end\n/m]
      assert lane, "the #{name} lane exists"
      assert_match(/version_code_opt = .*\{ version_code: /, lane)
      assert_includes lane, "**version_code_opt,"
    end
  end

  def test_the_hotfix_step_does_not_record_production_under_validate_only
    script = step_named(steps(workflow("release.yml").dig("jobs", "promote")), "Promote the hotfix candidate straight to production")["run"]
    assert_includes script, "SUPPLY_VALIDATE_ONLY:-"
    assert_includes script, 'record-production "$VERSION"'
    guard = script.index("SUPPLY_VALIDATE_ONLY:-")
    assert guard < script.index('record-production "$VERSION"'), "the guard comes before the record"
  end
  # ---- the release-rc steps, run as the runner runs them (CodeRabbit round 1, #1530) -------------
  # GitHub runs `run:` with bash -e. A fake `ruby` or `gh` on PATH stands in for the real tools, so these tests exercise
  # the script text itself: a failing track read must stop the step before it writes an output.

  def run_step(job, name, env:, fakes: {})
    script = step_named(steps(workflow("release-rc.yml").dig("jobs", job)), name)["run"]
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      fakes.each do |tool, body|
        path = File.join(bin, tool)
        File.write(path, "#!/bin/sh\n#{body}\n")
        File.chmod(0o755, path)
      end
      out = File.join(dir, "github_output")
      File.write(out, "")
      full = { "PATH" => "#{bin}:#{ENV['PATH']}", "GITHUB_OUTPUT" => out }.merge(env)
      stdout, stderr, status = Open3.capture3(full, "bash", "-e", "-c", script, chdir: dir)
      [status, File.read(out), stderr + stdout, dir]
    end
  end

  def test_a_failed_track_read_fails_the_step_and_writes_no_output
    status, output, log, = run_step("tag", "Choose the Play track",
                                    env: { "BRANCH" => "release/1.8.0" },
                                    fakes: { "ruby" => "echo boom >&2; exit 7" })
    refute status.success?, "a failed track read must fail the step"
    assert_equal "", output, "no track= line may reach the build"
    assert_includes log, "Could not read the Play track"
  end

  def test_a_read_track_is_written_as_the_output
    status, output, = run_step("tag", "Choose the Play track",
                               env: { "BRANCH" => "release/1.8.0" },
                               fakes: { "ruby" => "echo internal" })
    assert status.success?
    assert_equal "track=internal\n", output
  end

  def pre_release_notes(track:, hotfix:, uploaded: "")
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      # `gh release view` finds nothing, so the step creates the release and the fake keeps the notes file it was given.
      File.write(File.join(bin, "gh"), <<~SH)
        #!/bin/sh
        if [ "$1" = release ] && [ "$2" = view ]; then exit 1; fi
        while [ $# -gt 0 ]; do [ "$1" = --notes-file ] && cp "$2" "#{dir}/notes.out"; shift; done
        exit 0
      SH
      File.chmod(0o755, File.join(bin, "gh"))
      script = step_named(steps(workflow("release-rc.yml").dig("jobs", "prerelease")), "Publish the GitHub pre-release")["run"]
      env = { "PATH" => "#{bin}:#{ENV['PATH']}", "GH_TOKEN" => "x", "TAG" => "v1.8.0-rc2",
              "HOTFIX" => hotfix.to_s, "TRACK" => track, "UPLOADED" => uploaded }
      _out, err, status = Open3.capture3(env, "bash", "-e", "-c", script, chdir: dir)
      assert status.success?, err
      File.read(File.join(dir, "notes.out"))
    end
  end

  def test_the_pre_release_names_the_track_it_was_uploaded_to
    assert_includes pre_release_notes(track: "internal", hotfix: false, uploaded: "true"), "uploaded to Google Play's internal track"
    assert_includes pre_release_notes(track: "beta", hotfix: false, uploaded: "true"), "uploaded to Google Play's beta track"
  end

  # The build skips the upload without store credentials and sets no `uploaded` output. The description must not
  # claim the upload happened (CodeRabbit round 2, #1530), and says why nothing was uploaded.
  def test_a_run_without_store_credentials_says_nothing_was_uploaded
    notes = pre_release_notes(track: "internal", hotfix: false, uploaded: "")
    assert_includes notes, "not uploaded to Google Play: no store credentials in this run"
    refute_includes notes, "uploaded to Google Play's"
  end

  def test_an_upload_flag_other_than_true_does_not_claim_an_upload
    notes = pre_release_notes(track: "beta", hotfix: false, uploaded: "false")
    refute_includes notes, "uploaded to Google Play's"
    assert_includes notes, "not uploaded to Google Play"
  end

  def test_the_pre_release_claims_no_track_when_nothing_was_uploaded
    notes = pre_release_notes(track: "", hotfix: false)
    assert_includes notes, "not uploaded to Google Play by this run"
    refute_includes notes, "internal track"
    refute_includes notes, "beta track"
  end

  def test_a_hotfix_pre_release_keeps_its_own_description
    notes = pre_release_notes(track: "none", hotfix: true)
    assert_includes notes, "a hotfix, not on Play's internal track"
  end
  # The supersede marks write the displaced release's issue, so the promote job needs issues: write. Pinned exactly, on
  # that job only, so a later broadening fails here (token-scope widening, for the owner to confirm at merge).
  def test_the_promote_job_has_exactly_the_scopes_it_needs
    workflow = workflow("play-promote.yml")
    assert_equal({ "contents" => "read" }, workflow["permissions"], "the workflow-level scope stays read-only")
    %w[promote-production promote-ungated].each do |job|
      assert_equal({ "contents" => "read", "actions" => "read", "issues" => "write" },
                   workflow.dig("jobs", job, "permissions"), job)
    end
  end
  # CodeRabbit (#1548): a release or hotfix PR from a fork that merges into main is forwarded like any fix. Only this
  # repository's own release or hotfix branch is skipped as already forwarded by its own merge.
  def test_the_main_skip_applies_only_to_this_repositorys_own_release_branches
    run = step_named(steps(workflow("release-forward.yml").dig("jobs", "forward")), "Is this the App's own forward PR")["run"]
    assert_includes run, '"$BASE_REF" == main && "$HEAD_REPO" == "$REPO" && ( "$HEAD_REF" == release/*'
  end

  # #1562: after the approval the work job re-reads production and refuses the change if it was halted or replaced since
  # this run's snapshot. The snapshot is read before the approval, by a job with no environment and its own group.
  def test_the_snapshot_is_read_by_a_read_only_job_with_no_environment_and_its_own_group
    jobs = workflow("play-promote.yml")["jobs"]
    snap = jobs.fetch("snapshot-production")
    refute snap.key?("environment"), "the snapshot runs before the approval, so it must not wait on the environment"
    assert_equal({ "group" => "production-snapshot", "cancel-in-progress" => false }, snap["concurrency"],
                 "the snapshot must not take play-promote: a queued snapshot would replace a pending halt (#1563, round 2)")
    assert_equal({ "contents" => "read" }, snap["permissions"])
    assert_equal snap["if"], jobs.fetch("promote-production")["if"]
    assert_equal "${{ steps.snapshot.outputs.state }}", snap.dig("outputs", "state")
    assert_includes steps(snap).find { |s| s["id"] == "snapshot" }["run"], "production_state out:"
  end

  def test_the_work_job_refuses_a_changed_production_before_it_runs_fastlane
    steps = steps(workflow("play-promote.yml").dig("jobs", "promote-production"))
    recheck = steps.index { |s| s["name"] == "Recheck production since the snapshot" }
    run = steps.index { |s| s["name"] == "Run fastlane" }
    refute_nil recheck
    assert recheck < run, "the recheck must run before the change"
    step = steps[recheck]
    assert_equal "${{ needs.snapshot-production.outputs.state }}", step.dig("env", "BEFORE")
    assert_includes step["run"], "production_guard.rb check"
    assert_includes step["run"], "production_state out:"
  end

  def test_the_ungated_job_has_no_recheck_and_no_snapshot
    ungated = workflow("play-promote.yml").dig("jobs", "promote-ungated")
    refute_match(/production_guard|production_state/, YAML.dump(ungated), "halt and resume are not rechecked")
  end

  # A snapshot in play-promote could replace a halt waiting behind a running job (one pending run per group), and the
  # replaced-run reporter does not watch this workflow. So only the change and the halt take the group (#1563, round 2).
  def test_no_snapshot_takes_the_play_promote_group_so_it_cannot_replace_a_pending_halt
    jobs = workflow("play-promote.yml")["jobs"]
    in_group = jobs.select { |_, j| j.dig("concurrency", "group") == "play-promote" }.keys.sort
    assert_equal %w[promote-production promote-ungated], in_group
  end

  # The halt is refused by Play when a snapshot or ramp edit invalidated its open edit; the step retries it twice, so one
  # more overlapping snapshot does not leave it unapplied (#1635). Only the ungated job runs halt, and its retries are the
  # only ones (a halt is idempotent).
  def test_the_halt_retries_twice_when_an_open_edit_was_invalidated
    run = step_named(steps(workflow("play-promote.yml").dig("jobs", "promote-ungated")), "Run fastlane")["run"]
    assert_includes run, "bundle exec fastlane android halt || { sleep 20; bundle exec fastlane android halt; } " \
                         "|| { sleep 40; bundle exec fastlane android halt; } ;;"
    assert_includes run, "resume) bundle exec fastlane android resume ;;"
    production_run = step_named(steps(workflow("play-promote.yml").dig("jobs", "promote-production")), "Run fastlane")["run"]
    refute_includes production_run, "android halt", "the promote-production job never runs halt"
  end

  # The promote-production rerun promise was false once the recheck refused a rerun after the upload moved production
  # (#1614). The comment says what the rerun does, and points at the open issue.
  def test_the_upload_comment_does_not_promise_a_rerun_always_finishes_the_supersede
    text = step_named(steps(workflow("play-promote.yml").dig("jobs", "promote-production")), "Run fastlane")["run"]
    refute_includes text, "a rerun from any point finishes the supersede",
                    "the promote-production comment must not promise what the recheck refuses (#1614)"
    assert_includes text, "A rerun finishes that supersede only while production is the state this run"
    assert_includes text, "production upload is #1614"
  end

  # ---- the manual production gate (#1545) -----------------------------------------------------
  # play-promote.yml runs a manual action in exactly one of two jobs: the production-gated job or the ungated one. The
  # `if:` conditions are read here with the same operators GitHub accepts (==, !=, &&, ||, parentheses), so a
  # combination that lands in neither or both fails the build, not a dispatch.
  PLAY_PROMOTE_ACTIONS = %w[promote rollout halt resume upload].freeze
  PLAY_PROMOTE_TRACKS = %w[internal beta production].freeze
  PLAY_PROMOTE_GATED = {
    %w[promote internal] => true, %w[promote beta] => true, %w[promote production] => true,
    %w[rollout internal] => true, %w[rollout beta] => true, %w[rollout production] => true,
    %w[upload production] => true,
  }.freeze

  def run_if(expr, action, track)
    raise "unexpected if: #{expr}" unless expr.match?(/\A[\w\s.'=!&|()]+\z/)

    eval(expr.gsub("inputs.action", action.inspect).gsub("inputs.track", track.inspect)) ? true : false
  end

  # approve-production is the approval gate: it carries the same `if:` as the production work job, and is not a
  # place where an action runs, so it is left out of the count.
  def jobs_for(workflow, action, track)
    workflow["jobs"].reject { |name, _| %w[approve-production snapshot-production].include?(name) }
                    .select { |_, job| run_if(job["if"], action, track) }.keys
  end

  def test_every_manual_action_lands_in_exactly_one_job
    workflow = workflow("play-promote.yml")
    PLAY_PROMOTE_ACTIONS.product(PLAY_PROMOTE_TRACKS).each do |action, track|
      landed = jobs_for(workflow, action, track)
      assert_equal 1, landed.size, "#{action}/#{track} lands in #{landed.inspect}, expected exactly one job"
      expected = PLAY_PROMOTE_GATED.fetch([action, track], false) ? "promote-production" : "promote-ungated"
      assert_equal expected, landed.first, "#{action}/#{track}"
    end
  end

  def test_the_production_environment_is_on_the_gate_and_the_ungated_job_references_none
    jobs = workflow("play-promote.yml")["jobs"]
    assert_equal "production", jobs.fetch("approve-production")["environment"]
    refute jobs.fetch("promote-production").key?("environment"), "the work job takes no environment; the gate is its need"
    refute jobs.fetch("promote-ungated").key?("environment"), "the ungated job must not reference any environment"
  end

  def test_the_production_work_job_runs_only_after_its_gate
    jobs = workflow("play-promote.yml")["jobs"]
    assert_equal %w[approve-production snapshot-production], jobs.fetch("promote-production")["needs"]
    assert_equal jobs.fetch("approve-production")["if"], jobs.fetch("promote-production")["if"],
                 "the gate and the work job must be gated on the same actions"
  end

  def test_the_gate_holds_no_concurrency_group_and_only_reads
    gate = workflow("play-promote.yml").dig("jobs", "approve-production")
    refute gate.key?("concurrency"), "a run waiting for the approval must not hold play-promote"
    assert_equal({ "contents" => "read" }, gate["permissions"])
  end

  # #1563 (outside diff): the approver is asked only after the production baseline is read, and the approval carries the
  # snapshot attempt it was given against, so the work job can refuse a snapshot from another attempt.
  def test_the_gate_waits_for_the_snapshot_and_names_the_attempt_it_approved
    gate = workflow("play-promote.yml").dig("jobs", "approve-production")
    assert_equal "snapshot-production", gate["needs"]
    assert_equal "${{ steps.approved.outputs.snapshot_attempt }}", gate.dig("outputs", "snapshot_attempt")
    approved = steps(gate).find { |s| s["id"] == "approved" }
    assert_equal "${{ needs.snapshot-production.outputs.attempt }}", approved.dig("env", "SNAPSHOT_ATTEMPT")
    assert_includes approved["run"], "snapshot_attempt=$SNAPSHOT_ATTEMPT"
  end

  def test_the_snapshot_publishes_the_attempt_it_ran_on
    snap = workflow("play-promote.yml").dig("jobs", "snapshot-production")
    assert_equal "${{ steps.snapshot.outputs.attempt }}", snap.dig("outputs", "attempt")
    assert_equal "${{ github.run_attempt }}", steps(snap).find { |s| s["id"] == "snapshot" }.dig("env", "RUN_ATTEMPT")
  end

  # The work job refuses a change whose approval was given against another attempt's snapshot, before the recheck runs.
  def test_the_work_job_refuses_an_approval_given_for_another_snapshot_attempt
    steps = steps(workflow("play-promote.yml").dig("jobs", "promote-production"))
    check = steps.index { |s| s["name"] == "Check the approval and the snapshot are from the same attempt" }
    recheck = steps.index { |s| s["name"] == "Recheck production since the snapshot" }
    refute_nil check
    assert check < recheck, "the attempt check must run before the recheck"
    env = steps[check]["env"]
    assert_equal "${{ needs.approve-production.outputs.snapshot_attempt }}", env["APPROVED_ATTEMPT"]
    assert_equal "${{ needs.snapshot-production.outputs.attempt }}", env["SNAPSHOT_ATTEMPT"]
    assert_includes steps[check]["run"], '[ -z "$APPROVED_ATTEMPT" ] || [ "$APPROVED_ATTEMPT" != "$SNAPSHOT_ATTEMPT" ]'
  end

  def test_both_work_jobs_have_identical_permissions_and_runner
    jobs = workflow("play-promote.yml")["jobs"]
    gated = jobs.fetch("promote-production")
    ungated = jobs.fetch("promote-ungated")
    expected = { "contents" => "read", "actions" => "read", "issues" => "write" }
    assert_equal expected, gated["permissions"]
    assert_equal expected, ungated["permissions"]
    assert_equal gated["runs-on"], ungated["runs-on"]
  end

  def test_the_work_jobs_share_one_group_and_the_workflow_takes_none
    workflow = workflow("play-promote.yml")
    refute workflow.key?("concurrency"), "a workflow-level group would hold the whole run while the approval waits"
    %w[promote-production promote-ungated].each do |job|
      assert_equal({ "group" => "play-promote", "cancel-in-progress" => false },
                   workflow.dig("jobs", job, "concurrency"), job)
    end
    assert_equal({ "contents" => "read" }, workflow["permissions"])
  end

  # The routine release paths are not gated (their approval is the owner's, or none): only play-promote.yml's gated
  # job and release.yml's existing production job may name an environment.
  def test_no_routine_release_workflow_gains_an_environment
    %w[release-promote.yml release-train.yml release-forward.yml ship-release.yml release-rc.yml].each do |name|
      refute_match(/^\s*environment:/, File.read(File.join(REPO, ".github/workflows", name)), "#{name} must stay automatic")
    end
  end
end

# A retired version is refused before a ref moves (#1610), and is not published as the GitHub Release (#1607).
# The scripts run as the runner runs them, over a fake `ruby` that stands in for `release_promote.rb retired`.
class RetiredReleaseTest < Minitest::Test
  WORKFLOWS = File.join(REPO, ".github/workflows")
  REFUSE = File.join(REPO, "scripts/release/refuse-retired.sh")

  def workflow(name)
    YAML.load_file(File.join(WORKFLOWS, name))
  end

  def job(file, name)
    workflow(file).dig("jobs", name)
  end

  def index_of(steps, name)
    steps.index { |s| s["name"] == name } || flunk("no step named #{name.inspect}")
  end

  def with_fake_ruby(answer: "false", status: 0)
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      File.write(File.join(bin, "ruby"), <<~SH)
        #!/bin/sh
        echo "$@" >> "#{dir}/asked"
        printf '%s' "#{answer}"
        exit #{status}
      SH
      File.chmod(0o755, File.join(bin, "ruby"))
      yield dir, { "PATH" => "#{bin}:#{ENV['PATH']}", "GITHUB_STEP_SUMMARY" => File.join(dir, "summary") }
    end
  end

  def refuse(*args, **fake)
    with_fake_ruby(**fake) do |dir, env|
      out, err, status = Open3.capture3(env, REFUSE, *args)
      asked = File.exist?("#{dir}/asked") ? File.read("#{dir}/asked").strip : nil
      summary = File.exist?("#{dir}/summary") ? File.read("#{dir}/summary") : ""
      return [status.exitstatus, out + err, asked, summary]
    end
  end

  def test_the_guard_passes_only_a_version_that_is_not_retired
    code, _out, asked, summary = refuse("1.8.0", "Nothing moved.")
    assert_equal 0, code
    assert_match(%r{fastlane/release_promote\.rb retired 1\.8\.0\z}, asked)
    assert_equal "", summary
  end

  def test_the_guard_refuses_a_retired_version_and_says_what_stands
    code, out, _asked, summary = refuse("1.8.0", "Nothing moved.", answer: "true")
    assert_equal 1, code
    assert_match(/^::error::1\.8\.0 was retired: .* Nothing moved\.$/, out)
    assert_includes summary, "Nothing moved."
  end

  def test_the_guard_fails_closed_on_a_failed_read_or_an_unexpected_answer
    [{ answer: "", status: 1 }, { answer: "false", status: 1 }, { answer: "" }, { answer: "maybe" }].each do |fake|
      code, out, = refuse("1.8.0", "Nothing moved.", **fake)
      assert_equal 1, code, fake.inspect
      assert_match(/could not be read.*Nothing moved\./, out)
    end
  end

  def test_the_guard_rejects_a_bad_version_before_asking
    [["release/1.8.0", "x"], ["1.8", "x"], ["1.8.0"], []].each do |args|
      code, _out, asked, = refuse(*args)
      assert_equal 2, code, args.inspect
      assert_nil asked
    end
  end

  # ---- release.yml: before the tag and the branch deletion (#1610) ---------------------------------------------------

  TAG_GUARD = "Refuse to tag a retired version".freeze

  def test_release_yml_refuses_a_retired_version_before_any_ref_changes
    steps = job("release.yml", "tag").fetch("steps")
    guard = steps[index_of(steps, TAG_GUARD)]
    assert index_of(steps, TAG_GUARD) < index_of(steps, "Tag the release")
    before = steps.take(index_of(steps, TAG_GUARD)).map { |s| s["run"].to_s }
    refute(before.any? { |run| run.include?("git push") || run.include?("git tag") }, "no ref moves before the check")
    assert_nil guard["if"], "both paths, manual and Sunday, are checked"
    assert_nil guard["continue-on-error"]
    # The App's token reads the issue: the job has no issues scope, and gains none.
    assert_equal "${{ steps.app.outputs.token || github.token }}", guard.dig("env", "GH_TOKEN")
    assert_equal({ "contents" => "write" }, job("release.yml", "tag")["permissions"])
  end

  def test_the_tag_refusal_reports_the_merge_that_stands
    script = job("release.yml", "tag").fetch("steps").find { |s| s["name"] == TAG_GUARD }["run"]
    { "true" => false, "" => false, "false" => true }.each do |answer, passes|
      with_fake_ruby(answer: answer) do |dir, env|
        out, _err, status = Open3.capture3(env.merge("HEAD_REF" => "release/1.8.0"), "bash", "-e", "-c", script, chdir: REPO)
        assert_equal passes, status.success?, "answer #{answer.inspect}"
        assert_match(/ retired 1\.8\.0$/, File.read("#{dir}/asked"))
        next if passes

        assert_match(/merge into main stands.*no tag.*release\/1\.8\.0 was not deleted/, out)
      end
    end
  end

  # ---- release.yml: the GitHub Release follows the promotion (#1607) -------------------------------------------------

  # The job's `if`, evaluated for one set of needs. Every operator in it means the same in Ruby once the names are bound.
  def publishes?(tag: "success", desktop: "success", promote: "success", auto: false, cancelled: false)
    expr = job("release.yml", "github-release")["if"].strip[/\A\$\{\{(.*)\}\}\z/m, 1] || flunk("the condition is one expression")
    code = expr.gsub("needs.tag.result", tag.inspect).gsub("needs.desktop-release.result", desktop.inspect)
               .gsub("needs.promote.result", promote.inspect).gsub("cancelled()", cancelled.to_s)
               .gsub("contains(github.event.pull_request.labels.*.name, 'auto-release')", auto.to_s)
    refute_match(/needs\.|github\./, code, "every name is bound")
    eval(code) # rubocop:disable Security/Eval
  end

  def test_the_release_is_published_only_after_a_manual_promotion_passed
    assert publishes?
    %w[failure cancelled].each { |r| refute publishes?(promote: r), "promote #{r} (a retired version fails there)" }
    refute publishes?(promote: "skipped"), "a skipped promotion is expected on the Sunday path only"
  end

  def test_the_sunday_path_still_publishes_although_its_promote_job_is_skipped
    assert publishes?(promote: "skipped", auto: true)
    refute publishes?(promote: "failure", auto: true)
  end

  def test_no_release_without_the_tag_or_every_installer_or_after_a_cancel
    [{ auto: false, promote: "success" }, { auto: true, promote: "skipped" }].each do |path|
      %w[failure cancelled skipped].each do |r|
        refute publishes?(tag: r, **path)
        refute publishes?(desktop: r, **path)
      end
      refute publishes?(cancelled: true, **path)
    end
  end

  # The owner decided (2026-12-23) that this job may read the release issues, and nothing more: the Sunday path has no
  # promote job to ask, so the publish step asks the marker itself (#1607).
  def test_the_release_job_waits_for_the_promotion_and_gains_only_issue_read
    release = job("release.yml", "github-release")
    assert_equal %w[desktop-release promote tag], release["needs"].sort
    assert_equal({ "contents" => "write", "actions" => "read", "issues" => "read" }, release["permissions"])
    assert_equal({ "contents" => "read", "issues" => "write" }, job("release.yml", "promote")["permissions"])
  end

  # `promote` also succeeds when it published nothing (no Play secret, SUPPLY_VALIDATE_ONLY), so its result proves no promotion.
  PROMOTE_STEPS = ["Promote the beta RC to production (20%)", "Promote the hotfix candidate straight to production"].freeze

  def promote_output(name, env)
    step = job("release.yml", "promote").fetch("steps").find { |s| s["name"] == name }
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      { "bundle" => "exit ${FAKE_LANE:-0}", "ruby" => "exit 0", "gh" => "touch artifacts/app.aab" }.each do |tool, body|
        File.write(File.join(bin, tool), "#!/bin/sh\n#{body}\n")
        File.chmod(0o755, File.join(bin, tool))
      end
      output = File.join(dir, "output")
      File.write(output, "")
      base = { "PATH" => "#{bin}:#{ENV['PATH']}", "GITHUB_OUTPUT" => output, "PLAY_SERVICE_ACCOUNT_JSON" => "{}",
               "RC_TAG" => "v1.8.0-rc2", "VERSION" => "1.8.0", "VERSION_CODE" => "1080002", "SUPPLY_VALIDATE_ONLY" => nil }
      _out, _err, status = Open3.capture3(base.merge(env), "bash", "-e", "-c", step["run"], chdir: dir)
      [status.success?, File.read(output)]
    end
  end

  def test_promoted_is_reported_only_when_play_published
    PROMOTE_STEPS.each do |name|
      assert_equal [true, "promoted=true\n"], promote_output(name, {}), name
      assert_equal [true, ""], promote_output(name, "PLAY_SERVICE_ACCOUNT_JSON" => ""), "#{name}: no Play secret"
      assert_equal [true, ""], promote_output(name, "SUPPLY_VALIDATE_ONLY" => "true"), "#{name}: validate only"
      assert_equal [false, ""], promote_output(name, "FAKE_LANE" => "1"), "#{name}: the lane failed"
    end
  end

  def test_both_promote_steps_feed_the_jobs_promoted_output
    promote = job("release.yml", "promote")
    ids = PROMOTE_STEPS.map { |name| promote["steps"].find { |s| s["name"] == name }.fetch("id") }
    assert_equal "${{ #{ids.map { |id| "steps.#{id}.outputs.promoted" }.join(' || ')} }}", promote.dig("outputs", "promoted")
  end

  def release_notes(promoted)
    step = job("release.yml", "github-release").fetch("steps").find { |s| s["name"] == "Create the GitHub Release" }
    assert_equal "${{ needs.promote.outputs.promoted }}", step.dig("env", "PROMOTED")
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      { "gh" => "exit 0", "git" => "exit 0" }.each do |tool, body|
        File.write(File.join(bin, tool), "#!/bin/sh\n#{body}\n")
        File.chmod(0o755, File.join(bin, tool))
      end
      env = { "PATH" => "#{bin}:#{ENV['PATH']}", "TAG" => "v1.8.0", "RC_TAG" => "v1.8.0-rc2", "VERSION" => "1.8.0",
              "PROMOTED" => promoted, "GITHUB_REPOSITORY" => "o/r" }
      _out, err, status = Open3.capture3(env, "bash", "-e", "-c", step["run"], chdir: dir)
      assert status.success?, err
      File.read(File.join(dir, "notes.md"))
    end
  end

  def test_the_notes_claim_a_promotion_only_when_there_was_one
    assert_match(/is v1\.8\.0-rc2, the exact bundle promoted to production/, release_notes("true"))
    neutral = release_notes("")
    refute_match(/promoted/, neutral)
    assert_match(/is v1\.8\.0-rc2, the exact bundle built for this release/, neutral)
  end

  # The Sunday path skips promote, so nothing else asks the marker before the Release is published (#1607). The check runs
  # from the merge commit's copy, not the tag's: the tag is a release-branch commit whose release_promote.rb may predate
  # `retired`, and an unreadable answer refuses.
  RELEASE_GUARD = "Refuse to publish a retired version (#1607)".freeze

  def test_the_release_refuses_a_retired_version_before_it_creates_the_release
    steps = job("release.yml", "github-release").fetch("steps")
    checkout = steps.index { |s| s["uses"].to_s.start_with?("actions/checkout") && s.dig("with", "path") == "trusted" }
    refute_nil checkout, "a second checkout holds the merge commit's scripts"
    assert_equal "${{ github.event.pull_request.merge_commit_sha }}", steps[checkout].dig("with", "ref")
    guard = steps.index { |s| s["name"] == RELEASE_GUARD }
    refute_nil guard, "the publish step asks the marker itself"
    assert_operator guard, :>, checkout
    assert_operator guard, :<, steps.index { |s| s["name"] == "Create the GitHub Release" }, "before the release is created"
    assert_equal "${{ github.token }}", steps[guard].dig("env", "GH_TOKEN")
    assert_match(%r{\Atrusted/scripts/release/refuse-retired\.sh "\$VERSION" }, steps[guard]["run"].strip)
  end

  def test_the_release_refusal_stops_the_publish_step_and_passes_only_on_false
    run = job("release.yml", "github-release").fetch("steps").find { |s| s["name"] == RELEASE_GUARD }.fetch("run")
    { "true" => false, "" => false, "garbage" => false, "false" => true }.each do |answer, passes|
      with_fake_ruby(answer: answer) do |dir, env|
        FileUtils.mkdir_p("#{dir}/trusted/scripts/release")
        FileUtils.cp(REFUSE, "#{dir}/trusted/scripts/release/refuse-retired.sh")
        out, _err, status = Open3.capture3(env.merge("VERSION" => "1.8.0", "GH_REPO" => "o/r"), "bash", "-e", "-c", run, chdir: dir)
        assert_equal passes, status.success?, "answer #{answer.inspect}: #{out}"
        assert_match(/ retired 1\.8\.0$/, File.read("#{dir}/asked"))
      end
    end
  end

  # ---- ship-release.yml: before the PR, the union push and the merge (#1610) -----------------------------------------

  SHIP_GUARDS = {
    "Refuse to ship a retired version" => ["Open the PR into main", "${{ steps.app.outputs.token }}"],
    "Refuse to push the union of a retired version" => ["Push the verified union to main (CHANGELOG.md only)", "${{ steps.app-union.outputs.token }}"],
    "Refuse to merge a retired version" => ["Merge", "${{ steps.app-merge.outputs.token }}"]
  }.freeze

  def test_ship_asks_before_the_pr_and_again_right_before_each_write_to_main
    steps = job("ship-release.yml", "ship").fetch("steps")
    SHIP_GUARDS.each do |name, (write, token)|
      guard = steps[index_of(steps, name)]
      assert index_of(steps, name) < index_of(steps, write), "#{name} comes before #{write}"
      assert_equal token, guard.dig("env", "GH_TOKEN"), "a token the job already mints, not a new scope"
      assert_nil guard["continue-on-error"]
    end
    # The two after the wait sit directly before their write.
    ["Refuse to push the union of a retired version", "Refuse to merge a retired version"].each do |name|
      assert_equal SHIP_GUARDS.fetch(name).first, steps[index_of(steps, name) + 1]["name"]
    end
    union = steps[index_of(steps, "Refuse to push the union of a retired version")]
    assert_equal steps[index_of(steps, "Push the verified union to main (CHANGELOG.md only)")]["if"], union["if"]
    merge = steps[index_of(steps, "Refuse to merge a retired version")]["if"]
    assert_equal "#{steps[index_of(steps, 'Merge')]['if']} && inputs.action != 'back-merge'", merge
    assert_equal({ "contents" => "read", "pull-requests" => "read", "checks" => "read", "statuses" => "read" },
                 workflow("ship-release.yml")["permissions"])
  end

  # The checkout is the release branch, whose release_promote.rb may be older than `retired`: the guard must run this
  # run's own copy, taken from the commit the workflow was dispatched at.
  def test_ship_runs_its_own_commits_guard_not_the_release_branchs
    steps = job("ship-release.yml", "ship").fetch("steps")
    Dir.mktmpdir do |dir|
      repo = File.join(dir, "repo")
      git = lambda do |*args|
        out, err, status = Open3.capture3("git", "-C", repo, "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", *args)
        assert status.success?, err
        out.strip
      end
      FileUtils.mkdir_p([File.join(repo, "fastlane"), File.join(repo, "scripts/release")])
      git.call("init", "-q")
      File.write(File.join(repo, "fastlane/release_promote.rb"), "warn 'usage'; exit 2 # too old for retired\n")
      FileUtils.touch(File.join(repo, "scripts/release/old.sh"))
      git.call("add", "-A")
      git.call("commit", "-q", "-m", "release branch")
      branch = git.call("rev-parse", "HEAD")
      File.write(File.join(repo, "fastlane/release_promote.rb"), "puts ENV.fetch('FAKE_RETIRED')\n")
      FileUtils.cp(REFUSE, File.join(repo, "scripts/release/"))
      git.call("add", "-A")
      git.call("commit", "-q", "-m", "develop")
      develop = git.call("rev-parse", "HEAD")
      git.call("checkout", "-q", branch)

      { "false" => true, "true" => false }.each do |answer, passes|
        temp = File.join(dir, "temp-#{answer}")
        Dir.mkdir(temp)
        env = { "GITHUB_SHA" => develop, "RUNNER_TEMP" => temp, "VERSION" => "1.8.0", "BRANCH" => "release/1.8.0", "N" => "7",
                "FAKE_RETIRED" => answer }
        SHIP_GUARDS.each_key do |name|
          out, err, status = Open3.capture3(env, "bash", "-e", "-c", steps[index_of(steps, name)]["run"], chdir: repo)
          assert_equal passes, status.success?, "#{name}, retired #{answer}: #{out}#{err}"
          assert_match(/retired: .*(Nothing|nothing) was merged/, out) unless passes
        end
      end
    end
  end
end
