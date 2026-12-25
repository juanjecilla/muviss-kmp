require "minitest/autorun"
require "fileutils"
require "open3"
require "stringio"
require "tmpdir"
require_relative "../release_mergeability"
require_relative "../release_stages"

# The issue side of the nightly check, in memory. Blockers are the issues a
# label and milestone make; comments are kept per issue, so a test can count them.
class FakeIssues
  attr_reader :calls, :blockers, :comments_by
  # The bare repository a sync PR's head is read from, as GitHub reports the branch tip as headRefOid.
  attr_accessor :origin

  def initialize(versions: [])
    @release_issues = versions.each_with_index.map do |(version, stage), i|
      state = ReleaseStages.new_state(version, "2026-10-12").merge("stage" => stage)
      { "number" => 500 + i, "title" => ReleaseStages.title(version), "body" => ReleaseStages.render(state), "state" => "OPEN" }
    end
    @blockers = []
    @sync_prs = {}
    @comments_by = Hash.new { |h, k| h[k] = [] }
    @calls = []
    @next = 900
  end

  def sync_pr(version)
    pr = @sync_prs[version]&.dup
    return pr unless pr && @origin

    out, = Open3.capture3("git", "rev-parse", "refs/heads/#{pr['headRefName']}", chdir: @origin)
    pr.merge("headRefOid" => out.strip)
  end

  def open_sync_pr(version, branch, _body)
    @calls << [:open_sync_pr, version, branch]
    @sync_prs[version] = { "number" => 700 + @sync_prs.size, "headRefName" => branch }
  end

  def close_sync_pr(version, number)
    @calls << [:close_sync_pr, version, number]
    @sync_prs.delete(version)
  end

  def release_issues
    @release_issues.map(&:dup)
  end

  def release_issue(version)
    @release_issues.find { |i| i["title"] == ReleaseStages.title(version) }
  end

  def open_blocker(version)
    @blockers.find { |b| b["state"] == "open" && b["title"] == ReleaseMergeability.blocker_title(version) }&.dup
  end

  def create_blocker(version, body)
    @calls << [:create_blocker, version]
    @next += 1
    @blockers << { "number" => @next, "title" => ReleaseMergeability.blocker_title(version), "body" => body, "state" => "open" }
    @next
  end

  def update_blocker_body(number, body)
    @calls << [:update_blocker_body, number]
    @blockers.find { |b| b["number"] == number }["body"] = body
  end

  def clear_blocker(version)
    @calls << [:clear_blocker, version]
    blocker = @blockers.find { |b| b["state"] == "open" && b["title"] == ReleaseMergeability.blocker_title(version) }
    blocker["state"] = "closed"
  end

  def comments(number)
    @comments_by[number].join("\n")
  end

  def comment(number, body)
    @calls << [:comment, number]
    @comments_by[number] << body
  end
end

# A repository whose main is origin/main, as on the runner (the real Repo
# fetches origin first, which a throwaway repository does not have).
class LocalRepo < ReleaseMerge::Repo
  def main_sha
    rev_parse("origin/main")
  end
end

class ReleaseMergeabilityTest < Minitest::Test
  BASE_CHANGELOG = "# Changelog\n\nHeader.\n\n## 1.1.0 — 2026-10-05\n\nold\n".freeze

  def setup
    @dir = Dir.mktmpdir
    git("init", "-q", "-b", "develop")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    write("CHANGELOG.md", BASE_CHANGELOG)
    write("app.txt", "base\n")
    write("F.txt", "x\n")
    write(ADR, "# ADR\n\nThe decision.\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    @base = git("rev-parse", "HEAD")
    point("origin/main", @base)
    @origin = Dir.mktmpdir
    Open3.capture3("git", "init", "-q", "--bare", @origin)
    git("remote", "add", "origin", @origin)
    @issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
  end

  ADR = "docs/adr/0030-x.md".freeze

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
    FileUtils.remove_entry(@origin) if @origin && File.directory?(@origin)
  end

  def checker(issues: @issues, out: StringIO.new, git: LocalRepo.new(dir: @dir))
    issues.origin = @origin
    ReleaseMergeability::Checker.new(git: git, issues: issues, out: out)
  end

  def verdicts(issues: @issues)
    checker(issues: issues).run.to_h { |r| [r.version, r.verdict] }
  end

  # A release branch cut from base with `files` changed, and remembered as
  # origin/release/VERSION, the ref the nightly check reads.
  def release(version, files)
    git("switch", "-q", "--detach", @base)
    files.each { |path, text| write(path, text) }
    git("add", "-A")
    git("commit", "-q", "-m", "release #{version}")
    point("origin/release/#{version}", git("rev-parse", "HEAD"))
    # The release branch lives on origin too, as on the runner: the nightly reads its head from there.
    git("push", "-q", "--force", "origin", "#{git('rev-parse', 'HEAD')}:refs/heads/release/#{version}")
    git("switch", "-q", "develop")
  end

  # A person merges main into the release by hand, on top of its head, keeping the release's text for the ADR conflict.
  def person_merges_main_into(version)
    merged = LocalRepo.new(dir: @dir).sync_merge("origin/release/#{version}", "origin/main", message: "by hand")[:commit]
    git("push", "-q", "origin", "#{merged}:refs/heads/release/#{version}")
    point("origin/release/#{version}", merged)
  end

  # Advances origin/main by one commit that changes `files`.
  def main_moves(files)
    git("switch", "-q", "--detach", "origin/main")
    files.each { |path, text| write(path, text) }
    git("add", "-A")
    git("commit", "-q", "-m", "main moves")
    point("origin/main", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
  end

  def test_a_branch_that_merges_cleanly_is_a_no_op
    release("1.3.0", "n.txt" => "new\n")
    assert_equal({ "1.3.0" => :clean }, verdicts)
    assert_equal [], @issues.calls
  end

  def test_a_changelog_only_conflict_is_a_no_op
    main_moves("CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.2.0 — 2026-10-19\n\nmain\n\n## 1.1.0 — 2026-10-05\n\nold\n")
    release("1.3.0", "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.3.0 — 2026-10-26\n\nbranch\n\n## 1.1.0 — 2026-10-05\n\nold\n")
    assert_equal({ "1.3.0" => :allowed }, verdicts)
    assert_equal [], @issues.calls, "CHANGELOG.md is resolved by the promotion, so nothing is raised"
  end

  def test_a_code_conflict_raises_one_blocker_and_one_comment
    main_moves("app.txt" => "main\n")
    release("1.3.0", "app.txt" => "branch\n")
    results = checker.run
    assert_equal :blocked, results.first.verdict
    assert_equal ["app.txt"], results.first.paths
    assert checker.failed?(results), "the run fails visibly"
    assert_equal 1, @issues.blockers.size
    blocker = @issues.blockers.first
    assert_equal "Release 1.3.0 does not merge into main", blocker["title"]
    assert_includes blocker["body"], "app.txt"
    assert_equal 1, @issues.comments_by[500].size, "the Release 1.3.0 issue is told once"
    assert_includes @issues.comments(500), "app.txt"
  end

  def test_the_blocker_and_the_comment_are_not_repeated_on_a_rerun
    main_moves("app.txt" => "main\n")
    release("1.3.0", "app.txt" => "branch\n")
    checker.run
    @issues.calls.clear
    results = checker.run
    assert checker.failed?(results), "still failing"
    assert_equal [], @issues.calls.reject { |c| c.first == :update_blocker_body }, "no second blocker, no second comment"
    assert_equal 1, @issues.blockers.size
    assert_equal 1, @issues.comments_by[500].size
  end

  def test_a_predecessor_is_merged_before_the_next_version_is_judged
    # Each branch adds a line after `x` in F.txt. Against main both are clean;
    # once 1.3.0 is on main, 1.4.0 collides with it, which is what Sunday hits.
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "F.txt" => "x\nA\n")
    release("1.4.0", "F.txt" => "x\nB\n")
    assert_equal [], LocalRepo.new(dir: @dir).conflicts("origin/main", "origin/release/1.4.0"), "clean against main alone"
    result = verdicts(issues: issues)
    assert_equal :clean, result["1.3.0"]
    assert_equal :blocked, result["1.4.0"], "judged against main with 1.3.0 merged, not against main alone"
  end

  # The sync (#c): a conflict with main that the sync rules resolve opens one PR into release/X, from the
  # nightly's own merge; a conflict they do not resolve stays a blocker for a person.
  def test_an_adr_conflict_with_main_opens_a_sync_pr_and_holds_the_release
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    assert_equal({ "1.3.0" => :sync }, verdicts)
    assert_equal [[:create_blocker, "1.3.0"], [:comment, 500], [:open_sync_pr, "1.3.0", "sync/main-into-release-1.3.0"]],
                 @issues.calls, "the hold is recorded before the PR exists"
    assert_match(/merge the sync PR/, @issues.open_blocker("1.3.0")["body"])
    sha = git_remote_sha("sync/main-into-release-1.3.0")
    assert_equal [git("rev-parse", "origin/release/1.3.0"), git("rev-parse", "origin/main")],
                 git("rev-list", "--parents", "-n", "1", sha).split[1..]
  end

  def test_a_code_conflict_with_main_stays_a_blocker_for_a_person
    main_moves("app.txt" => "main\n")
    release("1.3.0", "app.txt" => "branch\n")
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    assert_equal [], @issues.calls.select { |c| c.first == :open_sync_pr }
    assert_equal 1, @issues.blockers.size
  end

  def test_a_rerun_does_not_open_a_second_sync_pr
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    verdicts
    before = git_remote_sha("sync/main-into-release-1.3.0")
    @issues.calls.clear
    # A later committer time gives the rebuilt merge a new sha, so only the parents-and-tree check keeps it in place.
    later = ENV["GIT_COMMITTER_DATE"]
    ENV["GIT_COMMITTER_DATE"] = "2030-01-01T00:00:00Z"
    assert_equal({ "1.3.0" => :sync }, verdicts)
    assert_equal [], @issues.calls.select { |c| c.first == :open_sync_pr }
    assert_equal before, git_remote_sha("sync/main-into-release-1.3.0"), "same parents and tree: no push on a rerun"
  ensure
    ENV["GIT_COMMITTER_DATE"] = later
  end

  # Round 2 of #1577: a second version whose only conflict with main is an ADR still syncs on a chain base.
  def test_a_second_version_with_only_an_adr_conflict_still_syncs
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "F.txt" => "x\nA\n")
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.3.0" => :clean, "1.4.0" => :sync }, verdicts(issues: issues))
  end

  # 1.3.0 and 1.4.0 both amend the ADR main amended, so each needs its own sync.
  def two_versions_that_need_a_sync
    @issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nother amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
  end

  # #1873: a sync is published while an earlier version's sync is still pending, and each keeps its own hold.
  def test_a_sync_is_published_while_an_earlier_sync_is_pending
    two_versions_that_need_a_sync
    out = StringIO.new
    c = checker(out: out)
    results = c.run
    assert_equal({ "1.3.0" => :sync, "1.4.0" => :sync }, results.to_h { |r| [r.version, r.verdict] })
    refute c.failed?(results), "both wait in their PRs"
    %w[1.3.0 1.4.0].each do |version|
      refute_nil @issues.sync_pr(version)
      assert_match(/merge the sync PR/, @issues.open_blocker(version)["body"])
      assert_match(/sync PR opened/, out.string.lines.find { |l| l.start_with?("release #{version}:") })
    end
  end

  # #1873: what is published is the version's own release and main, never the earlier version's unlanded text.
  def test_a_sync_published_behind_another_carries_only_its_own_release_and_main
    two_versions_that_need_a_sync
    checker.run
    sha = git_remote_sha("sync/main-into-release-1.4.0")
    assert_equal [git("rev-parse", "origin/release/1.4.0"), git("rev-parse", "origin/main")],
                 git("rev-list", "--parents", "-n", "1", sha).split[1..]
    text = git("show", "#{sha}:#{ADR}")
    assert_includes text, "other amendment"
    assert_includes text, "main amendment"
    refute_includes text, "branch amendment"
  end

  # #1873: merging the later version's sync first does not release it. It still collides with the earlier version, so it
  # is held until that one is on main, and then it needs main once more.
  def test_a_later_sync_that_lands_first_is_still_held_behind_the_earlier_version
    two_versions_that_need_a_sync
    checker.run
    person_merges_main_into("1.4.0")
    @issues.close_sync_pr("1.4.0", 701)
    assert_equal({ "1.3.0" => :sync, "1.4.0" => :blocked }, verdicts)
    refute_nil @issues.open_blocker("1.4.0")

    # 1.3.0's sync lands and 1.3.0 ships.
    person_merges_main_into("1.3.0")
    point("origin/main", git("rev-parse", "origin/release/1.3.0"))
    @issues.close_sync_pr("1.3.0", 700)
    assert_equal({ "1.3.0" => :clean, "1.4.0" => :sync }, verdicts)
    refute_nil @issues.sync_pr("1.4.0")
    refute_nil @issues.open_blocker("1.4.0")
  end

  # #1748: closing the sync PR unmerged does not release the hold, and merging it does (on the next run).
  def test_a_sync_pr_closed_unmerged_keeps_the_hold_until_the_release_merges
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    refute checker.failed?(checker.run), "a published sync is not a failed run"
    @issues.close_sync_pr("1.3.0", 700)
    refute_nil @issues.open_blocker("1.3.0"), "the operator closed the PR; the conflict is still there"
    assert_equal({ "1.3.0" => :sync }, verdicts)
    refute_nil @issues.open_blocker("1.3.0")
    person_merges_main_into("1.3.0")
    @issues.close_sync_pr("1.3.0", 700)
    assert_equal({ "1.3.0" => :clean }, verdicts)
    assert_nil @issues.open_blocker("1.3.0")
  end

  # The blocker lookup is a GitHub search, whose index lags the write: an issue created a moment ago is not found yet.
  class LaggingSearchIssues < FakeIssues
    def open_blocker(_version) = nil

    def open_sync_pr(*) = raise("gh pr create exited 1")
  end

  def test_a_failure_after_the_hold_updates_the_one_blocker_even_when_search_lags
    issues = LaggingSearchIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.3.0" => :blocked }, verdicts(issues: issues))
    assert_equal 1, issues.blockers.size, "one blocker per version, not one per reason"
    assert_match(/PR could not be opened/, issues.blockers.first["body"])
  end

  # A release whose only conflict is one the promotion resolves needs no change, so a cleanup hold does not ask for one.
  def test_a_cleanup_hold_on_an_allowed_release_does_not_ask_for_a_change
    log = ->(version, text) { "# Changelog\n\nHeader.\n\n## #{version} — 2026-10-19\n\n#{text}\n\n## 1.1.0 — 2026-10-05\n\nold\n" }
    main_moves("CHANGELOG.md" => log.call("1.2.0", "main"))
    release("1.3.0", "CHANGELOG.md" => log.call("1.3.0", "branch"))
    @issues.open_sync_pr("1.3.0", "sync/main-into-release-1.3.0", "")
    push_commit("origin/release/1.3.0", "sync/main-into-release-1.3.0")
    assert_sync_pr_is_not_closed(/not the nightly's own merge/)
    refute_match(/does not merge into main|Conflicting paths/, @issues.open_blocker("1.3.0")["body"])
  end

  # #1748: the hold comes first, so when it cannot be recorded nothing is pushed or opened.
  def test_a_hold_that_cannot_be_recorded_publishes_no_sync
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    @issues.define_singleton_method(:create_blocker) { |*| raise "gh issue create exited 1" }
    c = checker
    results = c.run
    assert_equal :unknown, results.first.verdict
    assert c.failed?(results)
    assert_nil @issues.sync_pr("1.3.0")
    assert_nil git_remote_sha("sync/main-into-release-1.3.0")
  end

  # #1876: 1.4.0 carries the same resolution as 1.3.0, so it is clean on the chain, but main alone still conflicts with
  # it. Its sync PR stays open, and so does the blocker while that PR is open: a person can close the PR unmerged, and
  # nothing else would hold the release (owner decision, 2026-12-25). Both chain and run read it as clean.
  def test_a_release_clean_only_on_an_ordinary_chain_keeps_its_sync_pr
    issues = FakeIssues.new(versions: [["1.4.0", "internal"]])
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.4.0" => :sync }, verdicts(issues: issues))
    # 1.3.0 merged main in by hand and took 1.4.0's text, so on top of 1.3.0 the two sides agree.
    git("switch", "-q", "--detach", "origin/main")
    write(ADR, "# ADR\n\nThe decision.\n\nbranch amendment\n")
    git("commit", "-qam", "1.3.0 resolves by hand")
    point("origin/release/1.3.0", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
    both = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    both.open_sync_pr("1.4.0", "sync/main-into-release-1.4.0", "")
    out = StringIO.new
    both.create_blocker("1.4.0", "the hold its sync raised")
    c = checker(issues: both, out: out)
    results = c.run
    assert_equal({ "1.3.0" => :clean, "1.4.0" => :clean }, results.to_h { |r| [r.version, r.verdict] })
    refute c.failed?(results), "it waits for a person, as a published sync does"
    assert_match(/only on top of an earlier version.*sync PR/, both.open_blocker("1.4.0")["body"])
    assert_includes both.open_blocker("1.4.0")["body"], ADR
    refute_nil both.sync_pr("1.4.0"), "main still conflicts with 1.4.0, so its proposal stays"
    assert_match(/sync PR stays open/, out.string)
  end

  # 1.4.0's sync is published and holds it, then 1.3.0 takes the same resolution by hand: 1.4.0 merges on top of 1.3.0
  # and still conflicts with main alone. The operator then closes 1.4.0's sync PR unmerged.
  def a_declined_sync_that_merges_only_on_the_chain
    @issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.4.0" => :sync }, verdicts)
    git("switch", "-q", "--detach", "origin/main")
    write(ADR, "# ADR\n\nThe decision.\n\nbranch amendment\n")
    git("commit", "-qam", "1.3.0 resolves by hand")
    point("origin/release/1.3.0", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
    @issues.close_sync_pr("1.4.0", 700)
  end

  # Owner decision, 2026-12-25: closing the PR unmerged does not start a countdown. The hold stays every night, and
  # clears once the cause is gone: here 1.3.0 ships, so main itself merges with 1.4.0.
  def test_the_hold_of_a_declined_sync_stays_until_main_alone_merges
    a_declined_sync_that_merges_only_on_the_chain
    2.times do
      c = checker
      results = c.run
      assert_equal :clean, results.last.verdict
      refute c.failed?(results), "it waits for a person"
      refute_nil @issues.open_blocker("1.4.0")
    end
    assert_equal 1, @issues.blockers.size, "the same issue every night"
    assert_match(/removes the release-blocker label/, @issues.open_blocker("1.4.0")["body"])

    point("origin/main", git("rev-parse", "origin/release/1.3.0"))
    assert_equal :clean, verdicts["1.4.0"]
    assert_nil @issues.open_blocker("1.4.0"), "main merges with it, so nothing is left to hold"
  end

  # A night whose check failed rewrites the blocker's text; it must not forget that a declined sync raised it.
  def test_the_hold_of_a_declined_sync_survives_a_night_whose_check_failed
    a_declined_sync_that_merges_only_on_the_chain
    repo = LocalRepo.new(dir: @dir)
    head = git("rev-parse", "origin/release/1.4.0")
    original = repo.method(:merge_commit)
    repo.define_singleton_method(:merge_commit) do |base, branch, **kw|
      raise "git exited 128" if branch == head

      original.call(base, branch, **kw)
    end
    assert_equal :blocked, checker(git: repo).run.last.verdict
    assert_match(/could not be checked/, @issues.open_blocker("1.4.0")["body"])
    assert_equal :clean, verdicts["1.4.0"]
    refute_nil @issues.open_blocker("1.4.0")
  end

  # The label is the person's way out: without it there is no blocker to keep, and the nightly does not raise it again.
  def test_a_declined_sync_whose_label_a_person_removed_is_not_held_again
    a_declined_sync_that_merges_only_on_the_chain
    verdicts
    @issues.blockers.first["state"] = "unlabelled"
    assert_equal :clean, verdicts["1.4.0"]
    assert_nil @issues.open_blocker("1.4.0")
    assert_equal 1, @issues.blockers.size
  end

  # A blocker no sync raised keeps the ordinary policy: it clears once the release merges on top of its predecessor.
  def test_an_ordinary_blocker_still_clears_on_the_chain
    a_declined_sync_that_merges_only_on_the_chain
    @issues.clear_blocker("1.4.0")
    @issues.create_blocker("1.4.0", "a conflict with 1.3.0, now resolved")
    assert_equal :clean, verdicts["1.4.0"]
    assert_nil @issues.open_blocker("1.4.0")
  end

  # The hold is raised even when an earlier run already cleared it.
  def test_a_sync_pr_that_is_the_only_hold_gets_a_blocker
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    git("switch", "-q", "--detach", "origin/main")
    write(ADR, "# ADR\n\nThe decision.\n\nbranch amendment\n")
    git("commit", "-qam", "1.3.0 resolves by hand")
    point("origin/release/1.3.0", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    issues.open_sync_pr("1.4.0", "sync/main-into-release-1.4.0", "")
    verdicts(issues: issues)
    refute_nil issues.open_blocker("1.4.0")
    refute_nil issues.sync_pr("1.4.0")
  end

  # Round 10 of #1577: a release that merges into main again closes its stale sync PR before it clears the hold.
  def test_a_clean_release_closes_its_stale_sync_pr_and_clears_the_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.3.0" => :sync }, verdicts(issues: issues))
    refute_nil issues.sync_pr("1.3.0")
    person_merges_main_into("1.3.0")
    assert_equal({ "1.3.0" => :clean }, verdicts(issues: issues))
    assert_nil issues.sync_pr("1.3.0")
    assert_includes issues.calls, [:close_sync_pr, "1.3.0", 700]
    assert_nil issues.open_blocker("1.3.0")
  end

  # Round 10 of #1577: when the stale sync PR cannot be closed, the release keeps its blocker.
  def test_a_failed_close_of_the_stale_sync_pr_keeps_the_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    verdicts(issues: issues)
    person_merges_main_into("1.3.0")
    issues.define_singleton_method(:close_sync_pr) { |*| raise "gh pr close exited 1" }
    assert_equal({ "1.3.0" => :blocked }, verdicts(issues: issues))
    body = issues.open_blocker("1.3.0")["body"]
    assert_match(/could not close its stale sync PR/, body)
    refute_match(/does not merge into main|Conflicting paths/, body, "nothing conflicts, so the hold does not say so")
  end

  # A clean release with an open sync PR, and what moved between the verdict and the close (#1878). Each is held, and
  # the PR stays open for a person.
  def assert_sync_pr_is_not_closed(reason, git: LocalRepo.new(dir: @dir))
    c = checker(git: git)
    results = c.run
    assert_equal :blocked, results.first.verdict
    assert c.failed?(results)
    refute_nil @issues.sync_pr("1.3.0"), "the PR stays open"
    assert_match(reason, @issues.open_blocker("1.3.0")["body"])
  end

  def clean_release_with_an_open_sync_pr
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.3.0" => :sync }, verdicts)
    person_merges_main_into("1.3.0")
  end

  # A commit on top of `from`, pushed to origin's `branch`.
  def push_commit(from, branch)
    git("switch", "-q", "--detach", from)
    write("pushed.txt", "pushed\n")
    git("add", "-A")
    git("commit", "-q", "-m", "a writer pushes")
    git("push", "-q", "origin", "HEAD:refs/heads/#{branch}")
    git("switch", "-q", "develop")
  end

  def test_a_sync_pr_a_writer_pushed_to_is_not_closed
    clean_release_with_an_open_sync_pr
    push_commit(git_remote_sha("sync/main-into-release-1.3.0"), "sync/main-into-release-1.3.0")
    git("fetch", "-q", "origin")
    assert_sync_pr_is_not_closed(/not the nightly's own merge/)
  end

  def test_a_sync_pr_is_not_closed_when_the_release_moved_after_the_verdict
    clean_release_with_an_open_sync_pr
    push_commit("origin/release/1.3.0", "release/1.3.0")
    # The push updated the tracking ref; the check read the head before it.
    point("origin/release/1.3.0", git("rev-parse", "origin/release/1.3.0~1"))
    assert_sync_pr_is_not_closed(%r{release/1\.3\.0 moved during the check})
  end

  def test_a_sync_pr_is_not_closed_when_its_branch_moves_after_it_was_read
    clean_release_with_an_open_sync_pr
    read = @issues.method(:sync_pr).unbind.bind(@issues)
    old = git_remote_sha("sync/main-into-release-1.3.0")
    @issues.define_singleton_method(:sync_pr) { |version| read.call(version)&.merge("headRefOid" => old) }
    push_commit(old, "sync/main-into-release-1.3.0")
    assert_sync_pr_is_not_closed(%r{sync/main-into-release-1\.3\.0 moved during the check})
  end

  def test_a_sync_pr_is_not_closed_when_main_moved_after_the_verdict
    clean_release_with_an_open_sync_pr
    repo = LocalRepo.new(dir: @dir)
    calls = 0
    later = @base
    repo.define_singleton_method(:main_sha) { (calls += 1) == 1 ? super() : later }
    assert_sync_pr_is_not_closed(/main moved during the check/, git: repo)
  end

  # A recut release no longer descends from the head the sync was built on, so the PR is ambiguous and a person closes it.
  def test_a_sync_pr_of_a_recut_release_is_not_closed
    clean_release_with_an_open_sync_pr
    release("1.3.0", "recut.txt" => "x\n")
    assert_sync_pr_is_not_closed(/not the nightly's own merge/)
  end

  # #1735: heads with no common history are a reason on the hold, and the later versions are still judged.
  def test_a_release_with_no_history_in_common_with_main_is_held_with_the_reason
    git("switch", "-q", "--orphan", "unrelated")
    write("root.txt", "another root\n")
    git("add", "-A")
    git("commit", "-q", "-m", "unrelated root")
    point("origin/release/1.3.0", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    assert_match(/no merge base/, @issues.open_blocker("1.3.0")["body"])
  end

  # Round 9 of #1577: a writer pushes to the sync branch after the push and the PR. The blocker is not cleared.
  def test_a_sync_branch_tip_that_moves_after_publish_keeps_its_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    issues.create_blocker("1.3.0", "an earlier hold")
    dir = @dir
    issues.define_singleton_method(:open_sync_pr) do |version, branch, body|
      super(version, branch, body)
      Open3.capture3("git", "switch", "-q", "--detach", "origin/release/1.3.0", chdir: dir)
      File.write(File.join(dir, "foreign.txt"), "foreign\n")
      Open3.capture3("git", "add", "-A", chdir: dir)
      Open3.capture3("git", "commit", "-q", "-m", "a writer on the sync branch", chdir: dir)
      Open3.capture3("git", "push", "-q", "--force", "origin", "HEAD:refs/heads/#{branch}", chdir: dir)
    end
    assert_equal({ "1.3.0" => :blocked }, verdicts(issues: issues))
    assert_match(%r{sync/main-into-release-1\.3\.0 moved after the sync was published}, issues.open_blocker("1.3.0")["body"])
  end

  # Round 8 of #1577: the release head moves after the sync is pushed and its PR opened. The blocker is not cleared.
  def test_a_release_head_that_moves_after_the_sync_is_published_keeps_its_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    issues.create_blocker("1.3.0", "an earlier hold")
    dir = @dir
    issues.define_singleton_method(:open_sync_pr) do |version, branch, body|
      super(version, branch, body)
      Open3.capture3("git", "switch", "-q", "--detach", "origin/release/1.3.0", chdir: dir)
      File.write(File.join(dir, "moved.txt"), "moved\n")
      Open3.capture3("git", "add", "-A", chdir: dir)
      Open3.capture3("git", "commit", "-q", "-m", "release moves after publish", chdir: dir)
      Open3.capture3("git", "push", "-q", "--force", "origin", "HEAD:refs/heads/release/1.3.0", chdir: dir)
    end
    assert_equal({ "1.3.0" => :blocked }, verdicts(issues: issues))
    assert_match(/moved after the sync was published/, issues.open_blocker("1.3.0")["body"])
  end

  # Round 1 of #1577: a predecessor's collision is not main's, so a sync does not clear it.
  def test_a_predecessor_code_collision_with_an_adr_conflict_stays_blocked
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "F.txt" => "x\nA\n")
    release("1.4.0", "F.txt" => "x\nB\n", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    result = verdicts(issues: issues)
    assert_equal :clean, result["1.3.0"]
    assert_equal :blocked, result["1.4.0"]
    assert_equal [], issues.calls.select { |c| c.first == :open_sync_pr }
  end

  # Round 1 of #1577: an unknown judgment is reported, raises no blocker, and does not stop the later versions.
  def test_a_check_that_fails_holds_its_release_and_the_later_versions_are_still_judged
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "app.txt" => "one\n")
    release("1.4.0", "F.txt" => "x\ny\n")
    c = checker(issues: issues)
    repo = c.instance_variable_get(:@git)
    original = repo.method(:merge_commit)
    repo.define_singleton_method(:merge_commit) do |base, head, **kw|
      raise "boom" if head == git("rev-parse", "origin/release/1.3.0")

      original.call(base, head, **kw)
    end
    results = c.run
    assert_equal :blocked, results.find { |r| r.version == "1.3.0" }.verdict, "a failed check is not a clean one"
    assert_match(/held until the next run/, issues.open_blocker("1.3.0")["body"])
    assert_equal :clean, results.find { |r| r.version == "1.4.0" }.verdict
    assert c.failed?(results)
  end

  # Round 6 of #1577 (body): a read failure on the sync branch holds that release; later releases are still judged.
  def test_a_remote_read_failure_holds_that_release_and_the_run_continues
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", "app.txt" => "later\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    repo = LocalRepo.new(dir: @dir)
    original = repo.method(:fetched_branch_sha)
    repo.define_singleton_method(:fetched_branch_sha) do |branch|
      raise "git ls-remote exited 128" if branch.start_with?("sync/")

      original.call(branch)
    end
    results = ReleaseMergeability::Checker.new(git: repo, issues: issues, out: StringIO.new).run
    assert_equal :blocked, results.find { |r| r.version == "1.3.0" }.verdict
    assert_match(/could not be published/, issues.open_blocker("1.3.0")["body"])
    assert_equal :clean, results.find { |r| r.version == "1.4.0" }.verdict
  end

  # Round 6 of #1577 (body): the sync branch is pushed, the PR creation then fails. The release is held; the next run
  # finds the pushed branch as its own and opens the PR.
  class PrCreationFailsOnce < FakeIssues
    def initialize(**kwargs)
      super
      @fail_next = true
    end

    def open_sync_pr(version, branch, body)
      if @fail_next
        @fail_next = false
        raise "gh pr create exited 1"
      end
      super
    end
  end

  def test_a_pr_creation_failure_after_the_push_holds_and_the_next_run_opens_it
    issues = PrCreationFailsOnce.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.3.0" => :blocked }, verdicts(issues: issues))
    refute_nil git_remote_sha("sync/main-into-release-1.3.0"), "the pushed branch stays"
    assert_match(/PR could not be opened/, issues.open_blocker("1.3.0")["body"])
    assert_equal({ "1.3.0" => :sync }, verdicts(issues: issues))
    assert_match(/merge the sync PR/, issues.open_blocker("1.3.0")["body"], "published now, and held until it lands")
    refute_nil issues.sync_pr("1.3.0")
  end

  # Round 6 of #1577 (inline): a person's PR on the same head and base is not this sync. Opening one fails, and the
  # release is held rather than cleared.
  class PersonPrIssues < FakeIssues
    def sync_pr(_version) = nil

    def open_sync_pr(_version, _branch, _body)
      raise "a pull request for this head and base already exists"
    end
  end

  def test_a_person_pr_on_the_sync_head_holds_the_release
    issues = PersonPrIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    issues.create_blocker("1.3.0", "old")
    assert_equal({ "1.3.0" => :blocked }, verdicts(issues: issues))
    assert_match(/could not be opened/, issues.open_blocker("1.3.0")["body"])
  end

  # Round 6 of #1577 (body): a verdict judged on a chain that carries an unlanded sync never clears an existing hold.
  # Round 6 of #1577 (body): an ordinary clean predecessor is not an unlanded sync, so it does not hold a later clean
  # verdict's hold: the later release clears as it would on main.
  def test_an_ordinary_clean_predecessor_does_not_keep_a_later_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "app.txt" => "one\n")
    release("1.4.0", "F.txt" => "x\ny\n")
    issues.create_blocker("1.4.0", "an earlier hold")
    assert_equal :clean, verdicts(issues: issues)["1.4.0"]
    assert_nil issues.open_blocker("1.4.0"), "no sync is in the chain, so the hold clears"
  end

  # Round 7 of #1577 (body, minor): a release that is clean against main too is independent of the unlanded repair, so
  # its hold clears even while an unrelated predecessor sync is pending.
  def test_an_independent_repair_on_an_unlanded_chain_clears_its_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", "app.txt" => "later\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    issues.create_blocker("1.4.0", "an earlier hold")
    result = verdicts(issues: issues)
    assert_equal :clean, result["1.4.0"]
    assert_nil issues.open_blocker("1.4.0"), "clean against main as well: independent, the hold clears"
  end

  # Round 7 of #1577: a CHANGELOG-only conflict with main is :allowed on the chain and on main, so it is clean for the gate
  # and the hold clears while the predecessor's sync is pending.
  def test_an_allowed_release_behind_a_pending_sync_clears_its_hold
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.4.0 — 2026-10-26\n\nbranch\n\n## 1.1.0 — 2026-10-05\n\nold\n")
    main_moves(
      ADR => "# ADR\n\nThe decision.\n\nmain amendment\n",
      "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.2.0 — 2026-10-19\n\nmain\n\n## 1.1.0 — 2026-10-05\n\nold\n"
    )
    issues.create_blocker("1.4.0", "an earlier hold")
    result = verdicts(issues: issues)
    assert_equal :sync, result["1.3.0"]
    assert_equal :allowed, result["1.4.0"]
    assert_nil issues.open_blocker("1.4.0"), "allowed against main as well: independent, the hold clears"
  end

  # Round 7 of #1577 (body, major): both releases made the same release-note edit that conflicts with main. The
  # predecessor's published sync keeps that text, so the later release is clean on the chain but not on main. It depends
  # on the unlanded repair, so it is held, and it has no issue yet, so the hold is created.
  NOTES = "fastlane/release-notes/v1.3.0/en-US.txt".freeze

  def test_a_clean_chain_merge_that_conflicts_on_main_is_held_even_with_no_issue_yet
    write(NOTES, "base notes\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base notes")
    @base = git("rev-parse", "HEAD")
    point("origin/main", @base)
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", NOTES => "release notes\n")
    release("1.4.0", NOTES => "release notes\n")
    main_moves(NOTES => "main notes\n")
    result = verdicts(issues: issues)
    assert_equal :sync, result["1.3.0"]
    assert_equal :blocked, result["1.4.0"]
    assert_match(/clean only on a chain that carries a sync not yet on main/, issues.open_blocker("1.4.0")["body"])
  end

  # Round 1 of #1577: a person's merge whose first parent is a commit made on top of the release is not replaced.
  def test_a_person_edit_under_the_sync_merge_is_not_replaced
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release_head = git("rev-parse", "origin/release/1.3.0")
    git("switch", "-q", "--detach", release_head)
    write("hand.txt", "a person's change on the branch\n")
    git("add", "-A")
    git("commit", "-q", "-m", "hand change on top of the release")
    hand = git("rev-parse", "HEAD")
    merged = LocalRepo.new(dir: @dir).sync_merge(hand, git("rev-parse", "origin/main"), message: "hand sync")[:commit]
    git("push", "-q", "origin", "#{merged}:refs/heads/sync/main-into-release-1.3.0")
    git("switch", "-q", "develop")
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    assert_equal merged, git_remote_sha("sync/main-into-release-1.3.0")
    assert_match(/not the nightly's own merge/, @issues.open_blocker("1.3.0")["body"])
  end

  # Round 3 of #1577: a recomputable merge whose second parent is main plus a commit of its own is not replaced.
  def test_a_second_parent_that_is_not_on_main_is_not_replaced
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release_head = git("rev-parse", "origin/release/1.3.0")
    git("switch", "-q", "--detach", "origin/main")
    write("fixed.txt", "a fix only on this merge\n")
    git("add", "-A")
    git("commit", "-q", "-m", "a fix on a copy of main")
    fixed_main = git("rev-parse", "HEAD")
    merged = LocalRepo.new(dir: @dir).sync_merge(release_head, fixed_main, message: "foreign sync")[:commit]
    git("push", "-q", "origin", "#{merged}:refs/heads/sync/main-into-release-1.3.0")
    git("switch", "-q", "develop")
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    assert_equal merged, git_remote_sha("sync/main-into-release-1.3.0")
  end

  # Round 4 of #1577: an earlier version's sync is the chain the next version is judged on, so a code collision with
  # that version's head is blocked, while an ADR-only conflict still syncs on the chain.
  def test_a_code_collision_with_an_earlier_sync_head_stays_blocked
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "F.txt" => "x\nA\n", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", "F.txt" => "x\nB\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    result = verdicts(issues: issues)
    assert_equal :sync, result["1.3.0"]
    assert_equal :blocked, result["1.4.0"]
  end

  def test_an_adr_only_version_after_an_earlier_sync_still_syncs
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch one\n")
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nbranch two\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    assert_equal({ "1.3.0" => :sync, "1.4.0" => :sync }, verdicts(issues: issues))
  end

  # Round 4 of #1577: a failed verification of an existing sync branch is "not its own": that release is blocked
  # for a person, and the later versions are still judged.
  def test_a_failed_verification_blocks_that_release_and_the_run_continues
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", "app.txt" => "later\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    verdicts(issues: issues)
    # main moves again, so the rebuilt sync differs from the stored one and the stored one must be verified.
    main_moves("other.txt" => "later\n")
    c = checker(issues: issues)
    c.instance_variable_get(:@git).define_singleton_method(:verify_sync) { |*_a, **_k| raise "git exited 128" }
    results = c.run
    assert_equal :blocked, results.find { |r| r.version == "1.3.0" }.verdict
    assert_match(/not the nightly's own merge/, issues.open_blocker("1.3.0")["body"])
    assert_equal :clean, results.find { |r| r.version == "1.4.0" }.verdict
  end

  # Round 5 of #1577: the chain carries the combined merge, not the standalone sync. 1.4.0's sync is standalone-clean
  # against 1.3.0's sync, but its ADR-only change sits on the chain that already holds 1.3.0's code, so 1.5.0's code
  # collision with 1.3.0 is seen and blocked.
  def test_the_chain_carries_the_combined_merge_so_an_older_code_collision_is_seen
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"], ["1.5.0", "internal"]])
    release("1.3.0", "F.txt" => "x\nA\n", ADR => "# ADR\n\nThe decision.\n\nbranch one\n")
    release("1.4.0", ADR => "# ADR\n\nThe decision.\n\nbranch two\n")
    release("1.5.0", "F.txt" => "x\nB\n", ADR => "# ADR\n\nThe decision.\n\nbranch three\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    result = verdicts(issues: issues)
    assert_equal :sync, result["1.3.0"]
    assert_equal :sync, result["1.4.0"]
    assert_equal :blocked, result["1.5.0"]
  end

  # Round 5 of #1577: a sync refused at publication does not become the chain. 1.4.0 collides with 1.3.0's code, so
  # judged on the refused repair it would be blocked; judged on main, as if 1.3.0 had not been proposed, it syncs.
  def test_a_refused_sync_leaves_the_next_version_judged_on_main
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", "F.txt" => "x\nA\n", ADR => "# ADR\n\nThe decision.\n\nbranch one\n")
    release("1.4.0", "F.txt" => "x\nB\n", ADR => "# ADR\n\nThe decision.\n\nbranch two\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    verdicts(issues: issues)
    git("switch", "-q", "--detach", git_remote_sha("sync/main-into-release-1.3.0"))
    write("hand.txt", "a person's edit\n")
    git("add", "-A")
    git("commit", "-q", "-m", "a person edits the sync branch")
    git("push", "-q", "origin", "HEAD:refs/heads/sync/main-into-release-1.3.0")
    git("switch", "-q", "develop")
    main_moves("other.txt" => "later\n")
    result = verdicts(issues: issues)
    assert_equal :blocked, result["1.3.0"]
    assert_equal :sync, result["1.4.0"], "judged on main, not on the refused repair"
  end

  # Round 5 of #1577: a release head that moves before the sync is published is not published on the old head. The
  # result is unknown, nothing is pushed, and no blocker is raised.
  def test_a_release_head_that_moves_during_the_check_publishes_nothing
    issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    repo = LocalRepo.new(dir: @dir)
    dir = @dir
    head = git("rev-parse", "origin/release/1.3.0")
    original = repo.method(:sync_merge)
    repo.define_singleton_method(:sync_merge) do |*args, **kw|
      built = original.call(*args, **kw)
      Open3.capture3("git", "switch", "-q", "--detach", head, chdir: dir)
      File.write(File.join(dir, "moved.txt"), "moved\n")
      Open3.capture3("git", "add", "-A", chdir: dir)
      Open3.capture3("git", "commit", "-q", "-m", "release moves", chdir: dir)
      moved = Open3.capture3("git", "rev-parse", "HEAD", chdir: dir).first.strip
      Open3.capture3("git", "push", "-q", "--force", "origin", "#{moved}:refs/heads/release/1.3.0", chdir: dir)
      built
    end
    c = ReleaseMergeability::Checker.new(git: repo, issues: issues, out: StringIO.new)
    result = c.run.first
    assert_equal :blocked, result.verdict
    assert_match(/moved during the check/, result.reason)
    assert_nil git_remote_sha("sync/main-into-release-1.3.0")
    assert_match(/moved during the check/, issues.open_blocker("1.3.0")["body"], "a candidate with no hold is the bug")
    assert c.failed?([result])
  end

  # Round 5 of #1577: a rejected sync push (the lease refused) holds that release, and the later versions are still judged.
  def test_a_rejected_sync_push_does_not_stop_the_later_versions
    issues = FakeIssues.new(versions: [["1.3.0", "internal"], ["1.4.0", "internal"]])
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    release("1.4.0", "app.txt" => "later\n")
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    repo = LocalRepo.new(dir: @dir)
    repo.define_singleton_method(:push_sync) { |*_a, **_k| raise "git push exited 1" }
    results = ReleaseMergeability::Checker.new(git: repo, issues: issues, out: StringIO.new).run
    assert_equal :blocked, results.find { |r| r.version == "1.3.0" }.verdict
    refute_nil issues.open_blocker("1.3.0")
    assert_equal :clean, results.find { |r| r.version == "1.4.0" }.verdict
  end

  # Round 6 of #1577: the lookup counts only the App's own, same-repository PR; a person's or a fork's PR with the
  # same head and base is not this sync. With no App slug nothing counts, so the release is held.
  def test_the_sync_pr_lookup_counts_only_the_apps_own_same_repository_pr
    prs = [
      { "number" => 1, "author" => { "login" => "someone" }, "isCrossRepository" => false },
      { "number" => 2, "author" => { "login" => "app/muviss-release" }, "isCrossRepository" => true },
      { "number" => 3, "author" => { "login" => "app/muviss-release" }, "isCrossRepository" => false }
    ]
    issues = ReleaseMergeability::GitHubIssues.allocate
    issues.instance_variable_set(:@repo, "owner/repo")
    issues.define_singleton_method(:gh) { |*_a, **_k| JSON.generate(prs) }
    slug = ENV["RELEASE_APP_SLUG"]
    ENV["RELEASE_APP_SLUG"] = "muviss-release"
    assert_equal 3, issues.sync_pr("1.3.0")["number"]
    prs.delete_at(2)
    assert_nil issues.sync_pr("1.3.0"), "a person's and a fork's PR are not the sync"
    ENV["RELEASE_APP_SLUG"] = nil
    assert_nil issues.sync_pr("1.3.0"), "no App slug, nothing counts"
  ensure
    ENV["RELEASE_APP_SLUG"] = slug
  end

  # Round 1 of #1577: an absent branch is pushed with a lease that requires it to stay absent.
  def test_a_sync_push_to_an_absent_branch_refuses_a_branch_another_writer_made
    git("push", "-q", "origin", "#{@base}:refs/heads/sync/main-into-release-1.3.0")
    git("switch", "-q", "--detach", @base)
    write("other.txt", "one more\n")
    git("add", "-A")
    git("commit", "-q", "-m", "a new commit")
    sha = git("rev-parse", "HEAD")
    git("switch", "-q", "develop")
    assert_raises(RuntimeError) { LocalRepo.new(dir: @dir).push_sync(sha, "sync/main-into-release-1.3.0") }
    assert_equal @base, git_remote_sha("sync/main-into-release-1.3.0")
  end

  def test_a_newer_main_moves_the_nightly_sync_branch_with_a_lease
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    verdicts
    old = git_remote_sha("sync/main-into-release-1.3.0")
    main_moves("other.txt" => "later\n")
    verdicts
    new = git_remote_sha("sync/main-into-release-1.3.0")
    refute_equal old, new
    assert_equal git("rev-parse", "origin/main"), git("rev-list", "--parents", "-n", "1", new).split[2]
  end

  def test_a_person_commit_on_the_sync_branch_is_not_overwritten
    main_moves(ADR => "# ADR\n\nThe decision.\n\nmain amendment\n")
    release("1.3.0", ADR => "# ADR\n\nThe decision.\n\nbranch amendment\n")
    verdicts
    git("switch", "-q", "--detach", git_remote_sha("sync/main-into-release-1.3.0"))
    write("hand.txt", "someone's fix\n")
    git("add", "-A")
    git("commit", "-q", "-m", "a person edits the sync branch")
    git("push", "-q", "origin", "HEAD:refs/heads/sync/main-into-release-1.3.0")
    person = git("rev-parse", "HEAD")
    git("switch", "-q", "develop")
    main_moves("other.txt" => "later\n")
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    assert_equal person, git_remote_sha("sync/main-into-release-1.3.0")
    assert_match(/not the nightly's own merge/, @issues.open_blocker("1.3.0")["body"])
  end

  # The sha a remote branch holds, from origin (the test repository is its own origin).
  def git_remote_sha(branch)
    git("ls-remote", "origin", "refs/heads/#{branch}").split.first
  end

  # Stuck-train cases (P3). (ii): a branch that cannot merge main has no automatic way out, so it stays blocked on every
  # night until a person brings main in; the nightly never pushes a code resolution. (iii): a hotfix on main that the
  # release line lacks blocks it only when the two collide, and the branch clears once it carries the fix.
  def test_a_code_conflict_stays_blocked_until_a_person_merges_main_in
    main_moves("app.txt" => "main\n")
    release("1.3.0", "app.txt" => "branch\n")
    checker.run
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    assert_equal 1, @issues.blockers.size
    assert_equal [], @issues.calls.select { |c| c.first == :open_sync_pr }, "nothing is pushed for a code conflict"

    # The person's recovery: main merged into the branch, with main's text kept for the conflicting line.
    git("switch", "-q", "--detach", "origin/release/1.3.0")
    write("app.txt", "main\n")
    git("commit", "-qam", "person merges main in and keeps its line")
    point("origin/release/1.3.0", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
    assert_equal({ "1.3.0" => :clean }, verdicts)
    assert_nil @issues.open_blocker("1.3.0"), "the blocker closes once the branch merges again"
  end

  def test_a_hotfix_on_main_the_release_lacks_does_not_block_when_they_do_not_collide
    main_moves("app.txt" => "hotfix\n")
    release("1.3.0", "F.txt" => "x\nlocal\n")
    assert_equal({ "1.3.0" => :clean }, verdicts)
    assert_equal [], @issues.calls
  end

  def test_a_hotfix_colliding_with_the_release_blocks_until_the_fix_is_on_the_branch
    main_moves("app.txt" => "hotfix\n")
    release("1.3.0", "app.txt" => "branch\n")
    assert_equal({ "1.3.0" => :blocked }, verdicts)
    # The forward of the hotfix: the release line takes main's line for the colliding file.
    git("switch", "-q", "--detach", "origin/release/1.3.0")
    write("app.txt", "hotfix\n")
    git("commit", "-qam", "forward the hotfix from main")
    point("origin/release/1.3.0", git("rev-parse", "HEAD"))
    git("switch", "-q", "develop")
    assert_equal({ "1.3.0" => :clean }, verdicts, "the branch now carries main's hotfix and merges")
    assert_nil @issues.open_blocker("1.3.0")
  end

  def test_a_fix_clears_the_blocker_and_closes_it
    main_moves("app.txt" => "main\n")
    release("1.3.0", "app.txt" => "branch\n")
    checker.run
    release("1.3.0", "app.txt" => "main\n")
    @issues.calls.clear
    results = checker.run
    refute checker.failed?(results)
    assert_equal :clean, results.first.verdict
    assert_equal [[:clear_blocker, "1.3.0"]], @issues.calls
    assert_equal "closed", @issues.blockers.first["state"]
  end

  def test_only_live_versions_are_checked
    issues = FakeIssues.new(versions: [["1.0.0", "production"], ["1.3.0", "internal"]])
    release("1.0.0", "app.txt" => "conflicting\n")
    main_moves("app.txt" => "main\n")
    release("1.3.0", "n.txt" => "new\n")
    assert_equal ["1.3.0"], verdicts(issues: issues).keys
  end

  def test_a_version_with_no_branch_is_skipped
    @issues = FakeIssues.new(versions: [["1.3.0", "internal"]])
    assert_equal({}, verdicts)
  end

  private

  def write(path, text)
    full = File.join(@dir, path)
    FileUtils.mkdir_p(File.dirname(full))
    File.write(full, text)
  end

  def point(ref, sha)
    git("update-ref", "refs/remotes/#{ref}", sha)
  end

  def git(*args)
    out, err, status = Open3.capture3("git", *args, chdir: @dir)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.force_encoding(Encoding::UTF_8).strip
  end
end
