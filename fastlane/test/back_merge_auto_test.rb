# back-merge-auto.yml's own steps (#1590), run as the runner runs them with a fake gh on PATH, so the tests cover the
# workflow's script text and not a copy of it.
#   ruby fastlane/test/back_merge_auto_test.rb
require "minitest/autorun"
require "fileutils"
require "json"
require "open3"
require "tmpdir"
require "yaml"

class BackMergeAutoTest < Minitest::Test
  ROOT = File.expand_path("../..", __dir__)
  TAGGED = "a" * 40
  MOVED = "b" * 40
  DECIDE = "Decide"
  APPROVE = "Approve as the approver App"
  MERGE = "Merge with a merge commit, as the release App"

  def steps
    @steps ||= YAML.load_file(File.join(ROOT, ".github/workflows/back-merge-auto.yml")).dig("jobs", "merge", "steps")
  end

  # Runs a step in its own directory. LIVE overrides the PR as gh prints it; REVIEWS is what the review filter leaves.
  # back-merge.sh is the real one, with the tag's commit given (TAGGED_SHA). Returns [status, output, gh log, outputs].
  def run_step(name, live: {}, head_now: TAGGED, reviews: "")
    step = steps.find { |s| s["name"] == name } or flunk "no step #{name}"
    pr = { "number" => 7, "author" => { "login" => "app/rel" }, "baseRefName" => "develop", "headRefName" => "back-merge/v1.4.0",
           "headRefOid" => TAGGED, "isCrossRepository" => false, "isDraft" => false }.merge(live)
    Dir.mktmpdir do |dir|
      FileUtils.mkdir_p([File.join(dir, "bin"), File.join(dir, "scripts/release")])
      FileUtils.cp(File.join(ROOT, "scripts/release/back-merge.sh"), File.join(dir, "scripts/release"))
      File.write(File.join(dir, "bin/gh"), <<~SH)
        #!/bin/bash
        printf '%s\\n' "$*" >> "#{dir}/gh.log"
        expr=""; prev=""
        for a in "$@"; do [ "$prev" = --jq ] && expr="$a"; prev="$a"; done
        case "$*" in
          "pr checks"*) echo pass ;;
          "pr merge"*) exit 0 ;;
          "pr list"*) printf '%s' '#{JSON.generate([pr])}' | jq -c "$expr" ;;
          "pr view"*) printf '%s' '#{JSON.generate(pr.merge('headRefOid' => head_now))}' | jq -r "${expr:-.}" ;;
          *"-X POST"*) echo 4242 ;;
          *"pulls/7/reviews"*) printf '%s' '#{reviews}' ;;
          *) echo "unexpected gh call: $*" >&2; exit 9 ;;
        esac
      SH
      File.chmod(0o755, File.join(dir, "bin/gh"))
      out = File.join(dir, "output")
      File.write(out, "")
      env = { "PATH" => "#{dir}/bin:#{ENV['PATH']}", "GITHUB_OUTPUT" => out, "GITHUB_STEP_SUMMARY" => File.join(dir, "summary"),
              "RUNNER_TEMP" => dir, "GH_REPO" => "o/r", "BRANCH" => "back-merge/v1.4.0", "EVENT" => "pull_request",
              "TESTED_SHA" => TAGGED, "TAGGED_SHA" => TAGGED, "APP_LOGIN" => "app/rel", "APPROVER_LOGIN" => "approver[bot]", "NUMBER" => "7" }
      stdout, stderr, status = Open3.capture3(env, "bash", "-e", "-c", step["run"], chdir: dir)
      log = File.join(dir, "gh.log")
      [status, stdout + stderr, File.exist?(log) ? File.read(log) : "", File.read(out)]
    end
  end

  def test_an_untouched_back_merge_is_decided_and_merged
    status, output, _log, out = run_step(DECIDE)
    assert status.success?, output
    assert_includes out, "number=7"
    status, output, log, = run_step(MERGE)
    assert status.success?, output
    assert_match(/^pr merge 7 --merge --match-head-commit #{TAGGED}$/, log)
  end

  def test_a_draft_or_a_head_that_moved_while_its_checks_were_read_is_not_approved
    [{ live: { "isDraft" => true } }, { head_now: MOVED }].each do |bad|
      status, output, _log, out = run_step(DECIDE, **bad)
      assert status.success?, output
      refute_includes out, "number=", bad.to_s
    end
  end

  # --match-head-commit does not bind the base: a PR retargeted after Decide would merge into another branch.
  def test_a_back_merge_that_no_longer_qualifies_is_not_merged
    [{ "baseRefName" => "main" }, { "headRefOid" => MOVED }].each do |live|
      status, _output, log, = run_step(MERGE, live: live, head_now: live.fetch("headRefOid", TAGGED))
      refute status.success?, live.to_s
      refute_match(/^pr merge/, log)
    end
  end

  # The dismissal step withdraws steps.approve.outputs.review_id when the merge fails, so a reused approval names itself too.
  def test_a_reused_approval_can_be_withdrawn
    status, output, log, out = run_step(APPROVE, reviews: "901\n902\n")
    assert status.success?, output
    refute_includes log, "-X POST"
    assert_equal "review_id=901\n", out
    _status, _output, log, out = run_step(APPROVE)
    assert_includes log, "-X POST"
    assert_equal "review_id=4242\n", out
  end
end
