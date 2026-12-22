# The forward bot's triggers (ADR 0030): a fix merged into main is forwarded to
# every open release line and develop, and a release or hotfix merged into main
# is skipped, because its own merge already forwarded its fix. The workflow is
# YAML and its skip decision is a shell step, so these tests read the workflow as
# data and run that step's own script, the way hotfix_path_test.rb does.
#
# The nightly sync (#1570, #1577) is skipped only when its head is the nightly's own merge. The step asks the
# GitHub API for the commit's parents and for two compares; here `gh` is a fake that answers those calls from a
# real git repository, so the parent rule is tested against git's own ancestry, and the parity test builds the
# merge with ReleaseMerge itself.
#   ruby fastlane/test/forward_trigger_test.rb
require "minitest/autorun"
require "fileutils"
require "open3"
require "tmpdir"
require "yaml"
require_relative "../release_merge"

REPO = File.expand_path("../..", __dir__)

class ForwardTriggerTest < Minitest::Test
  STEP = "Is this the App's own forward PR"

  # What the workflow step runs for `gh api`: commits/<sha> prints the parent shas (as its --jq does), and
  # compare/<a>...<b> prints GitHub's status for a...b, where "ahead" means a is an ancestor of b.
  FAKE_GH = <<~SH
    #!/bin/bash
    path="$2"
    case "$path" in
      repos/*/commits/*)
        sha="${path##*/}"
        git -C "$FAKE_REPO" rev-list --parents -n 1 "$sha" 2>/dev/null | cut -d' ' -f2- | tr ' ' '\\n' | grep -v '^$'
        ;;
      repos/*/compare/*...*)
        spec="${path#*/compare/}"
        a="$(git -C "$FAKE_REPO" rev-parse --verify -q "${spec%%...*}^{commit}")" || exit 1
        b="$(git -C "$FAKE_REPO" rev-parse --verify -q "${spec#*...}^{commit}")" || exit 1
        if [ "$a" = "$b" ]; then echo identical
        elif git -C "$FAKE_REPO" merge-base --is-ancestor "$a" "$b"; then echo ahead
        elif git -C "$FAKE_REPO" merge-base --is-ancestor "$b" "$a"; then echo behind
        else echo diverged
        fi
        ;;
      *) exit 1 ;;
    esac
  SH

  def setup
    @tmp = Dir.mktmpdir
    @repo_dir = File.join(@tmp, "repo")
    FileUtils.mkdir_p(@repo_dir)
    @bin = File.join(@tmp, "bin")
    FileUtils.mkdir_p(@bin)
    File.write(File.join(@bin, "gh"), FAKE_GH)
    File.chmod(0o755, File.join(@bin, "gh"))
  end

  def teardown
    FileUtils.remove_entry(@tmp) if @tmp && File.directory?(@tmp)
  end

  def workflow
    @workflow ||= YAML.load_file(File.join(REPO, ".github/workflows/release-forward.yml"))
  end

  def step
    workflow.dig("jobs", "forward", "steps").find { |s| s["name"] == STEP }
  end

  def git(*args)
    out, err, status = Open3.capture3("git", *args, chdir: @repo_dir)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.strip
  end

  def write_and_commit(file, text, message)
    File.write(File.join(@repo_dir, file), text)
    git("add", "-A")
    git("commit", "-q", "-m", message)
    git("rev-parse", "HEAD")
  end

  # main, the release line, and the nightly's sync merge of main into it; plus the fixtures the cases need.
  def fixture
    @fixture ||= begin
      git("init", "-q", "-b", "main")
      git("config", "user.email", "t@example.com")
      git("config", "user.name", "test")
      git("config", "commit.gpgsign", "false")
      main0 = write_and_commit("m.txt", "m0\n", "main 0")
      git("checkout", "-q", "-b", "release", main0)
      release0 = write_and_commit("r.txt", "r0\n", "release 0")
      git("checkout", "-q", "main")
      main1 = write_and_commit("m.txt", "m1\n", "main 1")
      git("checkout", "-q", "release")
      # The sync is the same merge the nightly builds: release head first, main second.
      sync = ReleaseMerge::Repo.new(dir: @repo_dir).sync_merge(release0, main1, message: "sync")[:commit]
      git("checkout", "-q", "-b", "release-next", release0)
      release1 = write_and_commit("r.txt", "r1\n", "release 1")
      git("checkout", "-q", "-b", "fix-on-sync", sync)
      person_fix = write_and_commit("p.txt", "a person's fix\n", "a fix on the sync branch")
      git("checkout", "-q", "-b", "hand", release0)
      hand = write_and_commit("h.txt", "a hand change\n", "hand change under the release")
      git("merge", "-q", "--no-ff", "-m", "hand merge", main1)
      hand_merge = git("rev-parse", "HEAD")
      git("checkout", "-q", "-b", "side", release0)
      side = write_and_commit("s.txt", "side\n", "a side line")
      git("checkout", "-q", "release")
      git("merge", "-q", "--no-ff", "-m", "merge a side line", side)
      side_merge = git("rev-parse", "HEAD")
      {
        main0: main0, release0: release0, main1: main1, sync: sync, release1: release1,
        person_fix: person_fix, hand: hand, hand_merge: hand_merge, side_merge: side_merge
      }
    end
  end

  # The skip decision for a merged PR, run as the workflow runs it. The App's login is fixed here: a forward is
  # only one the App itself opened.
  def decide(base:, head:, author: "someone", head_repo: "muviss/repo", head_sha: "", base_sha: "")
    Dir.mktmpdir do |dir|
      out = File.join(dir, "output")
      summary = File.join(dir, "summary")
      File.write(out, "")
      env = {
        "PATH" => "#{@bin}:#{ENV['PATH']}", "FAKE_REPO" => @repo_dir,
        "GITHUB_OUTPUT" => out, "GITHUB_STEP_SUMMARY" => summary,
        "SLUG" => "release-app", "AUTHOR" => author, "HEAD_REF" => head,
        "HEAD_REPO" => head_repo, "BASE_REF" => base, "REPO" => "muviss/repo",
        "HEAD_SHA" => head_sha, "BASE_SHA" => base_sha, "GH_TOKEN" => "unused"
      }
      stdout, stderr, status = Open3.capture3(env, "bash", "-e", "-c", step["run"], chdir: dir)
      assert status.success?, "the skip step failed: #{stderr}#{stdout}"
      File.read(out).scan(/^skip=(\w+)$/).flatten.last
    end
  end

  def sync_pr(head_sha:, base_sha:)
    decide(base: "release/1.9.0", head: "sync/main-into-release-1.9.0", author: "release-app[bot]",
           head_sha: head_sha, base_sha: base_sha)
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

  # Parity (#1577): the merge ReleaseMerge builds is the one this step skips. Its parents are [release, main].
  def test_the_nightly_merge_the_ruby_side_builds_is_skipped
    f = fixture
    assert_equal [f[:release0], f[:main1]], git("rev-list", "--parents", "-n", "1", f[:sync]).split[1..]
    assert_equal "true", sync_pr(head_sha: f[:sync], base_sha: f[:release0])
  end

  def test_the_nightly_merge_is_still_skipped_after_the_release_moves_on
    f = fixture
    assert_equal "true", sync_pr(head_sha: f[:sync], base_sha: f[:release1])
  end

  def test_a_fix_committed_on_top_of_the_sync_is_forwarded
    f = fixture
    assert_equal "false", sync_pr(head_sha: f[:person_fix], base_sha: f[:release0])
  end

  def test_a_merge_built_on_a_hand_change_under_the_release_is_forwarded
    f = fixture
    assert_equal "false", sync_pr(head_sha: f[:hand_merge], base_sha: f[:release0])
  end

  def test_a_merge_with_a_second_parent_not_on_main_is_forwarded
    f = fixture
    assert_equal "false", sync_pr(head_sha: f[:side_merge], base_sha: f[:release0])
  end

  def test_an_unknown_head_commit_is_forwarded_not_skipped
    fixture
    assert_equal "false", sync_pr(head_sha: "0" * 40, base_sha: fixture[:release0])
  end

  def test_a_sync_branch_by_the_app_with_no_sha_is_forwarded
    assert_equal "false", decide(base: "release/1.9.0", head: "sync/main-into-release-1.9.0",
                                 author: "release-app[bot]")
  end

  def test_a_person_branch_named_like_a_sync_is_a_fix_and_forwarded
    assert_equal "false", decide(base: "release/1.9.0", head: "sync/main-into-release-1.9.0", author: "someone")
  end
end
