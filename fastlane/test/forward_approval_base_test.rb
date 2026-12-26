# The forward bot's approval names the base it was judged against (#1621), in the format the central judge reads
# (fastlane/release_approval.rb BASE_MARKER). Without it the approval sweep reads the forward's approval as stale and
# dismisses it before the judge runs. The approve step is run as the runner runs it, with a fake gh on PATH that
# records the review it would post, so the test covers the script text and not a copy of it.
#   ruby fastlane/test/forward_approval_base_test.rb
require "minitest/autorun"
require "fileutils"
require "json"
require "open3"
require "tmpdir"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class ForwardApprovalBaseTest < Minitest::Test
  STEP = "Approve as the approver App"
  BASE_SHA = "b" * 40
  TESTED_SHA = "a" * 40

  # The judge's own pattern, read from its source, so the test fails if either side changes its format alone.
  def judge_pattern
    source = File.read(File.join(REPO, "fastlane/release_approval.rb"))
    literal = source[%r{BASE_MARKER = (/.*?/)\.freeze}, 1]
    assert literal, "release_approval.rb defines BASE_MARKER"
    eval(literal) # rubocop:disable Security/Eval -- a regex literal from the repository's own source
  end

  def steps
    YAML.load_file(File.join(REPO, ".github/workflows/forward-auto.yml")).dig("jobs").values.flat_map { |j| j["steps"] }
  end

  def approve_step
    found = steps.select { |s| s["name"] == STEP }
    assert_equal 1, found.size, "the approve step exists once"
    found.first
  end

  # `red SHA` and `pushed BRANCH SHA` answer the given exit codes; `pushed` needs the branch, the head and the App's slug.
  def fake_judge(red, pushed)
    <<~SH
      #!/bin/sh
      if [ "$2" = pushed ]; then
        [ "$3 $4 $RELEASE_APP_SLUG" = "forward/pr-1-to-develop #{TESTED_SHA} rel" ] || exit 2
        exit #{pushed}
      fi
      echo 'check lint is failure'
      exit #{red}
    SH
  end

  # Runs a step in its own directory with fakes: the verdict of forward-approve.sh, the exit code of `release_approval.rb red`,
  # and a gh that answers the PR reads and logs a merge. Returns [status, output, gh log, GITHUB_OUTPUT].
  def run_step(name, verdict: "merge", red: 0, pushed: 0)
    step = steps.find { |s| s["name"] == name } or flunk "no step #{name}"
    Dir.mktmpdir do |dir|
      FileUtils.mkdir_p([File.join(dir, "bin"), File.join(dir, "scripts/release")])
      pr = JSON.generate("number" => 7, "author" => { "login" => "app/rel" }, "baseRefName" => "develop",
                         "headRefName" => "forward/pr-1-to-develop", "headRefOid" => TESTED_SHA, "isCrossRepository" => false, "isDraft" => false)
      { "bin/gh" => <<~SH, "bin/ruby" => fake_judge(red, pushed),
        #!/bin/sh
        printf '%s\n' "$*" >> "#{dir}/gh.log"
        case "$*" in
          "pr checks"*) echo pass ;;
          "pr merge"*) exit 0 ;;
          *"headRefOid,isDraft"*) echo "#{TESTED_SHA} false" ;;
          "pr list"*|"pr view"*) echo '#{pr}' ;;
          *".base.sha"*) echo "#{BASE_SHA}" ;;
          *) echo "unexpected gh call: $*" >&2; exit 9 ;;
        esac
      SH
        "scripts/release/forward-approve.sh" => "#!/bin/sh\n[ \"$1 $HEAD_SHA $BASE_REF $SAME_REPO $AUTHOR\" = \"decide #{TESTED_SHA} develop true app/rel\" ] || exit 9\necho '#{verdict}'\n" }.each do |path, body|
        File.write(File.join(dir, path), body)
        File.chmod(0o755, File.join(dir, path))
      end
      out = File.join(dir, "output")
      File.write(out, "")
      env = { "PATH" => "#{dir}/bin:#{ENV['PATH']}", "GITHUB_OUTPUT" => out, "GITHUB_STEP_SUMMARY" => File.join(dir, "summary"),
              "RUNNER_TEMP" => dir, "GH_REPO" => "o/r", "BRANCH" => "forward/pr-1-to-develop", "TESTED_SHA" => TESTED_SHA,
              "NUMBER" => "7", "BASE_VERIFIED" => "develop", "RELEASE_APP_SLUG" => step.fetch("env")["RELEASE_APP_SLUG"] && "rel" }
      stdout, stderr, status = Open3.capture3(env, "bash", "-e", "-c", step["run"], chdir: dir)
      [status, stdout + stderr, File.read(File.join(dir, "gh.log")), File.read(out)]
    end
  end

  # #1624: a commit records its own committer, so Decide also asks who pushed the head. An unreadable answer fails the run.
  def test_decide_leaves_a_forward_the_release_app_did_not_push_to_a_person
    status, output, _log, out = run_step("Decide", pushed: 1)
    assert status.success?, output
    refute_includes out, "number="
    status, _output, _log, out = run_step("Decide", pushed: 2)
    refute status.success?
    refute_includes out, "number="
    status, output, _log, out = run_step("Decide")
    assert status.success?, output
    assert_includes out, "number=7"
  end

  # #1971: a head the central cleanup would dismiss for (a red check, required or not) is not approved, and neither is one whose
  # original lost its approval (decide holds it). A check that cannot be read fails the run.
  def test_decide_approves_only_a_head_the_judge_would_not_dismiss
    status, output, _log, out = run_step("Decide")
    assert status.success?, output
    assert_includes out, "number=7"
    [{ red: 1 }, { verdict: "hold: the original #1 has no standing approval" }].each do |bad|
      status, output, _log, out = run_step("Decide", **bad)
      assert status.success?, output
      refute_includes out, "number=", "#{bad} must not be approved"
    end
    status, _output, _log, out = run_step("Decide", red: 2)
    refute status.success?
    refute_includes out, "number="
  end

  # Asked again right before the merge: an approval withdrawn, or a check that turned red, since Decide fails the step, and the
  # job then dismisses its own approval.
  def test_the_merge_asks_both_again
    merge = "Merge with a merge commit, as the release App"
    status, output, log, = run_step(merge)
    assert status.success?, output
    assert_match(/^pr merge 7 --merge --match-head-commit #{TESTED_SHA}$/, log)
    [{ red: 1 }, { red: 2 }, { verdict: "hold: the original #1 has no standing approval" }].each do |bad|
      status, _output, log, = run_step(merge, **bad)
      refute status.success?, "#{bad} must not merge"
      refute_match(/^pr merge/, log)
    end
    names = steps.map { |s| s["name"] }
    assert_operator names.index(merge), :<, names.index("Dismiss the approval when the merge did not happen")
  end

  # Runs the approve step with `existing` (the reviews the fake gh lists) and returns [status, stdout, posted_args].
  def run_approve(existing_reviews: "")
    Dir.mktmpdir do |dir|
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      log = File.join(dir, "gh.log")
      File.write(File.join(bin, "gh"), <<~SH)
        #!/bin/sh
        printf '%s\\n' "$*" >> "#{log}"
        case "$*" in
          *"-X POST"*) echo 4242 ;;
          *"pulls/7/reviews"*) printf '%s' #{existing_reviews.inspect} ;;
          *) echo "unexpected gh call: $*" >&2; exit 9 ;;
        esac
      SH
      File.chmod(0o755, File.join(bin, "gh"))
      out = File.join(dir, "github_output")
      File.write(out, "")
      env = {
        "PATH" => "#{bin}:#{ENV['PATH']}", "GITHUB_OUTPUT" => out, "GH_TOKEN" => "t", "GH_REPO" => "o/r",
        "NUMBER" => "7", "TESTED_SHA" => TESTED_SHA, "APPROVER_LOGIN" => "muviss-approver[bot]", "BASE" => "develop",
        "BASE_SHA" => BASE_SHA
      }
      stdout, stderr, status = Open3.capture3(env, "bash", "-e", "-c", approve_step["run"], chdir: dir)
      [status, stdout + stderr, File.read(log), File.read(out)]
    end
  end

  def posted_body(gh_log)
    line = gh_log.lines.find { |l| l.include?("-X POST") }
    line && line[/-f body=(.*)\z/m, 1]
  end

  def test_the_approval_body_names_the_base_commit_and_branch_in_the_judges_format
    status, output, log, = run_approve
    assert status.success?, output
    body = posted_body(log)
    refute_nil body, "a review was posted"
    marker = body[/<!-- release-approval: base=\S+ ref=\S+ -->/]
    assert_equal "<!-- release-approval: base=#{BASE_SHA} ref=develop -->", marker
    assert_match judge_pattern, marker, "the judge's BASE_MARKER reads this marker"
  end

  # #1626: the cleanup keeps a forward's approval by this marker, so it must be the judge's constant, and apart from BASE_MARKER.
  def test_the_approval_body_carries_the_judges_tree_verified_marker
    status, output, log, = run_approve
    assert status.success?, output
    source = File.read(File.join(REPO, "fastlane/release_approval.rb"))
    marker = source[/TREE_VERIFIED_MARKER = "(.*?)"/, 1]
    assert marker, "release_approval.rb defines TREE_VERIFIED_MARKER"
    assert_includes posted_body(log), "ref=develop --> #{marker}"
  end

  # #1621 review: the base is read before the verdict, so a base that moves afterwards makes the approval stale, not
  # current. The approve step takes it from the decide step's output and reads nothing itself.
  def test_the_base_sha_is_read_before_the_verdict_and_handed_to_the_approval
    decide = steps.find { |s| s["id"] == "decide" }
    script = decide["run"]
    read = script.index('.base.sha')
    verdict = script.index("forward-approve.sh decide")
    refute_nil read, "the decide step reads the PR's base commit"
    assert_operator read, :<, verdict, "the read comes before the verdict"
    assert_includes script, 'echo "base_sha=$base_sha"'
    assert_includes decide["run"], "GITHUB_OUTPUT"
    refute_includes approve_step["run"], ".base.sha", "the approve step reads no base of its own"
    assert_includes approve_step["env"].fetch("BASE_SHA"), "steps.decide.outputs.base_sha"
  end

  # A legacy approval without the marker must not be adopted: the sweep dismisses it, so the rerun would hold nothing.
  # gh's --jq filter is not run by the fake, so the test reads the filter the step passes to gh.
  def test_the_reuse_lookup_requires_the_base_marker
    script = approve_step["run"]
    lookup = script[/existing="\$\(BASE_MARKER.*?\)"/m]
    assert lookup, "the reuse lookup carries the marker in its environment"
    assert_includes lookup, "contains(env.BASE_MARKER)", "an approval without the marker is not adopted"
  end

  def test_the_lookup_and_the_review_body_carry_the_same_marker
    script = approve_step["run"]
    assert_includes script, 'marker="<!-- release-approval: base=$BASE_SHA ref=$BASE --> <!-- release-approval:tree-verified -->"'
    assert_includes script, 'BASE_MARKER="$marker"'
    assert_includes script, '$marker"'
  end
end
