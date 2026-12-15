# The forward bot's triggers (ADR 0030): a fix merged into main is forwarded to
# every open release line and develop, and a release or hotfix merged into main
# is skipped, because its own merge already forwarded its fix. The workflow is
# YAML and its skip decision is a shell step, so these tests read the workflow as
# data and run that step's own script, the way hotfix_path_test.rb does.
#   ruby fastlane/test/forward_trigger_test.rb
require "minitest/autorun"
require "open3"
require "tmpdir"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class ForwardTriggerTest < Minitest::Test
  STEP = "Is this the App's own forward PR"

  def workflow
    @workflow ||= YAML.load_file(File.join(REPO, ".github/workflows/release-forward.yml"))
  end

  def step
    workflow.dig("jobs", "forward", "steps").find { |s| s["name"] == STEP }
  end

  # The skip decision for a merged PR, run as the workflow runs it. The App's
  # login is fixed here: a forward is only one the App itself opened.
  def decide(base:, head:, author: "someone", head_repo: "muviss/repo")
    Dir.mktmpdir do |dir|
      out = File.join(dir, "output")
      summary = File.join(dir, "summary")
      File.write(out, "")
      env = {
        "PATH" => ENV["PATH"], "GITHUB_OUTPUT" => out, "GITHUB_STEP_SUMMARY" => summary,
        "SLUG" => "release-app", "AUTHOR" => author, "HEAD_REF" => head,
        "HEAD_REPO" => head_repo, "BASE_REF" => base, "REPO" => "muviss/repo"
      }
      stdout, stderr, status = Open3.capture3(env, "bash", "-e", "-c", step["run"], chdir: dir)
      assert status.success?, "the skip step failed: #{stderr}#{stdout}"
      File.read(out).scan(/^skip=(\w+)$/).flatten.last
    end
  end

  def test_the_forward_runs_on_merges_into_main_as_well_as_release_and_hotfix
    branches = workflow.dig(true, "pull_request_target", "branches") || workflow.dig("on", "pull_request_target", "branches")
    assert_equal ["release/**", "hotfix/**", "main"], branches
  end

  def test_the_forward_still_takes_the_base_branch_as_its_source
    run = workflow.dig("jobs", "forward", "steps").find { |s| s["name"] == "Forward the fix to the newer lines and develop" }
    assert_includes run.dig("env", "SOURCE"), "github.event.pull_request.base.ref"
    assert_includes run["run"], 'forward-fix.sh all "$PR" "$SOURCE" "$MERGE_SHA"'
  end

  def test_a_production_fix_merged_into_main_is_forwarded
    assert_equal "false", decide(base: "main", head: "fix/nextpick-crash")
    assert_equal "false", decide(base: "main", head: "chore/docs")
  end

  def test_a_hotfix_merged_into_main_is_skipped_its_own_merge_forwarded
    assert_equal "true", decide(base: "main", head: "hotfix/1.7.1")
  end

  def test_a_release_merged_into_main_is_skipped
    assert_equal "true", decide(base: "main", head: "release/1.8.0")
  end

  def test_a_hotfix_merged_into_its_line_is_still_forwarded
    assert_equal "false", decide(base: "hotfix/1.7.1", head: "fix/x")
  end

  def test_a_forward_pr_from_the_app_is_still_skipped
    assert_equal "true", decide(base: "release/1.9.0", head: "forward/pr-7-to-release-1.9.0",
                                author: "release-app[bot]")
  end

  def test_a_fork_branch_named_like_a_forward_is_forwarded_not_skipped
    assert_equal "false", decide(base: "release/1.9.0", head: "forward/pr-7-to-release-1.9.0",
                                 author: "someone", head_repo: "someone/fork")
  end
  def test_a_sync_of_main_into_a_release_by_the_app_is_skipped
    assert_equal "true", decide(base: "release/1.9.0", head: "sync/main-into-release-1.9.0",
                                author: "release-app[bot]")
  end

  def test_a_person_branch_named_like_a_sync_is_a_fix_and_forwarded
    assert_equal "false", decide(base: "release/1.9.0", head: "sync/main-into-release-1.9.0", author: "someone")
  end
end
