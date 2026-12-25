# The forward bot's triggers (ADR 0030): a fix merged into main is forwarded to
# every open release line and develop, and a release or hotfix merged into main
# is skipped, because its own merge already forwarded its fix. The workflow is
# YAML and its skip decisions are shell steps, so these tests read the workflow as
# data and run those steps' own scripts, the way hotfix_path_test.rb does.
#
# A sync-branch PR is skipped only when the nightly's Ruby judge says it is the
# nightly's own merge (ReleaseMergeability.own_sync?, #1570, #1577). That step runs
# after the checkout, inside a real repository here, so the judge reads git's own
# ancestry and the tree is recomputed by ReleaseMerge#verify_sync.
#   ruby fastlane/test/forward_trigger_test.rb
require "minitest/autorun"
require "fileutils"
require "open3"
require "tmpdir"
require "yaml"
require_relative "../release_merge"

REPO = File.expand_path("../..", __dir__)

class ForwardTriggerTest < Minitest::Test
  OWN_STEP = "Is this the App's own forward PR"
  NIGHTLY_STEP = "Is the sync head the nightly's own merge"

  def setup
    @tmp = Dir.mktmpdir
    @repo_dir = File.join(@tmp, "repo")
    FileUtils.mkdir_p(@repo_dir)
  end

  def teardown
    FileUtils.remove_entry(@tmp) if @tmp && File.directory?(@tmp)
  end

  def workflow
    @workflow ||= YAML.load_file(File.join(REPO, ".github/workflows/release-forward.yml"))
  end

  def run_of(name)
    workflow.dig("jobs", "forward", "steps").find { |s| s["name"] == name }.fetch("run")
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

  # main, the release line, and the nightly's sync merge of main into it; plus the fixtures the cases need. The
  # nightly judge runs from the repository's own fastlane/ (the base checkout on the runner), so the same files are
  # copied in first.
  def fixture
    @fixture ||= begin
      git("init", "-q", "-b", "main")
      git("config", "user.email", "t@example.com")
      git("config", "user.name", "test")
      git("config", "commit.gpgsign", "false")
      FileUtils.mkdir_p(File.join(@repo_dir, "fastlane"))
      Dir[File.join(REPO, "fastlane", "*.rb")].each { |f| FileUtils.cp(f, File.join(@repo_dir, "fastlane")) }
      main0 = write_and_commit("m.txt", "m0\n", "main 0")
      git("checkout", "-q", "-b", "release", main0)
      release0 = write_and_commit("r.txt", "r0\n", "release 0")
      git("checkout", "-q", "main")
      main1 = write_and_commit("m.txt", "m1\n", "main 1")
      git("update-ref", "refs/remotes/origin/main", main1)
      git("checkout", "-q", "release")
      sync = ReleaseMerge::Repo.new(dir: @repo_dir).sync_merge(release0, main1, message: "sync")[:commit]
      git("checkout", "-q", "-b", "release-next", release0)
      release1 = write_and_commit("r.txt", "r1\n", "release 1")
      git("checkout", "-q", "-b", "fix-on-sync", sync)
      person_fix = write_and_commit("p.txt", "a person's fix\n", "a fix on the sync branch")
      git("checkout", "-q", "--detach", sync)
      # --amend keeps both parents of the sync merge, so only the tree differs.
      File.write(File.join(@repo_dir, "amended.txt"), "a fix squeezed into the sync merge\n")
      git("add", "-A")
      git("commit", "-q", "--amend", "--no-edit")
      amended = git("rev-parse", "HEAD")
      git("checkout", "-q", "-b", "hand", release0)
      write_and_commit("h.txt", "a hand change\n", "hand change under the release")
      git("merge", "-q", "--no-ff", "-m", "hand merge", main1)
      hand_merge = git("rev-parse", "HEAD")
      git("checkout", "-q", "-b", "side", release0)
      side = write_and_commit("s.txt", "side\n", "a side line")
      git("checkout", "-q", "release")
      git("merge", "-q", "--no-ff", "-m", "merge a side line", side)
      side_merge = git("rev-parse", "HEAD")
      {
        main0: main0, release0: release0, main1: main1, sync: sync, release1: release1,
        person_fix: person_fix, amended: amended, hand_merge: hand_merge, side_merge: side_merge
      }
    end
  end

  # Runs one workflow step's script with the given environment, in dir; returns the outputs it wrote.
  # The step's literal env (its `${{ }}` values are the caller's) is applied too, so an identity the workflow gives a
  # step is the one the test has.
  def run_step(name, env, dir)
    out = File.join(dir, "github-output")
    summary = File.join(dir, "github-summary")
    File.write(out, "")
    literal = (workflow.dig("jobs", "forward", "steps").find { |s| s["name"] == name }["env"] || {})
                 .reject { |_k, v| v.to_s.include?("${{") }
    env = { "PATH" => ENV["PATH"], "GITHUB_OUTPUT" => out, "GITHUB_STEP_SUMMARY" => summary }.merge(literal).merge(env)
    stdout, stderr, status = Open3.capture3(env, "bash", "-e", "-c", run_of(name), chdir: dir)
    assert status.success?, "#{name} failed: #{stderr}#{stdout}"
    File.read(out).scan(/^(\w+)=(\w+)$/).to_h
  end

  # The forward decision for a merged PR, run as the workflow runs it: the own-PR step, then, for a sync candidate
  # after the checkout, the nightly judge in the repository. The App's login is fixed: a forward is only one the App
  # itself opened.
  def decide(base:, head:, author: "someone", head_repo: "muviss/repo", head_sha: "", base_sha: "")
    Dir.mktmpdir do |dir|
      own = run_step(OWN_STEP, {
        "SLUG" => "release-app", "AUTHOR" => author, "HEAD_REF" => head, "HEAD_REPO" => head_repo,
        "BASE_REF" => base, "REPO" => "muviss/repo"
      }, dir)
      return own["skip"] unless own["sync"] == "true"

      fixture
      # No identity in the repository or the global config: the judge must bring its own (review on #1577).
      git("config", "--unset", "user.name")
      git("config", "--unset", "user.email")
      nightly = run_step(NIGHTLY_STEP, {
        "HOME" => @tmp, "GIT_CONFIG_GLOBAL" => File::NULL, "GIT_CONFIG_NOSYSTEM" => "1",
        # Refuse git's identity guess from the account and host, as a fresh runner does.
        "GIT_CONFIG_COUNT" => "1", "GIT_CONFIG_KEY_0" => "user.useConfigOnly", "GIT_CONFIG_VALUE_0" => "true",
        "HEAD_SHA" => head_sha, "BASE_SHA" => base_sha, "HEAD_REF" => head, "SLUG" => "release-app"
      }, @repo_dir)
      nightly["skip"]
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

  def test_the_commit_and_forward_steps_wait_for_the_nightly_judge
    steps = workflow.dig("jobs", "forward", "steps")
    ["Commit as the release App", "Forward the fix to the newer lines and develop"].each do |name|
      step = steps.find { |s| s["name"] == name }
      assert step, "#{name} is missing from release-forward.yml"
      assert_includes step["if"], "steps.nightly.outputs.skip != 'true'", name
    end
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

  # #1559: the main trigger is the only one that sees a fork's release or hotfix merged into main (the guard reads the
  # head's name only), so it must forward, not skip, what the same-repository skip above does not cover.
  def test_a_fork_release_merged_into_main_is_forwarded_not_skipped
    assert_equal "false", decide(base: "main", head: "release/1.8.0", head_repo: "someone/fork")
    assert_equal "false", decide(base: "main", head: "hotfix/1.7.1", head_repo: "someone/fork")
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

  # Parity (#1577): the merge ReleaseMerge builds is the one the nightly judge skips.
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

  # Round 3 of #1577: a writer amends the nightly's merge, keeping both parents, with a fix in its tree. The parents
  # match, so only the tree check tells it apart: it is forwarded.
  def test_an_amended_sync_merge_that_keeps_its_parents_is_forwarded
    f = fixture
    assert_equal git("rev-list", "--parents", "-n", "1", f[:sync]).split[1..], git("rev-list", "--parents", "-n", "1", f[:amended]).split[1..]
    refute_equal f[:sync], f[:amended]
    assert_equal "false", sync_pr(head_sha: f[:amended], base_sha: f[:release0])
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
