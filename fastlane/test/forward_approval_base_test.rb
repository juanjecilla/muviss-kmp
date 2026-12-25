# The forward bot's approval names the base it was judged against (#1621), in the format the central judge reads
# (fastlane/release_approval.rb BASE_MARKER). Without it the approval sweep reads the forward's approval as stale and
# dismisses it before the judge runs. The approve step is run as the runner runs it, with a fake gh on PATH that
# records the review it would post, so the test covers the script text and not a copy of it.
#   ruby fastlane/test/forward_approval_base_test.rb
require "minitest/autorun"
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
