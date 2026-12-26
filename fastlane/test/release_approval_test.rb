# Table tests for fastlane/release_approval.rb (#1521). Run:
#   ruby fastlane/test/release_approval_test.rb
require "minitest/autorun"
require "open3"
require "yaml"
require_relative "../release_approval"

# Review on #1558, round 22: a base move brings no run for the PR's head, so a stale-base diagnostic must not promise one.
# It keeps the `stale target: the base` prefix the workflow keys its "Rerun its checks" line on.
module NoRerunPromise
  def assert_no_rerun_promise(err)
    assert_match(/^stale target: the base/, err)
    refute_match(/the run for that (base|branch) judges it/, err)
    assert_includes err, "nothing was judged on it"
  end
end
Minitest::Test.include(NoRerunPromise)

# No test waits: a retry whose wait would end after the deadline is not made. A test of the retries passes its own.
ENV["APPROVAL_RETRY_DEADLINE"] = "0"

class ReleaseApprovalTest < Minitest::Test
  BRANCH = "release/1.8.0".freeze
  APP = "release-app".freeze

  def commit(sha, author: "someone", files: [], prs: [], app_pushed: -> { true })
    ReleaseApproval::Commit.new(sha: sha, author: author, files: files, prs: prs, app_pushed: app_pushed)
  end

  def pr(number, base: BRANCH, merged: true, approved: true)
    ReleaseApproval::PullRequest.new(number: number, base_ref: base, merged: merged, approved: approved)
  end

  def refusals(*commits)
    ReleaseApproval.refusals(commits: commits, branch: BRANCH, release_app_slug: APP)
  end

  def test_a_bot_notes_only_commit_is_approvable
    c = commit("a1", author: "github-actions[bot]", files: ["fastlane/release-notes/v1.8.0/en-US.txt", "CHANGELOG.md"])
    assert_equal [], refusals(c)
  end

  def test_the_release_app_bot_is_a_bot_author
    c = commit("a2", author: "#{APP}[bot]", files: ["docs/changelog/1.8.0.md"])
    assert_equal [], refusals(c)
  end

  def test_a_bot_commit_that_touches_code_is_refused_naming_the_file
    c = commit("b1", author: "github-actions[bot]", files: ["fastlane/release-notes/v1.8.0/en-US.txt", "app/src/Main.kt"])
    result = refusals(c)
    assert_equal "b1", result.first[:sha]
    assert_includes result.first[:reason], "app/src/Main.kt"
  end

  # #1587: a commit names its author itself, so "github-actions[bot]" alone proves nothing. Who pushed it is GitHub's record.
  def test_a_bot_notes_commit_the_release_app_did_not_push_is_refused
    notes = ["fastlane/release-notes/v1.8.0/en-US.txt"]
    ["github-actions[bot]", "#{APP}[bot]"].each do |author|
      [-> { false }, nil].each do |app_pushed|
        c = commit("b5", author: author, files: notes, app_pushed: app_pushed)
        assert_equal ["the release App did not push this bot commit to #{BRANCH}"], refusals(c).map { |r| r[:reason] }
        # An approved fix into the branch is judged as a fix, whoever pushed it.
        c.prs = [pr(5)]
        assert_equal [], refusals(c)
      end
    end
    assert_raises(RuntimeError) { refusals(commit("b5", author: "github-actions[bot]", files: notes, app_pushed: -> { raise "gh exited 1" })) }
  end

  def push(sha, login: "#{APP}[bot]", type: "Bot", activity: "push", ref: "refs/heads/#{BRANCH}")
    { "after" => sha, "ref" => ref, "activity_type" => activity, "actor" => { "login" => login, "type" => type } }
  end

  def test_the_first_push_that_brought_a_commit_decides_who_pushed_it
    pushed = ->(*events, slug: APP) { ReleaseApproval.app_pushed?(events, "s1", BRANCH, slug) }
    assert pushed.call(push("s0", login: "ann", type: "User"), push("s1"))
    assert pushed.call(push("s1", activity: "branch_creation"))
    # forward-fix.sh pushes with --force: a second run over a branch that is still there.
    assert pushed.call(push("s0", activity: "branch_creation"), push("s1", activity: "force_push"))
    # A person who restores the merged branch later names the same tip again.
    assert pushed.call(push("s1"), push("s1", login: "ann", type: "User", activity: "branch_creation"))
    refute pushed.call(push("s1", login: "ann", type: "User"), push("s1"))
    refute pushed.call
    # Only the tip of a push is named: a commit below it is not vouched for.
    refute pushed.call(push("s2"))
    refute pushed.call(push("s1", login: "other[bot]"))
    refute pushed.call(push("s1", type: "User"))
    refute pushed.call(push("s1", activity: "pr_merge"))
    refute pushed.call(push("s1", login: "ann", type: "User", activity: "force_push"))
    refute pushed.call(push("s1", ref: "refs/heads/release/1.7.0"))
    refute pushed.call({ "after" => "s1" })
    refute pushed.call(push("s1"), slug: nil)
    refute pushed.call(push("s1", login: "[bot]"), slug: "")
  end

  # #1991: the ledger the notes script writes beside the notes, for the branch's own version and no other dot file.
  def test_a_bot_commit_may_change_the_notes_ledger_of_its_own_version_only
    ledger = ->(path) { refusals(commit("b4", author: "github-actions[bot]", files: ["docs/changelog/1.8.0.md", path])) }
    assert_empty ledger.call("fastlane/release-notes/v1.8.0/.generated")
    %w[v1.7.0/.generated v1.8.0/.generated.sh v1.8.0/x.generated v1.8.0/.other v1.8.0/x/.generated v1x8x0/.generated .generated].each do |other|
      refute_empty ledger.call("fastlane/release-notes/#{other}"), other
    end
  end

  # --- #1990: a release branch is cut from develop, so it carries develop's own commits ------------------------------

  def develop_commit(on_develop: -> { true }, author: "someone", merged: true, approved: true, base: "develop")
    c = commit("d1", author: author, files: ["app/Feature.kt"], prs: [pr(5, base: base, merged: merged, approved: approved)])
    c.on_develop = on_develop
    c
  end

  def test_a_commit_on_develop_through_its_approved_merged_pr_is_approvable_on_a_release_branch
    assert_equal [], refusals(develop_commit)
    # Dependabot's, or the release App's forward and back-merge: the PR decides, not the author.
    assert_equal [], refusals(develop_commit(author: "#{APP}[bot]"))
  end

  def test_a_commit_is_refused_unless_it_is_on_develop_through_an_approved_merged_pr
    { "not on develop" => { on_develop: -> { false } }, "not asked" => { on_develop: nil }, "unapproved" => { approved: false },
      "not merged" => { merged: false },
      "into main" => { base: "main" }, "into another release" => { base: "release/1.7.0" } }.each do |what, change|
      assert_equal ["d1"], refusals(develop_commit(**change)).map { |refusal| refusal[:sha] }, what
    end
  end

  # A PR merged into the branch decides its commit alone, as before: a second one into develop does not replace its approval.
  def test_an_unapproved_fix_into_the_branch_is_not_saved_by_its_pr_into_develop
    c = develop_commit
    c.prs << pr(6, approved: false)
    assert_equal ["the fix PR into #{BRANCH} has no approval"], refusals(c).map { |r| r[:reason] }
  end

  # A hotfix is cut from main: a commit of develop on it would ship what was never released.
  def test_a_commit_on_develop_is_refused_on_a_hotfix_branch
    refused = ReleaseApproval.refusals(commits: [develop_commit], branch: "hotfix/1.8.1", release_app_slug: APP)
    assert_equal ["the PR for this commit did not merge into hotfix/1.8.1"], refused.map { |r| r[:reason] }
  end

  def test_an_unreadable_develop_is_never_an_approval
    assert_raises(RuntimeError) { refusals(develop_commit(on_develop: -> { raise "gh exited 1" })) }
  end

  def test_a_bot_commit_with_no_files_is_refused
    assert_equal ["bot commit changes no files"], refusals(commit("b2", author: "github-actions[bot]")).map { |r| r[:reason] }
  end

  def test_a_bot_commit_on_a_notes_path_of_another_version_is_refused
    c = commit("b3", author: "github-actions[bot]", files: ["fastlane/release-notes/v1.7.0/en-US.txt"])
    refute_empty refusals(c)
  end

  # The release App merges an approved forward with a merge commit of its own: that commit is bot-authored and may
  # change code, and the approved PR is what makes it approvable (the bot notes rule must not reject it first).
  def test_an_approved_forward_merged_by_the_release_app_with_code_is_approvable
    merge = commit("bm", author: APP + "[bot]", files: ["app/Feature.kt"],
                         prs: [pr(1540, base: BRANCH, merged: true, approved: true)])
    assert_equal [], refusals(merge)
  end

  # The same bot commit without an approved PR behind it is still refused: an unreviewed bot commit is not a fix.
  def test_an_unreviewed_release_app_commit_with_code_is_still_refused
    bot = commit("bu", author: APP + "[bot]", files: ["app/Feature.kt"])
    reasons = refusals(bot).map { |r| r[:reason] }
    assert_equal 1, reasons.size
    assert_includes reasons.first, "app/Feature.kt"
  end

  # Completeness still comes first: a merge commit whose file list is cut off is refused whatever its PR says.
  def test_an_incomplete_file_list_is_refused_even_for_an_approved_merged_fix
    merge = commit("bc", author: APP + "[bot]", files: ["app/Feature.kt"],
                         prs: [pr(1541, base: BRANCH, merged: true, approved: true)])
    merge.complete = false
    reasons = refusals(merge).map { |r| r[:reason] }
    assert_equal 1, reasons.size
    assert_includes reasons.first, "incomplete"
  end

  def test_a_fix_merged_into_the_branch_through_an_approved_pr_is_approvable
    c = commit("c1", author: "dev", files: ["app/src/Fix.kt"], prs: [pr(1490)])
    assert_equal [], refusals(c)
  end

  def test_a_fix_merged_without_an_approval_is_refused
    c = commit("c2", author: "dev", files: ["app/src/Fix.kt"], prs: [pr(1491, approved: false)])
    assert_equal "the fix PR into release/1.8.0 has no approval", refusals(c).first[:reason]
  end

  def test_a_fix_whose_pr_went_to_develop_is_refused
    c = commit("c3", author: "dev", prs: [pr(1492, base: "develop")])
    assert_equal "the PR for this commit merged into develop, but the commit is not on develop", refusals(c).first[:reason]
  end

  def test_a_fix_whose_pr_is_still_open_is_refused
    c = commit("c4", author: "dev", prs: [pr(1493, merged: false)])
    refute_empty refusals(c)
  end

  def test_a_commit_with_no_pr_is_refused
    c = commit("c5", author: "dev", files: ["app/src/Stray.kt"])
    assert_equal "no merged PR into release/1.8.0 for this commit", refusals(c).first[:reason]
  end

  def test_an_empty_pr_is_refused
    assert_equal "the PR has no commits", refusals().first[:reason]
  end

  def test_every_refused_commit_is_named_not_only_the_first
    result = refusals(commit("d1", author: "dev"), commit("d2", author: "dev"),
                      commit("d3", author: "github-actions[bot]", files: ["app/x.kt"]))
    assert_equal %w[d1 d2 d3], result.map { |r| r[:sha] }
  end

  def test_one_bad_commit_blocks_an_otherwise_clean_pr
    good = commit("e1", author: "github-actions[bot]", files: ["CHANGELOG.md"])
    fix = commit("e2", author: "dev", prs: [pr(1500)])
    bad = commit("e3", author: "dev")
    refute ReleaseApproval.approvable?(commits: [good, fix, bad], branch: BRANCH, release_app_slug: APP)
    assert ReleaseApproval.approvable?(commits: [good, fix], branch: BRANCH, release_app_slug: APP)
  end

  def test_a_human_author_with_a_notes_file_is_not_a_bot
    c = commit("f1", author: "dev", files: ["CHANGELOG.md"])
    refute_empty refusals(c)
  end

  def test_the_app_bot_is_not_recognised_without_its_slug
    c = commit("f2", author: "#{APP}[bot]", files: ["CHANGELOG.md"])
    refute_empty ReleaseApproval.refusals(commits: [c], branch: BRANCH, release_app_slug: nil)
  end

  GREEN = [{ name: "build", status: "completed", conclusion: "success" },
           { name: "desktop", status: "completed", conclusion: "skipped" }].freeze


  # --- last decisive review per reviewer (CodeRabbit round 1, #1532) -------------------------------

  # A review by login; the owner is a User and CodeRabbit a Bot, as GitHub types them.
  def review(login, state)
    { "user" => { "login" => login, "type" => login == "coderabbitai[bot]" ? "Bot" : "User" }, "state" => state }
  end

  def test_an_approval_that_was_later_overturned_does_not_stand
    refute ReleaseApproval.approval_standing?([review("ann", "APPROVED"), review("ann", "CHANGES_REQUESTED")])
  end

  def test_a_later_comment_does_not_erase_an_approval
    assert ReleaseApproval.approval_standing?([review("ann", "APPROVED"), review("ann", "COMMENTED")])
  end

  def test_a_dismissed_approval_does_not_stand
    refute ReleaseApproval.approval_standing?([review("ann", "APPROVED"), review("ann", "DISMISSED")])
  end

  def test_a_reviewer_who_approves_again_after_a_request_stands
    assert ReleaseApproval.approval_standing?(
      [review("ann", "CHANGES_REQUESTED"), review("ann", "APPROVED")]
    )
  end

  def test_an_approval_by_one_reviewer_stands_when_another_asked_for_changes_last
    assert ReleaseApproval.approval_standing?([review("ann", "APPROVED"), review("bob", "CHANGES_REQUESTED")])
  end

  def test_no_reviews_is_no_approval
    refute ReleaseApproval.approval_standing?([])
    refute ReleaseApproval.approval_standing?([review("ann", "COMMENTED")])
  end

  # --- the CLI: the head judged is the head approved, renames count on both paths, every check page ----------

  NO_SUCH_ENDPOINT = %r{/commits/[^/]+/files(\?|\z)}

  # A fake gh: a path maps to a JSON value; a list (--paginate --slurp) maps to its pages.
  class FakeGh
    attr_reader :calls

    # diffs: the text served to a diff read (Accept: application/vnd.github.diff), by path.
    def initialize(answers, diffs = {})
      # GitHub has no commits/SHA/files endpoint and answers 422 (#1986): a fake that answered it would hide that.
      missing = answers.keys.grep(NO_SUCH_ENDPOINT)
      raise ArgumentError, "GitHub has no such endpoint: #{missing.first}" unless missing.empty?

      @answers = answers
      @diffs = diffs
      @calls = []
    end

    def call(args)
      @calls << args
      path = args.last
      if args.any? { |arg| arg.to_s.include?("application/vnd.github.diff") }
        return @diffs.fetch(path) { raise "no diff for #{path}" }
      end

      value = @answers.fetch(path) { raise "no answer for #{path}" }
      JSON.generate(value)
    end
  end

  REPO = "muviss/app".freeze
  HEAD = ("a" * 40).freeze
  OLD = ("b" * 40).freeze
  BASE_SHA = ("d" * 40).freeze
  # GitHub's answer for a head with no commit statuses: its combined state is "pending" all the same.
  NO_STATUSES = [{ "state" => "pending", "total_count" => 0, "statuses" => [] }].freeze

  def pr_json(head: HEAD, ref: BRANCH, base: "main")
    { "head" => { "sha" => head, "ref" => ref }, "base" => { "ref" => base, "sha" => BASE_SHA } }
  end

  # The commit object, paginated and slurped: one object per page, each carrying its own part of the file list.
  def commit_pages(sha, *file_pages)
    file_pages.map { |files| { "sha" => sha, "files" => files } }
  end

  # Who pushed to a branch, oldest first (#1587).
  def pushes_to(branch)
    "repos/#{REPO}/activity?ref=refs/heads/#{branch}&direction=asc&per_page=100"
  end

  FORWARD_BRANCH = "forward/pr-1534-to-develop".freeze
  RELEASE_FORWARD_BRANCH = "forward/pr-1534-to-release-1.8.0".freeze

  def answers(pr: pr_json, total: nil, commits: [[{ "sha" => "c1", "author" => { "login" => APP + "[bot]" } }]],
              details: { "c1" => { "files" => [{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt" }] } },
              pulls: { "c1" => [[{ "number" => 90, "base" => { "ref" => BRANCH }, "merged_at" => "t" }]] },
              reviews: { 90 => [[review(REPO.split("/").first, "APPROVED")]] },
              checks: [[{ "name" => "build", "status" => "completed", "conclusion" => "success" }]])
    a = {
      "repos/#{REPO}/pulls/7" => pr,
      "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => { "commits" => commits.flatten(1),
                                                      "total_commits" => total || commits.flatten(1).size },
      "repos/#{REPO}/commits/c1?per_page=100" => commit_pages("c1", Array(details["c1"]["files"])),
      "repos/#{REPO}/commits/c1/pulls" => pulls["c1"],
      "repos/#{REPO}/pulls/90/reviews" => reviews[90],
      "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100" => checks.map { |page| { "check_runs" => page } },
      "repos/#{REPO}/commits/#{HEAD}/status?per_page=100" => NO_STATUSES,
      pushes_to(BRANCH) => [[push("c1")]],
    }
    a
  end

  def judge(answers, sha: HEAD)
    gh = FakeGh.new(answers)
    ENV["RELEASE_APP_SLUG"] = APP
    ok = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check("7", sha)
    [ok, gh]
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def test_an_approvable_release_pr_is_approved_on_the_head_judged
    ok, = judge(answers)
    assert_equal true, ok
  end

  # Not approved and not judged: a head that is not the expected one is stale, not a refusal (review on #1558, round 11).
  def test_a_head_other_than_the_one_expected_is_stale_without_judging_its_commits
    ok, gh = judge(answers(pr: pr_json(head: OLD)))
    assert_equal :stale, ok
    refute(gh.calls.any? { |c| c.last.end_with?("/commits") }, "the commits of a moved head are not read")
  end

  # Not approved: an approvable head that moves during the judgement is stale, not a refusal (review on #1558, round 11).
  def test_a_head_that_moves_during_the_judgement_is_not_approved
    gh_answers = answers
    moving = gh_answers.dup
    reads = 0
    moving["repos/#{REPO}/pulls/7"] = -> { reads += 1; reads == 1 ? pr_json : pr_json(head: OLD) }
    gh = FakeGh.new(moving)
    gh.define_singleton_method(:call) do |args|
      value = @answers.fetch(args.last)
      value = value.call if value.is_a?(Proc)
      @calls << args
      JSON.generate(value)
    end
    ENV["RELEASE_APP_SLUG"] = APP
    result = nil
    capture_io { result = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check("7", HEAD) }
    assert_equal :stale, result
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  # Review on #1558, round 29: a release PR refused on its commits is refused before its checks are read, so a failed
  # check read cannot turn the refusal into an unjudged run. With approvable commits the checks stay mandatory.
  def test_a_release_pr_refused_on_its_commits_is_refused_without_reading_its_checks
    a = answers(details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } }, reviews: { 90 => [[]] })
    a.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    ok = gh = nil
    capture_io { ok, gh = judge(a) }
    assert_equal false, ok
    refute(gh.calls.any? { |c| c.last.include?("/check-runs") }, "the checks were read")
  end

  def test_a_release_pr_with_approvable_commits_whose_checks_cannot_be_read_fails_the_judgement
    a = answers
    a.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    error = assert_raises(RuntimeError) { capture_io { judge(a) } }
    assert_match(/no answer for .*check-runs/, error.message)
  end

  # H1 -> H2 -> H1: the head moves to an eligible H2 while H1's evidence is read and is back on H1 at the final read.
  # H1's bot commit changes code and its PR has no approval, so H1 is refused on its own commits, read by the range that
  # ends at H1's sha. H2's commit listing is never read, so H2 cannot authorise H1 (review on #1558, round 21).
  def test_a_head_cycle_back_to_a_refused_head_refuses_it_on_that_heads_commits
    bad_h1 = [[{ "sha" => "c1", "author" => { "login" => APP + "[bot]" } }]]
    h2_listing = [[{ "sha" => "e2", "author" => { "login" => APP + "[bot]" } }]]
    a = answers(commits: bad_h1, details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } },
                reviews: { 90 => [[]] })
    a["repos/#{REPO}/pulls/7/commits"] = h2_listing
    live = HEAD
    heads = []
    a["repos/#{REPO}/pulls/7"] = -> { pr_json(head: live) }
    # The head leaves for H2 once H1's range is read, and comes back to H1 once c1's files are read: both before the
    # final read of the PR. H1's checks are never read: its commits already refuse it (review on #1558, round 29).
    range = a["repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"]
    a["repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"] = -> { live = OLD; heads << live; range }
    files = a["repos/#{REPO}/commits/c1?per_page=100"]
    a["repos/#{REPO}/commits/c1?per_page=100"] = -> { live = HEAD; heads << live; files }
    gh = FakeGh.new(a)
    gh.define_singleton_method(:call) do |args|
      value = @answers.fetch(args.last)
      value = value.call if value.is_a?(Proc)
      @calls << args
      JSON.generate(value)
    end
    ENV["RELEASE_APP_SLUG"] = APP
    result = nil
    _, err = capture_io { result = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check("7", HEAD) }
    assert_equal [OLD, HEAD], heads, "the head went to H2 and back to H1 during the evidence reads"
    assert_equal false, result, "H1, live again at the final read, is refused on its own commits"
    assert_match(/^refused: c1: /, err, "the refusal names H1's unapproved commit")
    refute_match(/head moved/, err, "the head is back on H1 at the final read")
    refute(gh.calls.any? { |c| c.last.end_with?("/pulls/7/commits") }, "the live listing, which H2 can move, is never read")
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def test_the_commit_set_is_read_from_the_judged_head_range_only
    ok, gh = judge(answers)
    assert_equal true, ok
    assert(gh.calls.any? { |c| c.last == "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" }, "the range is keyed on SHAs")
  end

  # The commits endpoint lists at most 250. A range that lists fewer than its total is refused, not judged on
  # the first page: an unapproved commit after the 250th must not go unseen.
  def test_a_commit_set_that_is_truncated_is_refused_as_incomplete
    page = Array.new(250) { |i| { "sha" => "c#{i}", "author" => { "login" => APP + "[bot]" } } }
    ok, = judge(answers(commits: [page], total: 300))
    refute ok
  end

  # Bot commit file listings are read to the end of every page. One page of the commit object carries only part of a
  # large commit's files, so a code file on page two of a 300-file commit must be seen, not skipped.
  def notes_file(i)
    { "filename" => "fastlane/release-notes/v1.8.0/#{i}.txt" }
  end

  def judge_with_file_pages(pages)
    a = answers
    a["repos/#{REPO}/commits/c1?per_page=100"] = commit_pages("c1", *pages)
    judge(a)
  end

  def test_a_code_file_on_page_two_of_a_300_file_bot_commit_is_refused
    page1 = Array.new(300) { |i| notes_file(i) }
    a = answers(pulls: { "c1" => [[]] })
    a["repos/#{REPO}/commits/c1?per_page=100"] = commit_pages("c1", page1, [{ "filename" => "app/Feature.kt" }])
    ok, = judge(a)
    refute ok, "an unreviewed bot commit: no approved PR stands behind it"
  end

  def test_a_bot_commit_whose_every_page_is_notes_is_approved_after_the_first_page_is_full
    page1 = Array.new(300) { |i| notes_file(i) }
    ok, gh = judge_with_file_pages([page1, [notes_file(300)]])
    assert_equal true, ok
    assert(gh.calls.any? { |c| c.last == "repos/#{REPO}/commits/c1?per_page=100" }, "the file listing is paginated")
  end

  # GitHub lists at most 3000 files for one commit. A listing that reaches the cap cannot be known to be whole, so the
  # commit is refused even when every file it shows is notes.
  def test_a_file_listing_that_reaches_the_cap_is_refused_as_incomplete
    pages = Array.new(30) { |p| Array.new(100) { |i| notes_file(p * 100 + i) } }
    ok, = judge_with_file_pages(pages)
    refute ok
  end

  # A page with no file list is not an empty one: the commit is left unjudged, even a person's with an approved fix,
  # whose files decide nothing.
  def test_a_commit_page_without_a_file_list_is_never_approved
    human = [[{ "sha" => "c1", "author" => { "login" => "someone" } }]]
    first = commit_pages("c1", [notes_file(0)]).first
    [[{ "sha" => "c1" }], [first, { "sha" => "c1" }], [{ "sha" => "c1", "files" => nil }]].each do |pages|
      a = answers(commits: human)
      a["repos/#{REPO}/commits/c1?per_page=100"] = pages
      assert_equal :unjudged, verdict_of("7", a), pages.inspect
    end
  end

  def test_the_fake_rejects_the_commit_files_endpoint_that_github_does_not_have
    assert_raises(ArgumentError) { FakeGh.new("repos/#{REPO}/commits/c1/files?per_page=100" => []) }
  end

  def test_a_failing_check_on_a_later_page_refuses_the_release_pr
    page1 = [{ "name" => "build", "status" => "completed", "conclusion" => "success" }] * 30
    page2 = [{ "name" => "desktop", "status" => "completed", "conclusion" => "failure" }]
    ok, = judge(answers(checks: [page1, page2]))
    refute ok
  end

  def test_an_unfinished_check_refuses_even_when_every_commit_is_approvable
    ok, = judge(answers(checks: [[{ "name" => "build", "status" => "in_progress", "conclusion" => nil }]]))
    refute ok
  end

  def test_a_rename_from_code_into_a_notes_path_is_refused
    details = { "c1" => { "files" => [{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt",
                                        "previous_filename" => "app/Feature.kt" }] } }
    ok, = judge(answers(details: details, pulls: { "c1" => [[]] },
                        commits: [[{ "sha" => "c1", "author" => { "login" => APP + "[bot]" } }]]))
    refute ok, "the source of the rename is code, and it leaves the branch"
  end

  def test_a_rename_inside_the_notes_is_approvable
    details = { "c1" => { "files" => [{ "filename" => "fastlane/release-notes/v1.8.0/de-DE.txt",
                                        "previous_filename" => "fastlane/release-notes/v1.8.0/en-US.txt" }] } }
    ok, = judge(answers(details: details))
    assert_equal true, ok
  end

  def test_an_approval_overturned_on_the_fix_pr_is_not_counted
    ok, = judge(answers(reviews: { 90 => [[review("ann", "APPROVED"), review("ann", "CHANGES_REQUESTED")]] },
                        details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } },
                        commits: [[{ "sha" => "c1", "author" => { "login" => "someone" } }]]))
    refute ok
  end

  # The script's exit codes: 0 approvable, 1 refused, 2 usage or a judgement that could not be made.
  def test_a_malformed_argument_exits_two_and_judges_nothing
    script = File.expand_path("../release_approval.rb", __dir__)
    _out, err, status = Open3.capture3("ruby", script, "check", "7", "not-a-sha")
    assert_equal 2, status.exitstatus
    assert_includes err, "usage"
  end


  # --- sync PRs into release/X (#c) ----------------------------------------------------------------

  SYNC_SHA = "1111111111111111111111111111111111111111".freeze
  SYNC_BASE = "2222222222222222222222222222222222222222".freeze

  def sync(overrides = {})
    { number: 1600, head_ref: "sync/main-into-release-1.9.0", base_ref: "release/1.9.0", author: "#{APP}[bot]",
      files: ["docs/adr/0030-staged-releases-internal-beta-production.md"], draft: false, mergeable: true,
      merged: false }.merge(overrides)
  end

  def sync_reasons(pr = sync, checks: GREEN, verify: ->(_sha, _base) { nil })
    ReleaseApproval.sync_refusals(pr: pr, sha: SYNC_SHA, base_sha: SYNC_BASE, checks: checks,
                                  release_app_slug: APP, verify: verify)
  end

  def test_a_sync_the_recomputation_accepts_is_approvable
    assert_equal [], sync_reasons
  end

  def test_the_recomputation_is_given_the_sync_commit_and_the_release_head_it_is_based_on
    seen = []
    sync_reasons(verify: ->(sha, base) { seen << [sha, base]; nil })
    assert_equal [[SYNC_SHA, SYNC_BASE]], seen
  end

  def test_a_sync_the_recomputation_refuses_is_refused_with_its_reason
    reasons = sync_reasons(verify: ->(_sha, _base) { "the merge's tree is not the sync merge of these heads" })
    assert_equal ["the merge's tree is not the sync merge of these heads"], reasons
  end

  def test_a_sync_with_a_red_check_is_refused
    red = GREEN.map { |c| c.merge(conclusion: "failure") }
    assert_equal 1, sync_reasons(checks: red).size
  end

  def test_a_sync_opened_by_someone_else_is_refused
    assert_match(/release App/, sync_reasons(sync(author: "someone")).first)
  end

  def test_a_draft_sync_is_refused
    assert_equal ["the PR is a draft"], sync_reasons(sync(draft: true))
  end

  # Review on #1558, round 32: the draft is checked last on the PR object, as for back-merges and forwards, so a conflict is
  # not hidden behind it.
  def test_a_conflicting_draft_sync_is_refused_for_the_conflict
    assert_equal ["the PR conflicts with its base"], sync_reasons(sync(draft: true, mergeable: false))
  end

  def test_a_sync_into_the_wrong_release_line_is_refused
    assert_match(/not into release\/1\.9\.0/, sync_reasons(sync(base_ref: "release/1.8.0")).first)
  end

  def test_a_branch_that_is_not_a_sync_branch_is_not_judged_as_one
    assert_match(/not a sync branch/, sync_reasons(sync(head_ref: "feature/x")).first)
  end

  def test_a_sync_whose_mergeability_is_unknown_or_conflicting_is_refused
    assert_equal ["mergeability is not known yet"], sync_reasons(sync(mergeable: nil))
    assert_equal ["the PR conflicts with its base"], sync_reasons(sync(mergeable: false))
  end

  # --- back-merges into develop -------------------------------------------------------------------


  def back_merge(overrides = {})
    { number: 1538, head_ref: "back-merge/v1.7.1", base_ref: "develop", author: "#{APP}[bot]",
      files: ["docs/changelog/1.7.1.md", "fastlane/release-notes/v1.7.1/en-US.txt"],
      draft: false, mergeable: true, merged: false }.merge(overrides)
  end

  def back_merge_reasons(pr = back_merge, checks: GREEN)
    ReleaseApproval.back_merge_refusals(pr: pr, checks: checks, release_app_slug: APP)
  end

  def test_a_back_merge_of_only_its_version_notes_is_approvable
    assert_equal [], back_merge_reasons
  end

  def test_a_back_merge_touching_code_is_refused_naming_the_file
    reasons = back_merge_reasons(back_merge(files: ["docs/changelog/1.7.1.md", "fastlane/Fastfile"]))
    assert_equal 1, reasons.size
    assert_includes reasons.first, "fastlane/Fastfile"
  end

  def test_notes_of_another_version_are_not_the_back_merges_notes
    reasons = back_merge_reasons(back_merge(files: ["fastlane/release-notes/v1.8.0/en-US.txt"]))
    assert_includes reasons.first, "v1.8.0"
  end

  def test_a_back_merge_by_a_person_is_refused
    assert_includes back_merge_reasons(back_merge(author: "someone")), "not opened by the release App"
  end

  def test_a_back_merge_into_main_is_refused
    assert_includes back_merge_reasons(back_merge(base_ref: "main")), "not into develop (main)"
  end

  def test_a_conflicting_back_merge_is_refused
    assert_includes back_merge_reasons(back_merge(mergeable: false)), "the PR conflicts with develop"
  end

  def test_a_back_merge_whose_mergeability_is_not_known_is_refused
    assert_includes back_merge_reasons(back_merge(mergeable: nil)), "mergeability is not known yet"
  end

  # Review on #1558, round 23: a pending mergeability is the verdict only when nothing else refuses the PR, so a confirmed
  # reason is never hidden behind it, and the CLI can resolve it on its final read.
  def test_a_pending_mergeability_does_not_hide_a_confirmed_back_merge_refusal
    reasons = back_merge_reasons(back_merge(mergeable: nil, files: ["fastlane/Fastfile"]))
    assert_equal 1, reasons.size
    assert_includes reasons.first, "fastlane/Fastfile"
  end

  def test_a_pending_mergeability_is_the_only_reason_of_an_otherwise_approvable_forward
    assert_equal [ReleaseApproval::PENDING_MERGEABILITY], forward_reasons(forward(mergeable: nil))
    different = FORWARD_PATCH.sub("+another line", "+something else")
    assert_equal ["the forward is not the same change as #1534"], forward_reasons(forward(mergeable: nil), fwd: different)
  end

  # check on a back-merge whose first read has mergeable FIRST and whose final read has FINAL (and HEAD_AFTER as its head,
  # BASE_AFTER as its base commit and REF_AFTER as its base branch). WITH_BASE false calls check without the expected base.
  def check_with_mergeability(first, final, head_after: HEAD, base_after: BASE_SHA, ref_after: "develop", with_base: true)
    answers = back_merge_answers(live_files: [], compared: ["fastlane/release-notes/v1.8.0/en-US.txt"])
    answers["repos/#{REPO}/git/matching-refs/tags/v1.8.0"] = []
    gh = FakeGh.new(answers)
    reads = 0
    runner = lambda do |args|
      if args.last == "repos/#{REPO}/pulls/7"
        reads += 1
        pr = back_merge_pr_json.merge("mergeable" => reads > 1 ? final : first)
        if reads > 1
          pr = pr.merge("head" => pr["head"].merge("sha" => head_after),
                        "base" => pr["base"].merge("sha" => base_after, "ref" => ref_after))
        end
        return JSON.generate(pr)
      end
      gh.call(args)
    end
    ENV["RELEASE_APP_SLUG"] = APP
    result = nil
    _out, err = capture_io do
      cli = ReleaseApproval::Cli.new(repo: REPO, runner: runner)
      result = with_base ? cli.check("7", HEAD, expected_base: "develop", expected_base_sha: BASE_SHA) : cli.check("7", HEAD)
    end
    [result, err]
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def test_a_pending_mergeability_resolved_on_the_final_read_of_the_same_target_is_approvable
    result, err = check_with_mergeability(nil, true)
    assert_equal true, result, err
  end

  def test_a_mergeability_still_pending_on_the_final_read_is_pending_not_a_refusal
    result, err = check_with_mergeability(nil, nil)
    assert_equal :pending, result
    refute_includes err, "refused:"
  end

  def test_a_conflict_confirmed_on_the_final_read_is_a_refusal
    result, err = check_with_mergeability(nil, false)
    assert_equal false, result
    assert_includes err, "refused: the PR conflicts with develop"
  end

  def test_a_pending_mergeability_with_a_head_that_moved_is_stale
    result, _err = check_with_mergeability(nil, true, head_after: OLD)
    assert_equal :stale, result
  end

  # #1542: GitHub answers after a while, and nothing starts a run then, so the judge asks again a few times.
  def test_a_mergeability_computed_after_the_final_read_is_waited_for
    assert_equal [true, [5, 10]], check_waiting([nil, nil, nil, true])
    assert_equal [false, [5]], check_waiting([nil, nil, false])
    assert_equal [:pending, [5, 10, 20]], check_waiting([nil])
    assert_equal [:pending, []], check_waiting([nil], deadline: 0)
  end

  # The guards judge the last read: a head that moves while the judge waits is stale, and is not waited for again.
  def test_a_head_that_moves_while_the_mergeability_is_waited_for_is_stale
    assert_equal [:stale, [5]], check_waiting([nil, nil, nil, true], head_from: 2)
  end

  # Judges a back-merge whose successive reads have MERGEABLE (the last repeating); from read HEAD_FROM the head is another.
  def check_waiting(mergeable, head_from: nil, deadline: Time.now.to_i + 1000)
    gh = FakeGh.new(back_merge_answers(live_files: [], compared: ["fastlane/release-notes/v1.8.0/en-US.txt"])
                      .merge("repos/#{REPO}/git/matching-refs/tags/v1.8.0" => []))
    reads = -1
    runner = lambda do |args|
      next gh.call(args) unless args.last == "repos/#{REPO}/pulls/7"

      reads += 1
      pr = back_merge_pr_json.merge("mergeable" => mergeable.fetch(reads, mergeable.last))
      pr = pr.merge("head" => pr["head"].merge("sha" => OLD)) if head_from && reads >= head_from
      JSON.generate(pr)
    end
    waits = []
    ENV["RELEASE_APP_SLUG"] = APP
    result = nil
    capture_io do
      result = ReleaseApproval::Cli.new(repo: REPO, runner: runner, sleeper: waits.method(:<<), deadline: deadline)
                                   .check("7", HEAD, expected_base: "develop", expected_base_sha: BASE_SHA)
    end
    [result, waits]
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  # Review on #1558, round 24: without the expected base, a pending mergeability is still resolved only on the base the
  # first read judged. A clean answer for another base commit or branch is :stale, never an approval of the judged one.
  def test_a_pending_mergeability_without_the_expected_base_is_stale_when_the_base_moved
    result, err = check_with_mergeability(nil, true, base_after: "e" * 40, with_base: false)
    assert_equal :stale, result, err
    result, err = check_with_mergeability(nil, true, ref_after: "release/9.9.9", with_base: false)
    assert_equal :stale, result, err
  end

  def test_a_pending_mergeability_without_the_expected_base_resolves_on_the_same_base
    result, err = check_with_mergeability(nil, true, with_base: false)
    assert_equal true, result, err
  end

  # #1625: develop moved the note since the merge base, so git applies the back-merge's edit to the new path. The head's own
  # file list names the old path only; the merge's list names the new one.
  NOTE_180 = "docs/changelog/1.8.0.md".freeze
  ARCHIVED = "docs/changelog/archive/1.8.0.md".freeze

  def check_merged(merged: [NOTE_180], change: {}, pr: {}, mergeable: [true])
    gh = FakeGh.new(back_merge_answers(live_files: [], compared: [NOTE_180], merged: merged)
                      .merge("repos/#{REPO}/git/matching-refs/tags/v1.8.0" => []).merge(change))
    reads = -1
    runner = lambda do |args|
      next gh.call(args) unless args.last == "repos/#{REPO}/pulls/7"

      JSON.generate(back_merge_pr_json.merge("mergeable" => mergeable.fetch(reads += 1, mergeable.last)).merge(pr))
    end
    ENV["RELEASE_APP_SLUG"] = APP
    result = nil
    _out, err = capture_io do
      result = ReleaseApproval::Cli.new(repo: REPO, runner: runner, sleeper: ->(_seconds) {}, deadline: Time.now.to_i + 1000)
                                   .check("7", HEAD, expected_base: "develop", expected_base_sha: BASE_SHA)
    end
    [result, err]
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def test_a_back_merge_is_judged_on_what_its_merge_changes_in_develop
    # Known at once, computed on the final read, and computed while the judge waits: none approves without the merge's list.
    [[true], [nil, true], [nil, nil, true]].each do |mergeable|
      result, err = check_merged(mergeable: mergeable)
      assert_equal true, result, err
      result, err = check_merged(merged: [ARCHIVED], mergeable: mergeable)
      assert_equal false, result, mergeable.inspect
      assert_includes err, "refused: merged into develop, the back-merge changes #{ARCHIVED}, which is not release notes for 1.8.0"
    end
    # Nothing left to change (develop already has the notes) is no refusal; a listing at its cap is.
    assert_equal true, check_merged(merged: []).first
    result, err = check_merged(merged: Array.new(ReleaseApproval::COMPARE_FILE_CAP, NOTE_180))
    assert_equal false, result
    assert_includes err, ReleaseApproval::INCOMPLETE_LISTING
  end

  def test_a_file_the_merge_renames_is_judged_on_both_paths
    renamed = { MERGED_FILES => { "files" => [{ "filename" => NOTE_180, "previous_filename" => "app/Feature.kt" }] } }
    result, err = check_merged(change: renamed)
    assert_equal false, result
    assert_includes err, "changes app/Feature.kt"
  end

  # A test merge that is missing, or is not this head merged into develop as it is now, says nothing: withheld, not refused.
  def test_a_back_merge_whose_merge_is_not_known_yet_is_pending
    parents = ->(*shas) { { change: { MERGE_READ => { "parents" => shas.map { |sha| { "sha" => sha } } } } } }
    [{ pr: { "merge_commit_sha" => nil } }, parents.call(BASE_SHA, HEAD), parents.call(DEVELOP_TIP, OLD),
     parents.call(DEVELOP_TIP), parents.call(DEVELOP_TIP, HEAD, OLD)].each do |unknown|
      result, err = check_merged(merged: [ARCHIVED], **unknown)
      assert_equal :pending, result, unknown.inspect
      refute_includes err, "refused:"
    end
  end

  def test_a_merge_that_cannot_be_read_leaves_the_back_merge_unjudged
    fine = back_merge_answers(live_files: [], compared: [NOTE_180]).merge("repos/#{REPO}/git/matching-refs/tags/v1.8.0" => [])
    code = back_merge_answers(live_files: [], compared: ["app/Feature.kt"]).merge("repos/#{REPO}/git/matching-refs/tags/v1.8.0" => [])
    assert_equal :approvable, verdict_of("7", fine)
    assert_read_order("7", [TIP_READ, MERGE_READ, MERGED_FILES].flat_map do |read|
      [["unreadable, nothing refused", fine, {}, read, :unjudged], ["unreadable, already refused", code, {}, read, :refused]]
    end)
  end

  def test_a_draft_back_merge_is_refused
    assert_includes back_merge_reasons(back_merge(draft: true)), "the PR is a draft"
  end

  def test_a_back_merge_with_no_files_is_refused
    assert_includes back_merge_reasons(back_merge(files: [])), "the back-merge changes no files"
  end

  def test_a_failing_check_refuses_a_back_merge
    checks = GREEN + [{ name: "ios", status: "completed", conclusion: "failure" }]
    assert_equal ["check ios is failure"], back_merge_reasons(checks: checks)
  end

  def test_a_check_still_running_refuses_a_back_merge
    checks = GREEN + [{ name: "ios", status: "in_progress", conclusion: nil }]
    assert_equal ["check ios has not finished"], back_merge_reasons(checks: checks)
  end

  def test_no_checks_refuses_a_back_merge
    assert_equal ["no checks have run on the head"], back_merge_reasons(checks: [])
  end

  def test_this_workflows_own_run_is_not_waited_for
    checks = GREEN + [{ name: "approve", status: "in_progress", conclusion: nil }]
    assert_equal [], back_merge_reasons(checks: checks)
  end

  def test_a_branch_that_is_not_a_back_merge_is_refused
    assert_equal ["not a back-merge branch (release/1.7.1)"],
                 back_merge_reasons(back_merge(head_ref: "release/1.7.1"))
  end

  def test_an_unconfigured_release_app_approves_no_back_merge
    reasons = ReleaseApproval.back_merge_refusals(pr: back_merge(author: "release-app[bot]"), checks: GREEN,
                                                  release_app_slug: nil)
    assert_equal ["not opened by the release App"], reasons
  end

  # --- forward PRs ---------------------------------------------------------------------------------

  ORIGINAL_PATCH = <<~PATCH
    diff --git a/fastlane/Fastfile b/fastlane/Fastfile
    index 1111111..2222222 100644
    --- a/fastlane/Fastfile
    +++ b/fastlane/Fastfile
    @@ -10,3 +10,4 @@ module Fastlane
     context before
    -old line
    +new line
    +another line
     context after
  PATCH

  # The same change against another base: other line numbers and another section heading, the same lines around it.
  FORWARD_PATCH = <<~PATCH
    diff --git a/fastlane/Fastfile b/fastlane/Fastfile
    index 3333333..4444444 100644
    --- a/fastlane/Fastfile
    +++ b/fastlane/Fastfile
    @@ -40,3 +41,4 @@ module Elsewhere
     context before
    -old line
    +new line
    +another line
     context after
  PATCH

  # The forward's entry in a file listing: GitHub counts the lines FORWARD_PATCH adds and removes.
  FASTFILE_ENTRY = { "filename" => "fastlane/Fastfile", "additions" => 2, "deletions" => 1 }.freeze

  # The release App's committer, as GitHub resolves its noreply address (release-forward.yml commits with it).
  APP_BOT_ID = 4242
  APP_COMMITTER = { login: "#{APP}[bot]", type: "Bot", id: APP_BOT_ID,
                    email: "#{APP_BOT_ID}+#{APP}[bot]@users.noreply.github.com" }.freeze

  def forward(overrides = {})
    { number: 1535, head_ref: "forward/pr-1534-to-develop", base_ref: "develop", author: "#{APP}[bot]",
      files: ["fastlane/Fastfile"], commit_count: 1, committer: APP_COMMITTER, parent_count: 1, draft: false, mergeable: true,
      merged: false }.merge(overrides)
  end

  # The compare listing's entry for a forward commit, committed by the release App with one parent unless overridden.
  def listed_commit(sha, login: "#{APP}[bot]", type: "Bot", id: APP_BOT_ID,
                    email: "#{APP_BOT_ID}+#{APP}[bot]@users.noreply.github.com", parents: [BASE_SHA])
    { "sha" => sha, "committer" => { "login" => login, "type" => type, "id" => id },
      "commit" => { "committer" => { "email" => email } }, "parents" => parents.map { |p| { "sha" => p } } }
  end

  def original(overrides = {})
    { number: 1534, base_ref: "hotfix/1.7.1", merged: true, trusted: 1, other: 0 }.merge(overrides)
  end

  # The line counts are the ones GitHub would list for fwd, unless the PR's facts give their own.
  def forward_reasons(pr = forward(), orig = original(), fwd: FORWARD_PATCH, orig_patch: ORIGINAL_PATCH, checks: GREEN, entries: {})
    ReleaseApproval.forward_refusals(pr: { line_counts: listed_counts(fwd) }.merge(pr), original: orig, forward_patch: fwd,
                                     original_patch: orig_patch, checks: checks, release_app_slug: APP, entries: entries)
  end

  def listed_counts(patch)
    ReleaseApproval.changed_lines(patch).transform_values { |lines| [lines.grep(/\A\+/).size, lines.grep(/\A-/).size] }
  end

  # #1595: a diff cut inside a file still names it. GitHub's own line counts for the file show that lines are missing.
  def test_a_diff_that_does_not_show_every_changed_line_of_a_file_is_refused
    cut = FORWARD_PATCH.sub("+another line\n context after\n", "")
    whole = { "fastlane/Fastfile" => [2, 1] }
    reason = ["the diff does not show every changed line of fastlane/Fastfile, so it cannot be judged whole"]
    # Both diffs cut at the same place read as the same change, so only the counts tell.
    assert_equal [], forward_reasons(fwd: cut, orig_patch: cut)
    assert_equal reason, forward_reasons(forward(line_counts: whole), fwd: cut, orig_patch: cut)
    assert_equal [], forward_reasons(forward(line_counts: whole))
    [{}, nil, { "fastlane/Fastfile" => [nil, nil] }].each do |unknown|
      assert_equal reason, forward_reasons(forward(line_counts: unknown)), "a listing without counts proves nothing"
    end
  end

  # A removed line that starts with "-- " prints as "--- ", and an added "++ " as "+++ ": they are lines, not headers.
  def test_changed_lines_that_look_like_file_headers_are_counted
    patch = "diff --git a/q.sql b/q.sql\n--- a/q.sql\n+++ b/q.sql\n@@ -1,2 +1,2 @@\n a\n--- old\n+++ new\n"
    assert_nil ReleaseApproval.cut_file(patch, { "q.sql" => [1, 1] })
    assert_equal "q.sql", ReleaseApproval.cut_file(patch, { "q.sql" => [0, 0] })
    assert_nil ReleaseApproval.cut_file(BINARY_PATCH, ReleaseApproval.diff_paths(BINARY_PATCH).to_h { |path| [path, [0, 0]] })
  end

  def test_a_clean_cherry_pick_of_a_merged_fix_is_approvable
    assert_equal [], forward_reasons
  end

  def test_an_empty_forward_is_never_approved
    assert_equal [ReleaseApproval::EMPTY_FORWARD], forward_reasons(forward(files: []))
  end

  # Review on #1558, round 10: the target is checked before the empty return, so a forward on the wrong base is reported as
  # that, not as empty (and so is not commented on as empty). Its empty check still holds on a valid target.
  def test_an_empty_forward_on_the_wrong_base_is_refused_as_the_wrong_base
    reasons = forward_reasons(forward(files: [], base_ref: "main"))
    refute_includes reasons, ReleaseApproval::EMPTY_FORWARD
    assert_equal ["the forward targets main, which is neither develop nor a release branch"], reasons
  end

  def test_an_empty_forward_with_a_mismatched_branch_name_is_refused_as_the_branch_not_empty
    reasons = forward_reasons(forward(files: [], base_ref: "release/1.8.0"))
    refute_includes reasons, ReleaseApproval::EMPTY_FORWARD
    assert_equal ["the forward does not target its branch (release/1.8.0)"], reasons
  end

  def test_a_forward_with_a_different_change_is_refused
    different = FORWARD_PATCH.sub("+another line", "+something else")
    assert_equal ["the forward is not the same change as #1534"], forward_reasons(fwd: different)
  end

  def test_a_forward_whose_original_did_not_merge_into_a_release_is_refused
    assert_equal ["original #1534 is not merged into a release or hotfix branch"],
                 forward_reasons(forward(), original(merged: false))
    assert_equal ["original #1534 is not merged into a release or hotfix branch"],
                 forward_reasons(forward(), original(base_ref: "develop"))
  end

  def test_a_conflicting_forward_is_refused
    assert_equal ["the forward conflicts with develop"], forward_reasons(forward(mergeable: false))
  end

  def test_a_forward_to_the_wrong_target_is_refused
    assert_equal ["the forward does not target its branch (develop)"],
                 forward_reasons(forward(head_ref: "forward/pr-1534-to-release-1.8.0"))
  end

  def test_a_forward_into_a_release_branch_targets_that_branch
    pr = forward(head_ref: "forward/pr-1534-to-release-1.8.0", base_ref: "release/1.8.0")
    assert_equal [], forward_reasons(pr)
  end

  def test_a_forward_by_a_person_is_refused
    assert_equal ["not opened by the release App"], forward_reasons(forward(author: "someone"))
  end

  def test_a_draft_forward_is_refused
    assert_equal ["the PR is a draft"], forward_reasons(forward(draft: true))
  end

  def test_a_failing_check_refuses_a_forward
    checks = GREEN + [{ name: "build", status: "completed", conclusion: "failure" }]
    assert_equal ["check build is failure"], forward_reasons(checks: [{ name: "build", status: "completed", conclusion: "failure" }])
  end

  def test_the_original_number_comes_from_the_branch
    assert_equal 1534, ReleaseApproval.original_number("forward/pr-1534-to-develop")
    assert_nil ReleaseApproval.original_number("back-merge/v1.7.1")
  end

  # --- the diff comparison and the checks ----------------------------------------------------------

  def test_changed_lines_reads_plus_and_minus_inside_hunks_only
    lines = ReleaseApproval.changed_lines(ORIGINAL_PATCH)
    # The index line adds its mode only (round 27), never its blob ids.
    assert_equal({ "fastlane/Fastfile" => ["mode 100644", "-old line", "+new line", "+another line"] }, lines)
  end

  def test_a_content_line_that_starts_with_triple_dash_is_a_change
    patch = "diff --git a/a.txt b/a.txt\n--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n--- was this\n+--- now this\n"
    assert_equal({ "a.txt" => ["--- was this", "+--- now this"] }, ReleaseApproval.changed_lines(patch))
  end

  def test_the_same_change_at_other_line_numbers_is_the_same_change
    assert ReleaseApproval.same_change?(ORIGINAL_PATCH, FORWARD_PATCH)
  end

  # #1608: a file repeats a setting in two sections, and the forward edits the other one. The edits read the same; the
  # unchanged lines around them do not.
  def test_the_same_edit_in_another_section_is_held_for_its_place
    first = "diff --git a/c.yml b/c.yml\n@@ -1,3 +1,3 @@\n debug:\n-  minify: false\n+  minify: true\n   shrink: false\n"
    second = "diff --git a/c.yml b/c.yml\n@@ -5,3 +5,3 @@\n release:\n-  minify: false\n+  minify: true\n   shrink: false\n"
    assert ReleaseApproval.same_edits?(first, second)
    refute ReleaseApproval.same_change?(first, second)
    reasons = forward_reasons(forward(files: ["c.yml"]), fwd: second, orig_patch: first)
    assert_equal 1, reasons.size
    assert_match(/the unchanged lines around them differ/, reasons.first)
  end

  # Two hunks of one file whose places are swapped have the same lines in total: each hunk is compared on its own.
  def test_lines_that_move_from_one_hunk_to_another_are_not_the_same_change
    one = "diff --git a/f b/f\n@@ -1,2 +1,2 @@\n a\n-x\n+y\n@@ -9,2 +9,2 @@\n b\n-x\n+y\n"
    two = "diff --git a/f b/f\n@@ -1,3 +1,3 @@\n a\n-x\n+y\n b\n@@ -9,1 +9,1 @@\n-x\n+y\n"
    assert ReleaseApproval.same_edits?(one, two)
    refute ReleaseApproval.same_change?(one, two)
  end

  # #1601, owner decision: a forward that restores a file its target deleted creates what the original edits, so this judge
  # keeps refusing it.
  def test_a_forward_that_restores_a_file_the_target_deleted_stays_refused
    restored = "diff --git a/fastlane/Fastfile b/fastlane/Fastfile\nnew file mode 100644\nindex 0000000..2222222\n" \
               "--- /dev/null\n+++ b/fastlane/Fastfile\n@@ -0,0 +1,4 @@\n+context before\n+new line\n+another line\n+context after\n"
    assert_equal ["the forward is not the same change as #1534"], forward_reasons(fwd: restored)
  end

  def test_an_empty_patch_is_never_the_same_change
    refute ReleaseApproval.same_change?("", "")
    refute ReleaseApproval.same_change?(ORIGINAL_PATCH, "")
  end

  # CodeRabbit round 1 (#1532, the forward rule): the order of the changes is part of the change, and a file operation
  # or a binary file is a change even with no text hunk.

  def test_a_reordered_forward_is_not_the_same_change
    original = "diff --git a/f.kt b/f.kt\n@@ -1,2 +1,2 @@\n-a\n+validate()\n-b\n+apply()\n"
    reversed = "diff --git a/f.kt b/f.kt\n@@ -1,2 +1,2 @@\n-a\n+apply()\n-b\n+validate()\n"
    refute ReleaseApproval.same_change?(original, reversed)
  end

  def test_a_mode_only_change_is_a_change_on_its_own
    mode = "diff --git a/run.sh b/run.sh\nold mode 100644\nnew mode 100755\n"
    refute ReleaseApproval.same_change?(ORIGINAL_PATCH, mode)
    assert ReleaseApproval.same_change?(mode, mode)
  end

  def test_a_binary_change_with_no_text_hunk_is_compared
    binary = "diff --git a/icon.png b/icon.png\nBinary files a/icon.png and b/icon.png differ\n"
    refute ReleaseApproval.same_change?(ORIGINAL_PATCH, binary)
    assert_equal ["icon.png"], ReleaseApproval.changed_lines(binary).keys
    refute ReleaseApproval.same_change?(binary, binary.sub("and b/icon.png", "and b/other.png"))
  end

  def test_an_extra_file_with_no_text_is_a_different_change
    extra = FORWARD_PATCH + "diff --git a/new.bin b/new.bin\nnew file mode 100644\nBinary files /dev/null and b/new.bin differ\n"
    refute ReleaseApproval.same_change?(ORIGINAL_PATCH, extra)
  end

  def test_the_index_line_is_not_part_of_the_change
    a = "diff --git a/f b/f\nindex 1111111..2222222 100644\n@@ -1 +1 @@\n-x\n+y\n"
    b = "diff --git a/f b/f\nindex 3333333..4444444 100644\n@@ -1 +1 @@\n-x\n+y\n"
    assert ReleaseApproval.same_change?(a, b)
  end

  # Review on #1558, round 27: git writes the same hunk for an edit to a regular file and to a symlink at one path (a
  # symlink's blob is its target); only the index line's mode tells them apart, so the mode is kept and the blob ids are not.
  def test_the_same_edit_to_a_file_of_another_kind_is_not_the_same_change
    regular = "diff --git a/f b/f\nindex 43dd47e..64c5e58 100644\n--- a/f\n+++ b/f\n@@ -1 +1 @@\n-one\n\\ No newline at end of file\n+two\n\\ No newline at end of file\n"
    symlink = regular.sub(" 100644\n", " 120000\n")
    executable = regular.sub(" 100644\n", " 100755\n")
    refute ReleaseApproval.same_change?(regular, symlink)
    refute ReleaseApproval.same_change?(regular, executable)
    assert ReleaseApproval.same_change?(symlink, symlink.sub("43dd47e..64c5e58", "1111111..2222222"))
    assert_equal ["mode 120000", "-one", "\\ No newline at end of file", "+two", "\\ No newline at end of file"],
                 ReleaseApproval.changed_lines(symlink)["f"]
  end

  # Review on #1558, round 28 (reproduced with git 2.50.1): a fix edits line 4 of a six-line file with no final newline, and
  # the target only added that newline. The cherry-pick is clean, but only the original's diff prints the marker, after
  # the unchanged last line. A marker after context is not part of the edit; one after an edited line still is.
  NO_EOL_HUNK = "diff --git a/f b/f\nindex ebf0218..f055472 100644\n--- a/f\n+++ b/f\n@@ -1,6 +1,6 @@\n 1\n 2\n 3\n-old\n+new\n 5\n 6\n".freeze

  def test_a_no_newline_marker_after_unchanged_context_is_not_part_of_the_change
    original = "#{NO_EOL_HUNK}\\ No newline at end of file\n"
    forward = NO_EOL_HUNK.sub("ebf0218..f055472", "55f6eb1..382d718")
    assert ReleaseApproval.same_change?(original, forward)
    assert_equal ["mode 100644", "-old", "+new"], ReleaseApproval.changed_lines(original)["f"]
  end

  def test_a_no_newline_marker_after_an_edited_line_is_still_part_of_the_change
    edited = "diff --git a/f b/f\nindex 1111111..2222222 100644\n@@ -1,2 +1,2 @@\n a\n-old\n+new\n"
    no_eol = "#{edited}\\ No newline at end of file\n"
    refute ReleaseApproval.same_change?(edited, no_eol)
    removed = "diff --git a/f b/f\nindex 1111111..2222222 100644\n@@ -1,2 +1,2 @@\n a\n-old\n\\ No newline at end of file\n+new\n"
    refute ReleaseApproval.same_change?(edited, removed)
  end

  # The empty-forward comment: a failed post is a named failure, never a silent refusal.

  def test_a_failed_empty_forward_comment_is_raised_not_swallowed
    runner = lambda do |args|
      case args
      when ->(a) { a[1] == "--paginate" && a.last.end_with?("/comments") } then "[[]]"
      when ->(a) { a[1] == "-X" } then raise "gh exited 1"
      else raise "no answer for #{args.inspect}"
      end
    end
    cli = ReleaseApproval::Cli.new(repo: "muviss/app", runner: runner)
    assert_raises(ReleaseApproval::CommentFailed) { cli.send(:comment_empty_forward, 9, HEAD) }
  end

  def test_a_back_merge_renamed_from_code_is_refused_through_the_cli
    gh = lambda do |args|
      path = args.last
      answers = {
        "repos/muviss/app/pulls/7" => { "head" => { "sha" => HEAD, "ref" => "back-merge/v1.8.0" },
                                        "base" => { "ref" => "develop", "sha" => BASE_SHA },
                                        "user" => { "login" => "#{APP}[bot]" },
                                        "draft" => false, "mergeable" => true, "merged_at" => nil },
        "repos/muviss/app/compare/#{BASE_SHA}...#{HEAD}" => { "files" => [{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt",
                                                                           "previous_filename" => "app/Feature.kt" }] },
        "repos/muviss/app/commits/#{HEAD}/check-runs?per_page=100" => [{ "check_runs" => GREEN.map(&:dup) }],
        # No tag: the back-merge is not owned by the back-merge workflow, so the judge judges it.
        "repos/muviss/app/git/matching-refs/tags/v1.8.0" => [],
      }
      JSON.generate(answers.fetch(path))
    end
    ENV["RELEASE_APP_SLUG"] = APP
    refute ReleaseApproval::Cli.new(repo: "muviss/app", runner: gh).check("7", HEAD)
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def test_checks_green_refuses_nothing_that_passed_and_names_what_failed
    assert_nil ReleaseApproval.checks_green?(GREEN)
    assert_equal "check x is cancelled",
                 ReleaseApproval.checks_green?([{ name: "x", status: "completed", conclusion: "cancelled" }])
  end

  # --- merges into a release branch (rule c) -------------------------------------------------------

  def test_a_develop_merge_into_a_release_branch_is_refused
    develop_merge = commit("m1", author: "someone", files: ["app/Feature.kt"])
    assert_equal ["no merged PR into release/1.8.0 for this commit"], refusals(develop_merge).map { |r| r[:reason] }
  end

  # --- the forward rule's own gates (CodeRabbit round 2 on #1558) -------------------------------------

  def test_a_forward_of_an_original_nobody_approved_is_refused
    assert_equal ["original #1534 has no standing approval from the owner or CodeRabbit"],
                 forward_reasons(forward(), original(trusted: 0, other: 0))
  end

  def test_a_forward_of_an_original_approved_only_by_someone_else_is_refused
    assert_equal ["original #1534 has no standing approval from the owner or CodeRabbit"],
                 forward_reasons(forward(), original(trusted: 0, other: 1))
    assert_equal ["original #1534 has a standing approval from someone other than the owner or CodeRabbit"],
                 forward_reasons(forward(), original(trusted: 1, other: 1))
  end

  def test_standing_approvals_count_the_owner_and_coderabbit_and_no_one_else
    owner = ->(state, type: "User") { { "user" => { "login" => "muviss", "type" => type }, "state" => state } }
    bot = { "user" => { "login" => "coderabbitai[bot]", "type" => "Bot" }, "state" => "APPROVED" }
    other = { "user" => { "login" => "ann", "type" => "User" }, "state" => "APPROVED" }
    assert_equal [1, 0], ReleaseApproval.standing_approvals([owner.call("APPROVED")], owner: "muviss", author: "x")
    assert_equal [1, 1], ReleaseApproval.standing_approvals([owner.call("APPROVED"), other], owner: "muviss", author: "x")
    assert_equal [1, 0], ReleaseApproval.standing_approvals([bot], owner: "muviss", author: "x")
    # The owner's login as a Bot, and CodeRabbit's login as a User, are neither trusted: both are other approvals.
    assert_equal [0, 1], ReleaseApproval.standing_approvals([owner.call("APPROVED", type: "Bot")], owner: "muviss", author: "x")
    assert_equal [0, 1], ReleaseApproval.standing_approvals([bot.merge("user" => { "login" => "coderabbitai[bot]", "type" => "User" })],
                                                            owner: "muviss", author: "x")
  end

  def test_an_approval_by_the_author_does_not_count_and_the_last_decision_stands
    owner = { "user" => { "login" => "muviss", "type" => "User" }, "state" => "APPROVED" }
    changed = owner.merge("state" => "CHANGES_REQUESTED")
    assert_equal [0, 0], ReleaseApproval.standing_approvals([owner], owner: "muviss", author: "muviss")
    assert_equal [0, 0], ReleaseApproval.standing_approvals([owner, changed], owner: "muviss", author: "x")
  end

  # The original is compared as it lands on the target: forward-fix.sh drops the other versions' notes on a release
  # branch, so the original's notes of v1.7.1 are not part of a forward to release/1.8.0, but they are on develop.

  NOTES_171 = "diff --git a/fastlane/release-notes/v1.7.1/en-US.txt b/fastlane/release-notes/v1.7.1/en-US.txt\n" \
              "@@ -0,0 +1 @@\n+old notes\n".freeze
  NOTES_180 = "diff --git a/fastlane/release-notes/v1.8.0/en-US.txt b/fastlane/release-notes/v1.8.0/en-US.txt\n" \
              "@@ -0,0 +1 @@\n+new notes\n".freeze
  CHANGELOG_171 = "diff --git a/docs/changelog/1.7.1.md b/docs/changelog/1.7.1.md\n@@ -0,0 +1 @@\n+changelog\n".freeze

  def test_a_forward_to_a_release_branch_is_compared_with_the_original_as_it_lands_there
    original_patch = ORIGINAL_PATCH + NOTES_171 + CHANGELOG_171
    to_release = forward(head_ref: "forward/pr-1534-to-release-1.8.0", base_ref: "release/1.8.0")
    assert_equal [], forward_reasons(to_release, original(), orig_patch: original_patch)
    assert_equal ["the forward is not the same change as #1534"],
                 forward_reasons(forward(), original(), orig_patch: original_patch)
  end

  def test_a_forward_that_adds_another_versions_notes_is_still_a_different_change
    to_release = forward(head_ref: "forward/pr-1534-to-release-1.8.0", base_ref: "release/1.8.0")
    assert_equal ["the forward is not the same change as #1534"],
                 forward_reasons(to_release, original(), fwd: FORWARD_PATCH + NOTES_171)
  end

  def test_drop_other_notes_keeps_the_own_version_and_the_code
    patch = ORIGINAL_PATCH + NOTES_171 + NOTES_180 + CHANGELOG_171
    assert_equal ORIGINAL_PATCH + NOTES_180, ReleaseApproval.drop_other_notes(patch, "release/1.8.0")
    assert_equal patch, ReleaseApproval.drop_other_notes(patch, "develop")
  end

  # A binary change names no content: two different images compare equal on their "Binary files" line. Fail closed.

  def test_two_different_binary_contents_at_one_path_are_not_the_same_change
    first = "diff --git a/icon.png b/icon.png\nindex 0001111..0002222 100644\nBinary files a/icon.png and b/icon.png differ\n"
    second = first.sub("0002222", "0003333")
    refute ReleaseApproval.same_change?(first, second)
    refute ReleaseApproval.same_change?(first, first)
  end

  # The file listing is pinned to the judged head, and a listing at the comparison's cap is incomplete.

  def test_a_forward_or_back_merge_whose_listing_is_at_the_cap_is_refused_as_incomplete
    assert_equal [ReleaseApproval::INCOMPLETE_LISTING], forward_reasons(forward(incomplete: true))
    assert_equal [ReleaseApproval::INCOMPLETE_LISTING], back_merge_reasons(back_merge(incomplete: true))
  end

  def test_a_back_merge_whose_pinned_comparison_is_notes_only_is_approvable_whatever_its_live_listing_says
    gh = FakeGh.new(back_merge_answers(live_files: ["app/Feature.kt"], compared: ["fastlane/release-notes/v1.8.0/en-US.txt"]))
    reasons = cli_back_merge_reasons(gh)
    assert_equal [], reasons
    refute(gh.calls.any? { |c| c.last.end_with?("/pulls/7/files") }, "the live file listing is never read")
  end

  def test_a_back_merge_whose_pinned_comparison_touches_code_is_refused_whatever_its_live_listing_says
    gh = FakeGh.new(back_merge_answers(live_files: ["fastlane/release-notes/v1.8.0/en-US.txt"], compared: ["app/Feature.kt"]))
    assert_equal ["the back-merge changes app/Feature.kt, which is not release notes for 1.8.0"], cli_back_merge_reasons(gh)
  end

  def test_a_comparison_listing_300_files_is_incomplete_through_the_cli
    compared = Array.new(ReleaseApproval::COMPARE_FILE_CAP) { |i| "fastlane/release-notes/v1.8.0/#{i}.txt" }
    gh = FakeGh.new(back_merge_answers(live_files: [], compared: compared))
    assert_equal [ReleaseApproval::INCOMPLETE_LISTING], cli_back_merge_reasons(gh)
  end

  # An original that merged without an owner or CodeRabbit approval is refused through the CLI, the workflow's path.

  def test_a_forward_of_an_unapproved_original_is_refused_through_the_cli
    diffs = { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH,
              "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => "" }
    gh = FakeGh.new(forward_answers(reviews: []), diffs)
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    reasons = cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    assert_equal ["original #1534 has no standing approval from the owner or CodeRabbit"], reasons
  end

  # Review on #1558, round 27: the original's approval is judged before its diff is read. A refused original is refused
  # even when its merge and diff cannot be read (a failed read used to exit 2, which keeps the forward's approval), and
  # neither read is made for it.
  def test_an_unapproved_original_is_refused_without_reading_its_diff
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/commits/#{ORIG_MERGE}")
    gh = FakeGh.new(answers_hash, { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH })
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    reasons = cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    assert_equal ["original #1534 has no standing approval from the owner or CodeRabbit"], reasons
    refute(gh.calls.any? { |args| args.last.include?(ORIG_MERGE) }, "the original's merge or diff was read")
  end

  def test_an_original_approved_by_someone_else_is_refused_without_reading_its_diff
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED"), review("stranger", "APPROVED")])
    answers_hash.delete("repos/#{REPO}/commits/#{ORIG_MERGE}")
    gh = FakeGh.new(answers_hash, { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH })
    reasons = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    assert_equal ["original #1534 has a standing approval from someone other than the owner or CodeRabbit"], reasons
    refute(gh.calls.any? { |args| args.last.include?(ORIG_MERGE) }, "the original's merge or diff was read")
  end

  # The other order: a qualifying original whose diff cannot be read still fails the judgement, never passes on an empty diff.
  def test_a_qualifying_original_whose_diff_cannot_be_read_fails_the_judgement
    gh = FakeGh.new(forward_answers(reviews: [review("muviss", "APPROVED")]),
                    { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH })
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    error = assert_raises(RuntimeError) { cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD) }
    assert_match(/no diff for .*#{ORIG_PARENT}\.\.\.#{ORIG_MERGE}/, error.message)
  end

  # Review on #1558, round 28: a refused original is refused before the forward's checks and diff are read, so a failed
  # read of either cannot turn the refusal (which withdraws the approval) into an unjudged run (which keeps it).
  def test_an_unapproved_original_is_refused_without_reading_the_forwards_checks_or_diff
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    gh = FakeGh.new(answers_hash, {})
    reasons = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    assert_equal ["original #1534 has no standing approval from the owner or CodeRabbit"], reasons
    refute(gh.calls.any? { |args| args.last.include?("/check-runs") }, "the forward's checks were read")
    refute(gh.calls.any? { |args| args.any? { |a| a.to_s.include?("application/vnd.github.diff") } }, "a diff was read")
  end

  # The other order: when the original qualifies, a forward whose checks or diff cannot be read still fails the judgement.
  def test_a_qualifying_original_with_an_unreadable_forward_diff_or_checks_fails_the_judgement
    diffs = { "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
    gh = FakeGh.new(forward_answers(reviews: [review("muviss", "APPROVED")]), diffs)
    error = assert_raises(RuntimeError) do
      ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    end
    assert_match(/no diff for .*#{BASE_SHA}\.\.\.#{HEAD}/, error.message)
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    answers_hash.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    gh = FakeGh.new(answers_hash, diffs.merge("repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH))
    error = assert_raises(RuntimeError) do
      ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    end
    assert_match(/no answer for .*check-runs/, error.message)
  end

  # A conflict on the PR read is a confirmed refusal too: it is returned before the original, the checks or a diff is read.
  def test_a_conflicting_forward_is_refused_without_reading_the_original
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    answers_hash.delete("repos/#{REPO}/pulls/1534")
    answers_hash.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    gh = FakeGh.new(answers_hash, {})
    pr = forward_pr_json.merge("mergeable" => false)
    reasons = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).send(:forward_judgement, 1535, pr, APP, HEAD)
    assert_equal ["the forward conflicts with develop"], reasons
    refute(gh.calls.any? { |args| args.last.include?("/pulls/1534") }, "the original was read")
    refute(gh.calls.any? { |args| args.any? { |a| a.to_s.include?("application/vnd.github.diff") } }, "a diff was read")
  end

  # Review on #1558, round 29: one rule for every read the judgement makes. A refusal already confirmed is returned
  # before the next read, which cannot change it; with no refusal established, that read stays mandatory.

  def forward_judgement_of(gh, pr = forward_pr_json)
    ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).send(:forward_judgement, 1535, pr, APP, HEAD)
  end

  def diff_read?(gh)
    gh.calls.any? { |args| args.any? { |a| a.to_s.include?("application/vnd.github.diff") } }
  end

  # The forward's checks before its diff: a red check is refused even when the diff cannot be read.
  def test_a_forward_with_a_red_check_is_refused_without_reading_its_diff
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    red = [{ "name" => "build", "status" => "completed", "conclusion" => "failure" }]
    answers_hash["repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100"] = [{ "check_runs" => red }]
    gh = FakeGh.new(answers_hash, { "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH })
    assert_equal ["check build is failure"], forward_judgement_of(gh)
    forward_diff = gh.calls.any? do |args|
      args.last == "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" && args.any? { |a| a.to_s.include?("application/vnd.github.diff") }
    end
    refute forward_diff, "the forward's diff was read"
  end

  # The original's metadata before its reviews: an original that did not merge into a release or hotfix branch, or that a
  # bot opened, is refused even when its reviews cannot be read.
  def test_an_original_not_merged_into_a_release_branch_is_refused_without_reading_its_reviews
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/pulls/1534/reviews")
    answers_hash["repos/#{REPO}/pulls/1534"] = answers_hash["repos/#{REPO}/pulls/1534"].merge("base" => { "ref" => "develop" })
    gh = FakeGh.new(answers_hash, {})
    assert_equal ["original #1534 is not merged into a release or hotfix branch"], forward_judgement_of(gh)
    refute(gh.calls.any? { |args| args.last.end_with?("/pulls/1534/reviews") }, "the original's reviews were read")
    refute diff_read?(gh), "a diff was read"
  end

  def test_an_original_a_bot_opened_is_refused_without_reading_its_reviews
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/pulls/1534/reviews")
    answers_hash["repos/#{REPO}/pulls/1534"] = answers_hash["repos/#{REPO}/pulls/1534"].merge("user" => { "login" => "renovate[bot]", "type" => "Bot" })
    gh = FakeGh.new(answers_hash, {})
    assert_equal ["original #1534 was opened by a bot, not a person"], forward_judgement_of(gh)
    refute(gh.calls.any? { |args| args.last.end_with?("/pulls/1534/reviews") }, "the original's reviews were read")
  end

  # The other order: an original whose metadata qualifies still needs its reviews read.
  def test_a_qualifying_original_whose_reviews_cannot_be_read_fails_the_judgement
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/pulls/1534/reviews")
    gh = FakeGh.new(answers_hash, {})
    error = assert_raises(RuntimeError) { forward_judgement_of(gh) }
    assert_match(%r{no answer for .*/pulls/1534/reviews}, error.message)
  end

  # The forward's shape on the PR object before the comparison: a draft is refused even when the comparison cannot be read.
  def test_a_draft_forward_is_refused_without_reading_the_comparison
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}")
    gh = FakeGh.new(answers_hash, {})
    assert_equal ["the PR is a draft"], forward_judgement_of(gh, forward_pr_json.merge("draft" => true))
    refute(gh.calls.any? { |args| args.last.include?("/compare/") }, "the comparison was read")
  end

  # The other order: a forward whose shape qualifies still needs its comparison read.
  def test_a_qualifying_forward_whose_comparison_cannot_be_read_fails_the_judgement
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}")
    gh = FakeGh.new(answers_hash, {})
    error = assert_raises(RuntimeError) { forward_judgement_of(gh) }
    assert_match(%r{no answer for .*/compare/}, error.message)
  end

  # The back-merge allow-list before the head's checks: a back-merge that changes code is refused even when its checks
  # cannot be read.
  def test_a_back_merge_that_changes_code_is_refused_without_reading_its_checks
    answers_hash = back_merge_answers(live_files: [], compared: ["fastlane/Fastfile"])
    answers_hash.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    gh = FakeGh.new(answers_hash)
    assert_equal ["the back-merge changes fastlane/Fastfile, which is not release notes for 1.8.0"], cli_back_merge_reasons(gh)
    refute(gh.calls.any? { |args| args.last.include?("/check-runs") }, "the checks were read")
  end

  # The other order: a notes-only back-merge still needs its checks read.
  def test_a_notes_only_back_merge_whose_checks_cannot_be_read_fails_the_judgement
    answers_hash = back_merge_answers(live_files: [], compared: ["fastlane/release-notes/v1.8.0/en-US.txt"])
    answers_hash.delete("repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100")
    gh = FakeGh.new(answers_hash)
    error = assert_raises(RuntimeError) { cli_back_merge_reasons(gh) }
    assert_match(/no answer for .*check-runs/, error.message)
  end

  # The back-merge's shape on the PR object before the comparison: a draft is refused even when the comparison cannot be read.
  def test_a_draft_back_merge_is_refused_without_reading_the_comparison
    answers_hash = back_merge_answers(live_files: [], compared: [])
    answers_hash.delete("repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}")
    gh = FakeGh.new(answers_hash)
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    reasons = cli.send(:back_merge_reasons, 7, back_merge_pr_json.merge("draft" => true), APP, HEAD)
    assert_equal ["the PR is a draft"], reasons
    refute(gh.calls.any? { |args| args.last.include?("/compare/") }, "the comparison was read")
  end

  # The forward rule reads its commit count from the compare: exactly one commit beyond the base commit (the Bash rule holds
  # the same). A second commit that is empty has the same files and diff, so only the count tells them apart (review on
  # #1558, round 9).
  def test_a_forward_with_a_second_empty_commit_is_refused_through_the_judgement
    answers_hash = forward_answers(reviews: [{ "user" => { "login" => "owner" }, "state" => "APPROVED", "body" => "" }])
    answers_hash["repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"] = { "files" => [FASTFILE_ENTRY], "total_commits" => 2 }
    diffs = { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH,
              "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
    gh = FakeGh.new(answers_hash, diffs)
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    reasons = cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
    assert_equal 1, reasons.size
    assert_match(/2 commits ahead of develop, not one/, reasons.first)
  end

  def test_a_forward_with_one_commit_is_not_refused_for_its_count
    assert_equal [], forward_reasons(forward(commit_count: 1))
  end

  # The Bash rule holds a forward commit that is a merge (forward-approve.sh), and so does this one: a merge one commit ahead
  # passes the count, because its second parent is already reachable from the base (review on #1558, round 14).
  MERGE_HEAD = "the forward commit has 2 parents, not one: a person judges it".freeze

  def test_a_forward_whose_commit_is_a_merge_is_refused
    assert_equal [MERGE_HEAD], forward_reasons(forward(parent_count: 2))
    assert_equal ["the forward commit has 0 parents, not one: a person judges it"], forward_reasons(forward(parent_count: 0))
  end

  def test_a_forward_whose_parent_count_is_unknown_is_refused_not_guessed
    assert_equal ["the forward commit has an unknown number of parents, not one: a person judges it"],
                 forward_reasons(forward(parent_count: nil))
  end

  # #1624: the committer is a name the commit gives itself, so who pushed the head is read as well.
  def test_a_forward_the_release_app_did_not_push_is_refused_before_its_original_is_read
    a = forward_answers(reviews: [review("muviss", "APPROVED")])
    by_a_person = push(HEAD, login: "ann", type: "User", ref: "refs/heads/#{FORWARD_BRANCH}")
    [[], [by_a_person], [push(BASE_SHA, ref: "refs/heads/#{FORWARD_BRANCH}")]].each do |events|
      gh = FakeGh.new(a.merge(pushes_to(FORWARD_BRANCH) => [events]))
      assert_equal ["the release App did not push the forward's head to #{FORWARD_BRANCH}: a person judges it"], forward_judgement_of(gh)
      refute(gh.calls.any? { |args| args.last.end_with?("/pulls/1534") })
    end
    unreadable = FakeGh.new(a.reject { |path, _| path == pushes_to(FORWARD_BRANCH) })
    assert_raises(RuntimeError) { forward_judgement_of(unreadable) }
  end

  # Through the judgement: the parents are read from the same listed commit as the committer.
  def forward_judgement_with_listing(commits)
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    answers_hash["repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"]["commits"] = commits
    diffs = { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH,
              "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: FakeGh.new(answers_hash, diffs).method(:call))
    cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
  end

  def test_a_merge_forward_is_refused_through_the_judgement
    assert_equal [MERGE_HEAD], forward_judgement_with_listing([listed_commit(HEAD, parents: [BASE_SHA, ORIG_MERGE])])
  end

  def test_a_single_parent_forward_passes_through_the_judgement
    assert_equal [], forward_judgement_with_listing([listed_commit(HEAD, parents: [BASE_SHA])])
  end

  # A listed commit with no parents field is not guessed to have one.
  def test_a_listed_commit_without_parents_is_refused_through_the_judgement
    commit = listed_commit(HEAD)
    commit.delete("parents")
    assert_equal ["the forward commit has an unknown number of parents, not one: a person judges it"],
                 forward_judgement_with_listing([commit])
  end

  # The judged commit missing from the listing is refused, as the committer check refuses it.
  def test_a_forward_whose_commit_is_not_listed_is_refused_through_the_judgement
    assert_equal ["the forward commit has an unknown number of parents, not one: a person judges it"],
                 forward_judgement_with_listing([listed_commit("b" * 40)])
  end

  # The Bash rule holds a forward commit the release App did not commit (forward-approve.sh), and so does this one: an
  # App-opened forward that a person committed is held for a person, whatever its change (review on #1558, round 12).
  NOT_APP_COMMITTED = "the forward commit was not committed by the release App: a person judges it".freeze

  def test_a_forward_committed_by_a_person_is_refused
    person = { login: "someone", type: "User", id: 77, email: "someone@example.com" }
    assert_equal [NOT_APP_COMMITTED], forward_reasons(forward(committer: person))
  end

  def test_a_forward_whose_committer_is_unknown_is_refused_not_guessed
    assert_equal [NOT_APP_COMMITTED], forward_reasons(forward(committer: nil))
  end

  def test_a_forward_committed_with_another_accounts_address_is_refused
    other_id = APP_COMMITTER.merge(email: "1+#{APP}[bot]@users.noreply.github.com")
    assert_equal [NOT_APP_COMMITTED], forward_reasons(forward(committer: other_id))
    as_user = APP_COMMITTER.merge(type: "User")
    assert_equal [NOT_APP_COMMITTED], forward_reasons(forward(committer: as_user))
    other_bot = APP_COMMITTER.merge(login: "other-app[bot]")
    assert_equal [NOT_APP_COMMITTED], forward_reasons(forward(committer: other_bot))
    # No resolved account id: an address with no id in it is not the App's, even though it matches the empty one.
    no_id = APP_COMMITTER.merge(id: nil, email: "+#{APP}[bot]@users.noreply.github.com")
    assert_equal [NOT_APP_COMMITTED], forward_reasons(forward(committer: no_id))
  end

  def test_an_empty_forward_is_still_named_empty_whatever_its_committer
    assert_equal [ReleaseApproval::EMPTY_FORWARD], forward_reasons(forward(files: [], commit_count: 0, committer: nil))
  end

  # Through the judgement: the committer is read from the compare listing of the judged commit.
  def test_a_person_committed_forward_is_refused_through_the_judgement
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    answers_hash["repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"]["commits"] =
      [listed_commit(HEAD, login: "someone", type: "User", id: 77, email: "someone@example.com")]
    diffs = { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH,
              "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: FakeGh.new(answers_hash, diffs).method(:call))
    assert_equal [NOT_APP_COMMITTED], cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
  end

  def test_an_app_committed_forward_passes_through_the_judgement
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    diffs = { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH,
              "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: FakeGh.new(answers_hash, diffs).method(:call))
    assert_equal [], cli.send(:forward_judgement, 1535, forward_pr_json, APP, HEAD)
  end

  def test_git_branch_names_are_validated_as_git_does
    # `@` alone is a branch git creates (`git branch @`; review on #1558, round 20): only forward_target? refuses it.
    %w[develop release/1.8.0 qa+next feature/a@b x.y @].each { |name| assert ReleaseApproval.git_branch_name?(name), name }
    refute ReleaseApproval.forward_target?("@")
    ["", "-x", "/x", "x/", "x.", "a..b", "a//b", "a@{1}", "a b", "a~1", "a^", "a:b", "a?", "a*", "a[b", "a\\b",
     "a\tb", ".x", "a/.x", "x.lock", "a/x.lock/b"].each { |name| refute ReleaseApproval.git_branch_name?(name), name.inspect }
  end

  def test_a_forward_whose_commit_count_is_unknown_is_refused_not_guessed
    assert_match(/an unknown number of commits/, forward_reasons(forward(commit_count: nil)).first)
  end

  def test_a_forward_with_no_commits_is_the_empty_forward_not_an_approval
    assert_equal [ReleaseApproval::EMPTY_FORWARD], forward_reasons(forward(files: [], commit_count: 0))
  end

  # The eligibility checks that need only the PR's own facts run before the original, the checks and the diff are read: a
  # person's forward is refused without those reads, so a failed original lookup cannot turn the refusal into an exit 2
  # (review on #1558, round 9).
  def test_a_forward_by_a_person_is_refused_before_the_original_checks_or_diff_are_read
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/pulls/1534")
    gh = FakeGh.new(answers_hash)
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    reasons = cli.send(:forward_judgement, 1535, forward_pr_json.merge("user" => { "login" => "a-person" }), APP, HEAD)
    assert_equal ["not opened by the release App"], reasons
    paths = gh.calls.map(&:last)
    refute paths.any? { |path| path.include?("/pulls/1534") }, "the original is not looked up"
    refute paths.any? { |path| path.include?("check-runs") }, "the checks are not read"
    # Not even the listing's compare: the author is on the PR object (review on #1558, round 29).
    assert_equal 0, paths.count { |path| path.include?("/compare/") }, "no compare is read for a refused shape"
  end

  def test_a_forward_that_is_a_draft_is_refused_before_the_original_is_read
    answers_hash = forward_answers(reviews: [])
    answers_hash.delete("repos/#{REPO}/pulls/1534")
    gh = FakeGh.new(answers_hash)
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    reasons = cli.send(:forward_judgement, 1535, forward_pr_json.merge("draft" => true), APP, HEAD)
    assert_equal ["the PR is a draft"], reasons
    refute gh.calls.map(&:last).any? { |path| path.include?("/pulls/1534") }
  end

  # --- A draft is a lifecycle state, not a refusal (review on #1558, round 32) ---------------------------------------------
  #
  # Cli#check on PR NUMBER whose first read is FIRST and whose later reads are FINAL (FIRST when nil), the other reads from
  # ANSWERS and DIFFS. The comparison is removed, so a draft that reads past the PR object would be :unjudged.
  def check_draft(number, answers, first, final = nil, diffs: {})
    answers = answers.reject { |path, _| path.include?("/compare/") }
    gh = FakeGh.new(answers, diffs)
    reads = 0
    runner = lambda do |args|
      if args.last == "repos/#{REPO}/pulls/#{number}"
        reads += 1
        return JSON.generate(reads > 1 && final ? final : first)
      end
      gh.call(args)
    end
    ENV["RELEASE_APP_SLUG"] = APP
    result = nil
    _out, err = capture_io do
      result = ReleaseApproval::Cli.new(repo: REPO, runner: runner).check(number, HEAD, expected_base: first.dig("base", "ref"),
                                                                                        expected_base_sha: BASE_SHA)
    end
    [result, err]
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def back_merge_draft_answers
    back_merge_answers(live_files: [], compared: ["fastlane/release-notes/v1.8.0/en-US.txt"])
      .merge("repos/#{REPO}/git/matching-refs/tags/v1.8.0" => [])
  end

  # The reviewer's case: a PR made a draft during the judgement and ready again by the final read. A draft alone is :draft
  # (exit 7, the clean cleanup), never a refusal that would withdraw the approval its live target stands behind.
  def test_a_forward_read_as_a_draft_and_ready_again_is_a_draft_not_a_refusal
    result, err = check_draft("1535", forward_answers(reviews: []), forward_pr_json.merge("draft" => true), forward_pr_json)
    assert_equal :draft, result, err
    refute_includes err, "refused:"
  end

  def test_a_back_merge_read_as_a_draft_and_ready_again_is_a_draft_not_a_refusal
    result, err = check_draft("7", back_merge_draft_answers, back_merge_pr_json.merge("draft" => true), back_merge_pr_json)
    assert_equal :draft, result, err
    refute_includes err, "refused:"
  end

  # A draft and a refusal the PR object already decides: the refusal stands (exit 1), the draft does not hide it.
  def test_a_conflicting_draft_forward_is_refused_for_the_conflict
    result, err = check_draft("1535", forward_answers(reviews: []), forward_pr_json.merge("draft" => true, "mergeable" => false))
    assert_equal false, result
    assert_includes err, "refused: the forward conflicts with develop"
  end

  def test_a_conflicting_draft_back_merge_is_refused_for_the_conflict
    result, err = check_draft("7", back_merge_draft_answers, back_merge_pr_json.merge("draft" => true, "mergeable" => false))
    assert_equal false, result
    assert_includes err, "refused: the PR conflicts with develop"
  end

  def test_a_draft_forward_on_the_wrong_target_is_refused_for_its_target
    wrong = forward_pr_json.merge("draft" => true, "base" => { "ref" => "release/1.8.0", "sha" => BASE_SHA })
    result, err = check_draft("1535", forward_answers(reviews: []), wrong)
    assert_equal false, result
    assert_includes err, "refused: the forward does not target its branch (release/1.8.0)"
  end

  # A draft whose head moved during the judgement is stale, as an approvable or pending one is: the run for the new head
  # judges it, and nothing is refused.
  def test_a_draft_whose_head_moved_is_stale
    moved = forward_pr_json.merge("head" => forward_pr_json["head"].merge("sha" => OLD))
    result, err = check_draft("1535", forward_answers(reviews: []), forward_pr_json.merge("draft" => true), moved)
    assert_equal :stale, result
    refute_includes err, "refused:"
  end

  # check returns :stale, not a refusal, when the base is not the one the run listed: nothing was judged on that base, so
  # the caller must not clean up an approval for it as a refusal (review on #1558, round 9).
  def test_a_base_that_differs_from_the_listed_one_before_the_judgement_is_stale_and_judges_nothing
    gh = FakeGh.new(answers(pr: pr_json(head: HEAD, ref: BRANCH, base: "develop")))
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    result = nil
    _out, err = capture_io { result = cli.check("7", HEAD, expected_base: "develop", expected_base_sha: OLD) }
    assert_equal :stale, result
    assert_includes err, "stale target"
    refute_includes err, "refused"
    assert_no_rerun_promise(err)
    paths = gh.calls.map(&:last)
    refute paths.any? { |path| path.include?("/compare/") || path.include?("check-runs") }, "nothing is judged on the new base"
  end

  def test_a_base_branch_renamed_before_the_judgement_is_stale
    gh = FakeGh.new(answers(pr: pr_json(head: HEAD, ref: BRANCH, base: "main")))
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    result = nil
    capture_io { result = cli.check("7", HEAD, expected_base: "develop", expected_base_sha: BASE_SHA) }
    assert_equal :stale, result
  end

  def test_a_base_that_moves_during_the_judgement_is_stale_whatever_the_verdict
    reads = 0
    moved = pr_json(head: HEAD, ref: BRANCH, base: "develop").merge("base" => { "ref" => "develop", "sha" => OLD })
    gh = FakeGh.new(answers(pr: pr_json(head: HEAD, ref: BRANCH, base: "develop")))
    runner = lambda do |args|
      if args.last == "repos/#{REPO}/pulls/7"
        reads += 1
        return JSON.generate(moved) if reads > 1
      end
      gh.call(args)
    end
    ENV["RELEASE_APP_SLUG"] = APP
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: runner)
    result = nil
    _out, err = capture_io { result = cli.check("7", HEAD, expected_base: "develop", expected_base_sha: BASE_SHA) }
    assert_equal :stale, result
    assert_includes err, "during the judgement"
    refute_includes err, "refused: the base", "the base move is not reported as a refusal"
    assert_no_rerun_promise(err)
    refute gh.calls.map(&:last).any? { |path| path.end_with?("/comments") }, "no notice is posted on a stale target"
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def cli_back_merge_reasons(gh)
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    ENV["RELEASE_APP_SLUG"] = APP
    cli.send(:back_merge_reasons, 7, back_merge_pr_json, APP, HEAD)
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  # develop's own tip, ahead of the PR's base.sha as GitHub reports it, and the test merge GitHub makes on that tip.
  DEVELOP_TIP = ("7" * 40).freeze
  TEST_MERGE = ("8" * 40).freeze
  TIP_READ = "repos/#{REPO}/git/ref/heads/develop".freeze
  MERGE_READ = "repos/#{REPO}/commits/#{TEST_MERGE}".freeze
  MERGED_FILES = "repos/#{REPO}/compare/#{DEVELOP_TIP}...#{TEST_MERGE}".freeze

  def back_merge_pr_json
    { "head" => { "sha" => HEAD, "ref" => "back-merge/v1.8.0" }, "base" => { "ref" => "develop", "sha" => BASE_SHA },
      "user" => { "login" => "#{APP}[bot]" }, "draft" => false, "mergeable" => true, "merged_at" => nil, "merge_commit_sha" => TEST_MERGE }
  end

  # merged: what the test merge changes in develop, the same files unless develop moved one.
  def back_merge_answers(live_files:, compared:, merged: compared)
    {
      TIP_READ => { "object" => { "sha" => DEVELOP_TIP } },
      MERGE_READ => { "parents" => [{ "sha" => DEVELOP_TIP }, { "sha" => HEAD }] },
      MERGED_FILES => { "files" => merged.map { |f| { "filename" => f } } },
      "repos/#{REPO}/pulls/7" => back_merge_pr_json,
      "repos/#{REPO}/pulls/7/files" => [live_files.map { |f| { "filename" => f } }],
      "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => { "files" => compared.map { |f| { "filename" => f } } },
      "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100" => [{ "check_runs" => GREEN.map(&:dup) }],
      "repos/#{REPO}/commits/#{HEAD}/status?per_page=100" => NO_STATUSES,
    }
  end

  def forward_pr_json
    { "head" => { "sha" => HEAD, "ref" => "forward/pr-1534-to-develop" }, "base" => { "ref" => "develop", "sha" => BASE_SHA },
      "user" => { "login" => "#{APP}[bot]" }, "draft" => false, "mergeable" => true, "merged_at" => nil }
  end

  def forward_answers(reviews:)
    merge = ORIG_MERGE
    parent = ORIG_PARENT
    {
      "repos/#{REPO}/pulls/1535" => forward_pr_json,
      "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => { "files" => [FASTFILE_ENTRY], "total_commits" => 1,
                                                       "commits" => [listed_commit(HEAD)] },
      "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100" => [{ "check_runs" => GREEN.map(&:dup) }],
      "repos/#{REPO}/commits/#{HEAD}/status?per_page=100" => NO_STATUSES,
      "repos/#{REPO}/pulls/1534" => { "number" => 1534, "base" => { "ref" => "hotfix/1.7.1" },
                                      "user" => { "login" => "someone" }, "merged_at" => "t", "merge_commit_sha" => merge },
      "repos/#{REPO}/pulls/1534/reviews" => [reviews],
      pushes_to(FORWARD_BRANCH) => [[push(HEAD, ref: "refs/heads/#{FORWARD_BRANCH}")]],
      "repos/#{REPO}/commits/#{merge}" => { "parents" => [{ "sha" => parent }] },
    }
  end

  # --- renames across versions, and a forward's own approval (CodeRabbit round 3 on #1558) ---------

  CROSS_RENAME = "diff --git a/docs/changelog/1.7.1.md b/docs/changelog/1.8.0.md\nsimilarity index 100%\n" \
                 "rename from docs/changelog/1.7.1.md\nrename to docs/changelog/1.8.0.md\n".freeze
  OWN_RENAME = "diff --git a/fastlane/release-notes/v1.8.0/en-US.txt b/fastlane/release-notes/v1.8.0/en-GB.txt\n" \
               "similarity index 100%\nrename from fastlane/release-notes/v1.8.0/en-US.txt\n" \
               "rename to fastlane/release-notes/v1.8.0/en-GB.txt\n".freeze

  # What forward-fix.sh leaves of CROSS_RENAME on release/1.8.0: the destination as a file of its own, the source untouched.
  KEPT_RENAME = "diff --git a/docs/changelog/1.8.0.md b/docs/changelog/1.8.0.md\nnew file mode 100644\nindex 0000000..1111111\n" \
                "--- /dev/null\n+++ b/docs/changelog/1.8.0.md\n@@ -0,0 +1 @@\n+changelog\n".freeze
  # The other direction: this version's notes become another version's.
  LOST_RENAME = "diff --git a/docs/changelog/1.8.0.md b/docs/changelog/1.7.1.md\nsimilarity index 100%\n" \
                "rename from docs/changelog/1.8.0.md\nrename to docs/changelog/1.7.1.md\n".freeze
  NOTE_ENTRY = ["100644", "blob", "1" * 40].freeze

  def to_release(files)
    forward(head_ref: "forward/pr-1534-to-release-1.8.0", base_ref: "release/1.8.0", files: files)
  end

  def test_a_rename_of_the_releases_notes_into_another_version_is_refused_with_its_reason
    reasons = forward_reasons(to_release(["fastlane/Fastfile"]), original(), orig_patch: ORIGINAL_PATCH + LOST_RENAME)
    assert_equal 1, reasons.size
    assert_match(/renames release notes across versions/, reasons.first)
  end

  # #1593: a rename out of another version's notes is judged by the file at its destination, and the rest line for line.
  def test_a_rename_out_of_another_versions_notes_is_judged_by_its_destination
    note = "docs/changelog/1.8.0.md"
    same = { note => [NOTE_ENTRY, NOTE_ENTRY] }
    both = to_release(["fastlane/Fastfile", note])
    assert_equal [], forward_reasons(both, fwd: FORWARD_PATCH + KEPT_RENAME, orig_patch: ORIGINAL_PATCH + CROSS_RENAME, entries: same)
    assert_equal [], forward_reasons(to_release([note]), fwd: KEPT_RENAME, orig_patch: CROSS_RENAME, entries: same)
    [[NOTE_ENTRY, ["100644", "blob", "2" * 40]], [NOTE_ENTRY, ["100755", "blob", "1" * 40]], [NOTE_ENTRY, nil], [nil, nil], nil].each do |pair|
      assert_equal ["the forward's #{note} is not the file the original renames to that path"],
                   forward_reasons(to_release([note]), fwd: KEPT_RENAME, orig_patch: CROSS_RENAME, entries: { note => pair })
    end
  end

  # Only the destination is judged by its content: everything else the forward does, or leaves out, is still a difference.
  def test_a_kept_destination_hides_no_other_difference
    note = "docs/changelog/1.8.0.md"
    same = { note => [NOTE_ENTRY, NOTE_ENTRY] }
    different = ["the forward is not the same change as #1534"]
    rename = ORIGINAL_PATCH + CROSS_RENAME
    assert_equal different, forward_reasons(to_release([note]), fwd: KEPT_RENAME, orig_patch: rename, entries: same)
    assert_equal different, forward_reasons(to_release(["fastlane/Fastfile", note]), fwd: FORWARD_PATCH + KEPT_RENAME, orig_patch: CROSS_RENAME, entries: same)
    # The forward made the rename itself, so it also deleted the other version's note.
    assert_equal different, forward_reasons(to_release(CROSS_RENAME_FILES), fwd: CROSS_RENAME, orig_patch: CROSS_RENAME, entries: same)
    assert_equal different, forward_reasons(to_release(["fastlane/Fastfile"] + CROSS_RENAME_FILES), fwd: FORWARD_PATCH + CROSS_RENAME, orig_patch: rename, entries: same)
  end

  # The same through the Cli, which reads both trees, one directory at a time, by commit.
  def note_trees(commit, blob, truncated: false)
    trees = "repos/#{REPO}/git/trees"
    docs, changelog = "#{commit[0]}1" * 20, "#{commit[0]}2" * 20
    directory = ->(name, sha) { { "truncated" => false, "tree" => [{ "path" => name, "mode" => "040000", "type" => "tree", "sha" => sha }] } }
    { "#{trees}/#{commit}" => directory.call("docs", docs), "#{trees}/#{docs}" => directory.call("changelog", changelog),
      "#{trees}/#{changelog}" => { "truncated" => truncated, "tree" => [{ "path" => "1.8.0.md", "mode" => "100644", "type" => "blob", "sha" => blob }] } }
  end

  def renamed_forward(blob_on_forward: "1" * 40, truncated: false)
    answers = forward_answers(reviews: [review("muviss", "APPROVED")])
    compared = "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"
    answers[compared] = answers[compared].merge("files" => [{ "filename" => "docs/changelog/1.8.0.md", "additions" => 1, "deletions" => 0 }])
    answers.merge!(note_trees(ORIG_MERGE, "1" * 40), note_trees(HEAD, blob_on_forward, truncated: truncated))
    diffs = { compared => KEPT_RENAME, "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => CROSS_RENAME }
    pr = forward_pr_json.merge("head" => { "sha" => HEAD, "ref" => "forward/pr-1534-to-release-1.8.0" }, "base" => { "ref" => "release/1.8.0", "sha" => BASE_SHA })
    answers[pushes_to(RELEASE_FORWARD_BRANCH)] = [[push(HEAD, ref: "refs/heads/#{RELEASE_FORWARD_BRANCH}")]]
    forward_judgement_of(FakeGh.new(answers, diffs), pr)
  end

  def test_the_cli_compares_the_destination_on_both_trees
    assert_equal [], renamed_forward
    refused = renamed_forward(blob_on_forward: "2" * 40)
    assert_equal ["the forward's docs/changelog/1.8.0.md is not the file the original renames to that path"], refused
    assert_kind_of ReleaseApproval::KeepsVerified, refused.first, "the tree rule can still approve it"
    assert_raises(RuntimeError) { renamed_forward(truncated: true) }
  end

  OWN_RENAME_FILES = ["fastlane/release-notes/v1.8.0/en-US.txt", "fastlane/release-notes/v1.8.0/en-GB.txt"].freeze
  CROSS_RENAME_FILES = ["docs/changelog/1.7.1.md", "docs/changelog/1.8.0.md"].freeze

  def test_a_rename_inside_the_release_version_is_compared_as_any_other_change
    to_release = forward(head_ref: "forward/pr-1534-to-release-1.8.0", base_ref: "release/1.8.0", files: OWN_RENAME_FILES)
    assert_equal [], forward_reasons(to_release, original(), fwd: OWN_RENAME, orig_patch: OWN_RENAME)
    other_change = forward(head_ref: "forward/pr-1534-to-release-1.8.0", base_ref: "release/1.8.0", files: ["fastlane/Fastfile"])
    assert_equal ["the forward is not the same change as #1534"],
                 forward_reasons(other_change, original(), fwd: FORWARD_PATCH, orig_patch: OWN_RENAME)
  end

  def test_a_rename_is_compared_on_develop_where_the_notes_are_kept
    assert_equal [], forward_reasons(forward(files: CROSS_RENAME_FILES), original(), fwd: CROSS_RENAME, orig_patch: CROSS_RENAME)
  end

  # CodeRabbit round 3 on #1558: the target is develop or a release branch, nothing else.

  def test_a_forward_into_a_hotfix_branch_is_refused_before_anything_else
    hotfix = forward(head_ref: "forward/pr-1534-to-hotfix-1.8.0", base_ref: "hotfix/1.8.0")
    assert_equal ["the forward targets hotfix/1.8.0, which is neither develop nor a release branch"], forward_reasons(hotfix)
  end

  def test_only_develop_and_x_y_z_release_branches_are_forward_targets
    assert ReleaseApproval.forward_target?("develop")
    assert ReleaseApproval.forward_target?("release/1.8.0")
    refute ReleaseApproval.forward_target?("hotfix/1.8.0")
    refute ReleaseApproval.forward_target?("release/1.8")
    refute ReleaseApproval.forward_target?("main")
  end

  # CodeRabbit round 3 on #1558: a bot-opened fix is not a person's fix, through either path.

  def test_an_original_opened_by_a_bot_is_refused_and_a_person_s_is_not
    assert_equal ["original #1534 was opened by a bot, not a person"], forward_reasons(forward(), original(bot: true))
    assert_equal [], forward_reasons(forward(), original(bot: false))
  end

  # #1590: GitHub gives a null user for a deleted account. Unknown, it could be a bot, or the approver of its own fix.
  def test_an_original_whose_author_is_unknown_is_refused
    answers_hash = forward_answers(reviews: [review("muviss", "APPROVED")])
    answers_hash["repos/#{REPO}/pulls/1534"] = answers_hash["repos/#{REPO}/pulls/1534"].merge("user" => nil)
    assert_equal ["the author of original #1534 is not known"], forward_judgement_of(FakeGh.new(answers_hash))
  end

  def test_a_bot_author_is_recognised_by_type_or_login
    assert ReleaseApproval.bot_author?("dependabot[bot]", "Bot")
    assert ReleaseApproval.bot_author?("dependabot[bot]", nil)
    assert ReleaseApproval.bot_author?("renovate-bot", "Bot")
    refute ReleaseApproval.bot_author?("someone", "User")
  end

  # Restored at the owner's decision: a bot-opened PR into a release branch that carries a standing approval is a merged
  # fix, as on the base branch. The narrowing that refused it is reverted.
  def test_an_approved_bot_opened_merged_pr_is_a_merged_fix_into_a_release_branch
    bot_fix = commit("m3", author: "someone", files: ["app/Feature.kt"],
                           prs: [ReleaseApproval::PullRequest.new(number: 1540, base_ref: BRANCH, merged: true, approved: true)])
    assert_equal [], refusals(bot_fix).map { |r| r[:reason] }
  end

  def test_an_unapproved_merged_pr_is_still_not_a_fix_into_a_release_branch
    fix = commit("m4", author: "someone", files: ["app/Feature.kt"],
                       prs: [ReleaseApproval::PullRequest.new(number: 1541, base_ref: BRANCH, merged: true, approved: false)])
    assert_equal ["the fix PR into release/1.8.0 has no approval"], refusals(fix).map { |r| r[:reason] }
  end

  # Review on #1558, round 10: an associated forward whose App-exception read fails must not abort a commit that an
  # independently approved fix already qualifies, in either order. The read's error is raised only when nothing qualifies.
  def failing_forward(number)
    ReleaseApproval::PullRequest.new(number: number, base_ref: BRANCH, merged: true, approved: false,
                                     app_forward: -> { raise "compare read failed" })
  end

  def approved_fix(number)
    ReleaseApproval::PullRequest.new(number: number, base_ref: BRANCH, merged: true, approved: true)
  end

  def test_a_failed_forward_read_does_not_stop_an_approved_fix_listed_after_it
    c = commit("r1", files: ["app/Feature.kt"], prs: [failing_forward(1601), approved_fix(1602)])
    assert_equal [], refusals(c).map { |r| r[:reason] }
  end

  def test_a_failed_forward_read_does_not_stop_an_approved_fix_listed_before_it
    c = commit("r2", files: ["app/Feature.kt"], prs: [approved_fix(1602), failing_forward(1601)])
    assert_equal [], refusals(c).map { |r| r[:reason] }
  end

  def test_a_failed_forward_read_with_nothing_else_qualifying_raises_rather_than_refusing
    c = commit("r3", files: ["app/Feature.kt"], prs: [failing_forward(1601)])
    error = assert_raises(RuntimeError) { refusals(c) }
    assert_equal "compare read failed", error.message
  end

  def test_a_failed_forward_read_after_an_unapproved_fix_still_raises_rather_than_refusing
    unapproved = ReleaseApproval::PullRequest.new(number: 1603, base_ref: BRANCH, merged: true, approved: false)
    c = commit("r4", files: ["app/Feature.kt"], prs: [unapproved, failing_forward(1601)])
    assert_raises(RuntimeError) { refusals(c) }
  end

  # Review on #1558, round 11: a release-App commit that changes only notes qualifies under the bot notes rule, so a failed
  # read of an associated forward does not turn it into a failed judgement. A code-changing bot commit still raises.
  def test_a_bot_notes_commit_qualifies_although_its_forward_cannot_be_read
    c = commit("r6", author: "#{APP}[bot]", files: ["CHANGELOG.md"], prs: [failing_forward(1601)])
    assert_equal [], refusals(c).map { |r| r[:reason] }
  end

  def test_a_bot_commit_that_changes_code_still_raises_when_its_forward_cannot_be_read
    c = commit("r7", author: "#{APP}[bot]", files: ["CHANGELOG.md", "app/Feature.kt"], prs: [failing_forward(1601)])
    assert_raises(RuntimeError) { refusals(c) }
  end

  def test_an_app_forward_is_not_read_when_an_approved_fix_already_qualifies
    read = false
    probe = ReleaseApproval::PullRequest.new(number: 1604, base_ref: BRANCH, merged: true, approved: false,
                                             app_forward: -> { read = true; false })
    c = commit("r5", files: ["app/Feature.kt"], prs: [approved_fix(1602), probe])
    assert_equal [], refusals(c).map { |r| r[:reason] }
    refute read, "the App forward read ran although an approved fix already qualified"
  end

  # CodeRabbit round 3 on #1558: a CRLF is content, and only the LF that ends a line is a separator.

  def test_a_crlf_line_is_not_the_same_change_as_its_lf_line
    lf = "diff --git a/run.sh b/run.sh\n@@ -0,0 +1 @@\n+#!/bin/sh\n"
    crlf = "diff --git a/run.sh b/run.sh\n@@ -0,0 +1 @@\n+#!/bin/sh\r\n"
    refute ReleaseApproval.same_change?(lf, crlf)
    assert_equal ["+#!/bin/sh\r"], ReleaseApproval.changed_lines(crlf)["run.sh"]
  end

  # A diff that does not show every file the forward changes is truncated, and is not judged as the whole change.

  def test_a_diff_that_does_not_show_every_file_the_forward_changes_is_refused
    files = ["fastlane/Fastfile", "app/Other.kt"]
    assert_equal ["the diff does not show app/Other.kt, so it cannot be judged whole"],
                 forward_reasons(forward(files: files), fwd: FORWARD_PATCH)
  end

  def test_the_raw_diff_is_bytes_so_a_non_utf8_byte_does_not_raise
    cli = ReleaseApproval::Cli.new(repo: "muviss/app", runner: ->(_args) { "+\xFF\n".dup.force_encoding("UTF-8") })
    assert_equal Encoding::BINARY, cli.send(:raw, "repos/muviss/app/compare/a...b").encoding
  end

  # Git prints docs/café.md either as the raw bytes or C-quoted with octal escapes (core.quotepath). The API names the
  # file in UTF-8. All three must agree on the path, or a valid forward is refused as omitting its own file.
  CAFE_UNQUOTED = FORWARD_PATCH.gsub("fastlane/Fastfile") { "docs/café.md" }
  CAFE_QUOTED = FORWARD_PATCH.gsub("a/fastlane/Fastfile") { '"a/docs/caf\303\251.md"' }
                             .gsub("b/fastlane/Fastfile") { '"b/docs/caf\303\251.md"' }

  def test_a_quoted_and_an_unquoted_non_ascii_header_name_the_same_bytes
    want = "docs/café.md".b
    assert_includes ReleaseApproval.diff_paths(CAFE_UNQUOTED), want
    assert_includes ReleaseApproval.diff_paths(CAFE_QUOTED), want
  end

  def test_a_quoted_header_decodes_its_escapes
    patch = %(diff --git "a/say \\"hi\\"\\t.md" "b/say \\"hi\\"\\t.md"\n)
    assert_equal ["say \"hi\"\t.md".b], ReleaseApproval.diff_paths(patch).to_a
  end

  # The original names the file unquoted, the forward quoted: the same file, so the same change.
  def test_a_forward_whose_diff_shows_a_quoted_non_ascii_file_is_not_refused_as_omitted
    assert_equal [], forward_reasons(forward(files: ["docs/café.md"]), fwd: CAFE_QUOTED, orig_patch: CAFE_UNQUOTED)
  end

  def test_a_quoted_forward_still_refuses_a_file_its_diff_omits
    assert_equal ["the diff does not show app/Other.kt, so it cannot be judged whole"],
                 forward_reasons(forward(files: ["docs/café.md", "app/Other.kt"]), fwd: CAFE_QUOTED)
  end

  # The approver App's own approval of a forward into release/*: the narrow exception, through the CLI path a release
  # PR is judged on. Every other approval stays refused.

  APPROVER = "muviss-approver[bot]".freeze
  FWD_HEAD = ("f" * 40).freeze
  FWD_BASE = ("9" * 40).freeze
  ORIG_MERGE = ("e" * 40).freeze
  ORIG_PARENT = ("c" * 40).freeze

  def approver_review(state, commit, login: APPROVER, type: "Bot")
    { "user" => { "login" => login, "type" => type }, "state" => state, "commit_id" => commit }
  end

  def release_judgement_answers(approver_reviews:, original_reviews: [review("muviss", "APPROVED")],
                                original_author: { "login" => "someone", "type" => "User" })
    forward_pr = { "number" => 1535, "head" => { "ref" => "forward/pr-1534-to-release-1.8.0", "sha" => FWD_HEAD, "repo" => { "full_name" => REPO } },
                   "base" => { "ref" => "release/1.8.0", "sha" => FWD_BASE }, "user" => { "login" => "#{APP}[bot]" },
                   "draft" => false, "merged_at" => "t" }
    {
      "repos/#{REPO}/pulls/9" => { "head" => { "sha" => HEAD, "ref" => "release/1.8.0" },
                                   "base" => { "ref" => "main", "sha" => BASE_SHA }, "user" => { "login" => "someone" },
                                   "draft" => false, "mergeable" => true, "merged_at" => nil },
      "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => { "commits" => [{ "sha" => "c1", "author" => { "login" => "#{APP}[bot]" } }],
                                                         "total_commits" => 1 },
      "repos/#{REPO}/commits/c1?per_page=100" => commit_pages("c1", [{ "filename" => "fastlane/Fastfile" }]),
      "repos/#{REPO}/commits/c1/pulls" => [[forward_pr]],
      "repos/#{REPO}/pulls/1535/reviews" => [approver_reviews],
      "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100" => [{ "check_runs" => GREEN.map(&:dup) }],
      "repos/#{REPO}/commits/#{HEAD}/status?per_page=100" => NO_STATUSES,
      "repos/#{REPO}/commits/#{FWD_HEAD}/check-runs?per_page=100" => [{ "check_runs" => GREEN.map(&:dup) }],
      "repos/#{REPO}/commits/#{FWD_HEAD}/status?per_page=100" => NO_STATUSES,
      "repos/#{REPO}/compare/#{FWD_BASE}...#{FWD_HEAD}" => { "files" => [FASTFILE_ENTRY], "total_commits" => 1,
                                                         "commits" => [listed_commit(FWD_HEAD)] },
      "repos/#{REPO}/pulls/1534" => { "number" => 1534, "base" => { "ref" => "hotfix/1.7.1" }, "user" => original_author,
                                      "merged_at" => "t", "merge_commit_sha" => ORIG_MERGE },
      "repos/#{REPO}/pulls/1534/reviews" => [original_reviews],
      pushes_to(RELEASE_FORWARD_BRANCH) => [[push(FWD_HEAD, ref: "refs/heads/#{RELEASE_FORWARD_BRANCH}")]],
      "repos/#{REPO}/commits/#{ORIG_MERGE}" => { "parents" => [{ "sha" => ORIG_PARENT }] },
    }
  end

  def release_judgement_diffs
    { "repos/#{REPO}/compare/#{FWD_BASE}...#{FWD_HEAD}" => FORWARD_PATCH,
      "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
  end

  # tree: what the tree rule answers when it is asked, or nil when it must not be asked.
  def release_judged?(answers, diffs: release_judgement_diffs, approver: APPROVER, tree: nil)
    gh = FakeGh.new(answers, diffs)
    ENV["RELEASE_APP_SLUG"] = APP
    ENV["APPROVER_LOGIN"] = approver
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call))
    cli.define_singleton_method(:tree_refusals) { |*_args| tree || raise("the tree rule was asked") }
    cli.check("9", HEAD)
  ensure
    ENV.delete("RELEASE_APP_SLUG")
    ENV.delete("APPROVER_LOGIN")
  end

  def test_the_approver_apps_approval_on_a_clean_forward_head_counts_for_the_release_rule
    assert_equal true, release_judged?(release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)]))
  end

  # #1608: forward-auto.yml merges a clean forward this judge's patch rule cannot confirm. Its release PR counts it only when
  # the tree rule says so again, and only for the change: the tree rule is never asked about an original nobody approved.
  def test_a_merged_forward_the_patch_rule_refuses_counts_on_its_tree
    answers = release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)])
    moved = release_judgement_diffs.merge("repos/#{REPO}/compare/#{FWD_BASE}...#{FWD_HEAD}" => FORWARD_PATCH.sub("context before", "other context"))
    binary = release_judgement_diffs.merge("repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => BINARY_PATCH)
    [moved, binary].each do |diffs|
      assert_equal true, release_judged?(answers, diffs: diffs, tree: [])
      capture_io { assert_equal false, release_judged?(answers, diffs: diffs, tree: ["differs"]) }
    end
    unapproved = release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)], original_reviews: [])
    capture_io { assert_equal false, release_judged?(unapproved, diffs: moved) }
  end

  # An open forward is not approved on its tree here: forward-auto.yml does that. This judge holds it.
  # #1626, owner decision (2026-12-25): a refusal that disagrees with the tree rule about the change, or that only waits for a
  # check, leaves forward-auto.yml's approval standing. A withdrawn original approval and a red check do not, whatever else is
  # still running: a red check beside an unfinished one is red.
  def test_only_the_change_or_an_unfinished_check_keeps_a_tree_verified_approval
    approved = forward_answers(reviews: [review("muviss", "APPROVED")])
    forward_diff = "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"
    original_diff = "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}"
    diffs = { forward_diff => FORWARD_PATCH, original_diff => ORIGINAL_PATCH }
    moved = diffs.merge(forward_diff => FORWARD_PATCH.sub("context before", "other context"))
    checks = "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100"
    withdrawn = forward_answers(reviews: [review("muviss", "APPROVED"), review("muviss", "DISMISSED")])
    running = { "name" => "ios", "status" => "queued", "conclusion" => nil }
    cancelled = { "id" => 88, "name" => "ios", "status" => "completed", "conclusion" => "cancelled", "app" => { "slug" => "github-actions" } }
    job = "repos/#{REPO}/actions/jobs/88"
    with_checks = ->(*runs) { approved.merge(checks => [{ "check_runs" => runs }]) }
    never_ran = with_checks.call(cancelled).merge(job => { "runner_id" => 0, "runner_name" => "", "steps" => [] })
    rows = [
      ["other context", approved, moved, :refused_keep_verified],
      ["another edit", approved, diffs.merge(forward_diff => FORWARD_PATCH.sub("+new line", "+newer line")), :refused_keep_verified],
      ["a binary change", approved, diffs.merge(original_diff => BINARY_PATCH), :refused_keep_verified],
      ["an unfinished check", with_checks.call(running), diffs, :refused_keep_verified],
      ["no check yet", with_checks.call, diffs, :refused_keep_verified],
      ["a pending status", approved.merge(STATUS_READ => statuses("ci/x" => "pending")), diffs, :refused_keep_verified],
      ["a red check beside an unfinished one", with_checks.call(running, *RED_CHECK), diffs, :refused],
      ["a red status beside an unfinished check", with_checks.call(running).merge(STATUS_READ => statuses("a" => "pending", "b" => "error")), diffs, :refused],
      ["an unfinished check, the original's approval withdrawn", withdrawn.merge(checks => [{ "check_runs" => [running] }]), diffs, :refused],
      ["a job cancelled before it got a runner", never_ran, diffs, :refused_keep_verified],
      ["a job cancelled on its runner", never_ran.merge(job => { "runner_id" => 9, "steps" => [{ "name" => "Set up job" }] }), diffs, :refused],
      ["a cancelled job whose record does not say", never_ran.merge(job => {}), diffs, :refused],
      ["a cancelled job that cannot be read", with_checks.call(cancelled), diffs, :unjudged],
      ["a cancelled check of another app", with_checks.call(cancelled.merge("app" => { "slug" => "other" })), diffs, :refused],
      ["an unreadable cancelled job beside a red check", with_checks.call(cancelled, *RED_CHECK), diffs, :refused],
      # The change is refused in each of these too, but the other reason is what decides.
      ["the original's approval withdrawn", withdrawn, moved, :refused],
      ["a red check", approved.merge(checks => [{ "check_runs" => RED_CHECK }]), moved, :refused],
      ["a red status", approved.merge(STATUS_READ => statuses("ci/x" => "failure")), moved, :refused],
      ["an empty forward", approved.merge(forward_diff => approved[forward_diff].merge("files" => []),
                                          "repos/#{REPO}/issues/1535/comments" => [[]]), moved, :refused],
    ]
    failures = rows.filter_map do |what, answers, patches, expected|
      got = verdict_of("1535", answers, patches)
      "#{what}: #{got}, not #{expected}" unless got == expected
    end
    assert_empty failures
  end

  def test_an_open_forward_is_never_judged_on_its_tree
    answers = forward_answers(reviews: [review("muviss", "APPROVED")])
    diffs = { "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => FORWARD_PATCH.sub("context before", "other context"),
              "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}" => ORIGINAL_PATCH }
    assert_equal :refused_keep_verified, verdict_of("1535", answers, diffs)
  end

  def test_an_approval_on_an_older_forward_head_does_not_count
    refute release_judged?(release_judgement_answers(approver_reviews: [approver_review("APPROVED", OLD)]))
  end

  def test_a_dismissed_approver_approval_does_not_count
    reviews = [approver_review("APPROVED", FWD_HEAD), approver_review("DISMISSED", FWD_HEAD)]
    refute release_judged?(release_judgement_answers(approver_reviews: reviews))
  end

  def test_another_bots_approval_on_the_forward_does_not_count
    other = approver_review("APPROVED", FWD_HEAD, login: "dependabot[bot]")
    refute release_judged?(release_judgement_answers(approver_reviews: [other]))
    as_user = approver_review("APPROVED", FWD_HEAD, type: "User")
    refute release_judged?(release_judgement_answers(approver_reviews: [as_user]))
  end

  def test_no_approver_identity_configured_counts_no_forward_approval
    refute release_judged?(release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)]), approver: "")
  end

  def test_a_forward_of_a_fix_a_bot_opened_does_not_count_even_with_the_owners_approval
    answers = release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)],
                                        original_author: { "login" => "dependabot[bot]", "type" => "Bot" })
    refute release_judged?(answers)
  end

  def test_a_forward_whose_original_is_not_owner_approved_does_not_count
    answers = release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)], original_reviews: [])
    refute release_judged?(answers)
  end

  def test_a_merge_of_an_approved_forward_into_the_release_branch_is_approvable
    forwarded = commit("m2", author: "someone", files: ["fastlane/Fastfile"],
                             prs: [pr(1535, base: BRANCH, merged: true, approved: true)])
    assert_equal [], refusals(forwarded)
  end

  # --- The read order, read by read (ReleaseApproval, "The read order"; review on #1558, rounds 28 to 30) -------------
  #
  # One table per judge, through Cli#check, the workflow's path. Each row makes ONE read fail. Where the reads made before
  # it already decide a refusal, the verdict is :refused (exit 1, whose cleanup withdraws the approval); where nothing
  # refuses, the same failed read leaves the PR :unjudged (exit 2). Every fallible read of each judge has both rows.

  # :approvable (exit 0), :refused (exit 1), :unjudged (a raise: exit 2), or what else check returned.
  def verdict_of(number, answers, diffs = {}, approver: nil)
    gh = FakeGh.new(answers, diffs)
    ENV["RELEASE_APP_SLUG"] = APP
    ENV["APPROVER_LOGIN"] = approver if approver
    ok = nil
    capture_io { ok = ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check(number, HEAD) }
    { true => :approvable, false => :refused }.fetch(ok, ok)
  rescue StandardError
    :unjudged
  ensure
    ENV.delete("RELEASE_APP_SLUG")
    ENV.delete("APPROVER_LOGIN")
  end

  # Runs a table: each row is [what, answers, diffs, the read that fails, the expected verdict]. The read is removed from
  # the answers (a JSON read) or the diffs (a diff read), which makes FakeGh raise as a failed gh call does. A read given as
  # [:diff, path] is the diff read of a path whose JSON read stays. Every row runs, and the failures are reported together.
  def assert_read_order(number, rows, approver: nil)
    failures = rows.filter_map do |what, answers, diffs, read, expected|
      answers = answers.dup
      diffs = diffs.dup
      removed = read.is_a?(Array) ? diffs.delete(read.last) : (answers.delete(read) || diffs.delete(read))
      next "#{what}: the read #{read} is not in the fixture" unless removed

      got = verdict_of(number, answers, diffs, approver: approver)
      "#{what}: #{got}, not #{expected}" unless got == expected
    end
    assert_empty failures
  end

  STATUS_READ = "repos/#{REPO}/commits/#{HEAD}/status?per_page=100".freeze
  RED_CHECK = [{ "name" => "build", "status" => "completed", "conclusion" => "failure" }].freeze

  def statuses(contexts)
    [{ "state" => "pending", "statuses" => contexts.map { |context, state| { "context" => context, "state" => state } } }]
  end

  # #1586: every context must be success, on every page; no context at all holds nothing, and a status never stands in for
  # the check runs.
  def test_a_commit_status_that_is_not_success_refuses_the_head
    clean = answers
    assert_equal :approvable, verdict_of("7", clean)
    assert_equal :approvable, verdict_of("7", clean.merge(STATUS_READ => statuses("a" => "success")))
    %w[pending failure error].each do |state|
      assert_equal :refused, verdict_of("7", clean.merge(STATUS_READ => statuses("a" => "success", "b" => state))), state
    end
    assert_equal :refused, verdict_of("7", clean.merge(STATUS_READ => statuses("a" => "success") + statuses("b" => "pending")))
    assert_equal :unjudged, verdict_of("7", clean.merge(STATUS_READ => [{ "message" => "another shape" }]))
    assert_equal :refused, verdict_of("7", answers(checks: [[]]).merge(STATUS_READ => statuses("a" => "success")))
    assert_equal ["commit status b is error"], ReleaseApproval.status_refusals([{ context: "b", state: "error" }])
  end

  def with_commit(answers, sha, author:, files:, pulls:)
    a = answers.dup
    range = a.find { |path, _| path.match?(%r{/compare/#{BASE_SHA}\.\.\.#{HEAD}\z}) }
    a[range[0]] = range[1].merge("commits" => range[1]["commits"] + [{ "sha" => sha, "author" => { "login" => author } }],
                                 "total_commits" => range[1]["total_commits"] + 1)
    a["repos/#{REPO}/commits/#{sha}?per_page=100"] = commit_pages(sha, files.map { |f| { "filename" => f } })
    a["repos/#{REPO}/commits/#{sha}/pulls"] = [pulls]
    a
  end

  # #1990 through the Cli. c2 is a squash commit of PR 91 into develop, which the release branch was cut from. What is not on
  # develop is read once, for the whole range, from develop's tip and the judged head, both by SHA.
  DEVELOP_REF = "repos/#{REPO}/git/ref/heads/develop".freeze
  DEVELOP_SHA = ("7" * 40).freeze
  NOT_ON_DEVELOP = "repos/#{REPO}/compare/#{DEVELOP_SHA}...#{HEAD}".freeze

  def develop_range(missing: ["c1"], total: missing.size, pull: {}, reviews: [review("coderabbitai[bot]", "APPROVED")], shas: ["c2"])
    a = shas.reduce(answers) do |range, sha|
      number = 89 + sha.delete("c").to_i
      with_commit(range, sha, author: "someone", files: ["app/Feature.kt"],
                              pulls: [{ "number" => number, "base" => { "ref" => "develop" }, "merged_at" => "t", "merge_commit_sha" => sha,
                                        "head" => { "ref" => "feat/x", "sha" => OLD } }.merge(pull)])
        .merge("repos/#{REPO}/pulls/#{number}/reviews" => [reviews])
    end
    a.merge(DEVELOP_REF => { "object" => { "sha" => DEVELOP_SHA } },
            NOT_ON_DEVELOP => { "total_commits" => total, "commits" => missing.map { |sha| { "sha" => sha } } })
  end

  def test_the_release_judge_accepts_the_commits_the_branch_got_from_develop
    assert_equal :approvable, verdict_of("7", develop_range)
    assert_equal :refused, verdict_of("7", develop_range(missing: %w[c1 c2])), "not on develop"
    assert_equal :refused, verdict_of("7", develop_range(reviews: [])), "nobody approved it"
    assert_equal :refused, verdict_of("7", develop_range(reviews: [review("ann", "APPROVED"), review("ann", "CHANGES_REQUESTED")]))
    assert_equal :refused, verdict_of("7", develop_range(pull: { "merged_at" => nil }))
    # forward-auto.yml merges a forward with a merge commit, so its own commit is on develop too, under another SHA than the
    # PR's merge. The head of a squashed PR never is, so it is among what is not on develop.
    assert_equal :approvable, verdict_of("7", develop_range(pull: { "merge_commit_sha" => "c9" }))
    assert_equal :refused, verdict_of("7", develop_range(pull: { "merge_commit_sha" => "c9" }, missing: %w[c1 c2]))
  end

  # A listing that is cut, or that has no numbers, cannot say a commit is on develop.
  def test_an_incomplete_comparison_with_develop_leaves_the_release_pr_unjudged
    assert_equal :unjudged, verdict_of("7", develop_range(total: 300))
    assert_equal :unjudged, verdict_of("7", develop_range.merge(NOT_ON_DEVELOP => {}))
    assert_equal :unjudged, verdict_of("7", develop_range.merge(DEVELOP_REF => { "object" => {} }))
  end

  def test_develop_is_read_once_for_the_whole_range
    ok, gh = judge(develop_range(shas: %w[c2 c3 c4]))
    assert_equal true, ok
    assert_equal [1, 1], [DEVELOP_REF, NOT_ON_DEVELOP].map { |path| gh.calls.count { |args| args.last == path } }
    # A failed one is not asked again for every commit either.
    broken = develop_range(shas: %w[c2 c3 c4]).reject { |path, _| path == DEVELOP_REF }
    gh = FakeGh.new(broken)
    assert_raises(RuntimeError) { ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check("7", HEAD) }
    assert_equal 1, gh.calls.count { |args| args.last == DEVELOP_REF }
  end

  # The App's forward into develop, approved by the approver App alone, counts as one into a release branch does: judged again.
  def test_the_approver_apps_forward_into_develop_is_judged_again
    forward_pull = { "number" => 91, "head" => { "ref" => "forward/pr-1534-to-develop", "sha" => FWD_HEAD, "repo" => { "full_name" => REPO } },
                     "base" => { "ref" => "develop", "sha" => FWD_BASE }, "user" => { "login" => "#{APP}[bot]" }, "draft" => false }
    a = release_judgement_answers(approver_reviews: []).merge(develop_range(pull: forward_pull, reviews: [approver_review("APPROVED", FWD_HEAD)]),
                                                                     pushes_to(FORWARD_BRANCH) => [[push(FWD_HEAD, ref: "refs/heads/#{FORWARD_BRANCH}")]])
    assert_equal :approvable, verdict_of("7", a, release_judgement_diffs, approver: APPROVER)
    other = release_judgement_diffs.merge("repos/#{REPO}/compare/#{FWD_BASE}...#{FWD_HEAD}" => FORWARD_PATCH.sub("+new line", "+newer line"))
    refute_equal :approvable, verdict_of("7", a, other, approver: APPROVER)
  end

  def test_the_release_judge_returns_a_confirmed_refusal_before_any_read_that_cannot_change_it
    files = "repos/#{REPO}/commits/c1?per_page=100"
    pulls = "repos/#{REPO}/commits/c1/pulls"
    reviews = "repos/#{REPO}/pulls/90/reviews"
    checks = "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100"
    clean = answers
    assert_equal :approvable, verdict_of("7", clean)
    # c1, the release App's commit, changes code through a PR that has no approval: refused.
    fix = answers(details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } })
    refused = answers(details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } }, reviews: { 90 => [[]] })
    incomplete = answers(details: { "c1" => { "files" => Array.new(3000) { |i| { "filename" => notes_file(i) } } } })
    to_develop = answers(details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } },
                         pulls: { "c1" => [[{ "number" => 90, "base" => { "ref" => "develop" }, "merged_at" => "t" }]] })
                 .merge(DEVELOP_REF => { "object" => { "sha" => DEVELOP_SHA } },
                        NOT_ON_DEVELOP => { "total_commits" => 1, "commits" => [{ "sha" => "c1" }] })
    develop_pr = { "number" => 91, "base" => { "ref" => "develop" }, "merged_at" => "t" }
    with_other = lambda do |a|
      a.merge(pulls => [a[pulls].first + [develop_pr]], "repos/#{REPO}/pulls/91/reviews" => [[]])
    end
    c2 = ->(a) { with_commit(a, "c2", author: "someone", files: ["app/Other.kt"], pulls: []) }
    c2_files = "repos/#{REPO}/commits/c2?per_page=100"
    assert_read_order("7", [
      ["another commit's files, c1 refused", c2.call(refused), {}, c2_files, :refused],
      ["another commit's files, c1 approvable", c2.call(clean), {}, c2_files, :unjudged],
      ["the PRs of a commit whose listing is incomplete", incomplete, {}, pulls, :refused],
      # A notes commit is settled by its files (#1623): the read of its PRs and reviews never happens, so it cannot fail.
      ["the PRs of a bot notes commit", clean, {}, pulls, :approvable],
      ["the reviews of a bot notes commit's PR", clean, {}, reviews, :approvable],
      ["the PRs of a fix with a complete listing", fix, {}, pulls, :unjudged],
      ["the reviews, with no PR merged into the branch", to_develop, {}, reviews, :refused],
      ["the reviews of the PR merged into the branch", fix, {}, reviews, :unjudged],
      ["another PR's reviews, the fix unapproved", with_other.call(refused), {}, "repos/#{REPO}/pulls/91/reviews", :refused],
      ["another PR's reviews, the fix approved", with_other.call(fix), {}, "repos/#{REPO}/pulls/91/reviews", :unjudged],
      ["who pushed, a bot notes commit", clean, {}, pushes_to(BRANCH), :unjudged],
      ["who pushed, a bot commit that changes code", refused, {}, pushes_to(BRANCH), :refused],
      ["develop's tip, a commit from develop", develop_range, {}, DEVELOP_REF, :unjudged],
      ["what is not on develop, a commit from develop", develop_range, {}, NOT_ON_DEVELOP, :unjudged],
      ["the reviews of a PR into develop, its commit not there", develop_range(missing: %w[c1 c2]), {}, "repos/#{REPO}/pulls/91/reviews", :refused],
      ["the reviews of a PR into develop, its commit there", develop_range, {}, "repos/#{REPO}/pulls/91/reviews", :unjudged],
      ["the head's checks, a commit refused", refused, {}, checks, :refused],
      ["the head's checks, every commit approvable", clean, {}, checks, :unjudged],
      ["the head's statuses, a check red", answers(checks: [RED_CHECK]), {}, STATUS_READ, :refused],
      ["the head's statuses, the checks green", clean, {}, STATUS_READ, :unjudged],
    ])
  end

  # Review on #1558, round 30: a commit whose App forward cannot be re-judged does not hide another commit's refusal.
  def test_an_unreadable_app_forward_does_not_hide_another_commits_refusal
    base = release_judgement_answers(approver_reviews: [approver_review("APPROVED", FWD_HEAD)])
    assert_equal :approvable, verdict_of("9", base, release_judgement_diffs, approver: APPROVER)
    with_refused = with_commit(base, "c2", author: "someone", files: ["app/Other.kt"], pulls: [])
    forward_read = "repos/#{REPO}/compare/#{FWD_BASE}...#{FWD_HEAD}"
    assert_read_order("9", [
      ["the App forward's comparison, another commit refused", with_refused, release_judgement_diffs, forward_read, :refused],
      ["the App forward's comparison, nothing else refused", base, release_judgement_diffs, forward_read, :unjudged],
    ], approver: APPROVER)
  end

  def test_the_back_merge_judge_returns_a_confirmed_refusal_before_any_read_that_cannot_change_it
    tags = { "repos/#{REPO}/git/matching-refs/tags/v1.8.0" => [] }
    notes = back_merge_answers(live_files: [], compared: ["fastlane/release-notes/v1.8.0/en-US.txt"]).merge(tags)
    code = back_merge_answers(live_files: [], compared: ["fastlane/Fastfile"]).merge(tags)
    pr_read = "repos/#{REPO}/pulls/7"
    draft = notes.merge(pr_read => back_merge_pr_json.merge("draft" => true))
    conflict = notes.merge(pr_read => back_merge_pr_json.merge("mergeable" => false))
    draft_conflict = notes.merge(pr_read => back_merge_pr_json.merge("draft" => true, "mergeable" => false))
    compare = "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"
    checks = "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100"
    assert_equal :approvable, verdict_of("7", notes)
    assert_read_order("7", [
      # Review on #1558, round 32: a draft alone is no refusal (exit 7, clean cleanup); a draft the PR object also refuses is.
      ["the comparison of a draft", draft, {}, compare, :draft],
      ["the comparison of a conflicting draft", draft_conflict, {}, compare, :refused],
      ["the comparison of a conflicting back-merge", conflict, {}, compare, :refused],
      ["the comparison of an eligible back-merge", notes, {}, compare, :unjudged],
      ["the checks of a back-merge that changes code", code, {}, checks, :refused],
      ["the checks of a notes-only back-merge", notes, {}, checks, :unjudged],
      ["the statuses of a back-merge with a red check", notes.merge(checks => [{ "check_runs" => RED_CHECK }]), {}, STATUS_READ, :refused],
      ["the statuses of a back-merge with green checks", notes, {}, STATUS_READ, :unjudged],
    ])
  end

  # The sync judge through Cli#check, its recomputation stubbed: VERDICT is its reason (nil accepts the merge, :raise is a
  # failed fetch), CHECKS the head's conclusion (:missing for a failed read), FIRST and FINAL the mergeability on the first
  # and the final read of the PR. Returns the verdict (as verdict_of names it) and the API paths read.
  def sync_check(verdict: nil, checks: "success", first: true, final: true, draft: false)
    pr = { "head" => { "sha" => HEAD, "ref" => "sync/main-into-release-1.9.0" },
           "base" => { "ref" => "release/1.9.0", "sha" => BASE_SHA }, "user" => { "login" => "#{APP}[bot]" },
           "draft" => draft, "merged_at" => nil }
    check_read = "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100"
    answers = { "repos/#{REPO}/commits/#{HEAD}/status?per_page=100" => NO_STATUSES }
    answers[check_read] = [{ "check_runs" => GREEN.map { |c| c.transform_keys(&:to_s).merge("conclusion" => checks) } }] unless checks == :missing
    gh = FakeGh.new(answers)
    reads = []
    pr_reads = 0
    runner = lambda do |args|
      reads << args.last
      if args.last == "repos/#{REPO}/pulls/1600"
        pr_reads += 1
        return JSON.generate(pr.merge("mergeable" => pr_reads > 1 ? final : first))
      end
      gh.call(args)
    end
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: runner)
    cli.define_singleton_method(:sync_verdict) do |_commit, _base|
      raise "the sync commit could not be fetched" if verdict == :raise

      verdict
    end
    ENV["RELEASE_APP_SLUG"] = APP
    ok = nil
    begin
      capture_io { ok = cli.check("1600", HEAD) }
      got = { true => :approvable, false => :refused }.fetch(ok, ok)
    rescue StandardError
      got = :unjudged
    end
    [got, reads]
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  # Every row runs and the failures are reported together. A pending mergeability is never a reason to skip the
  # recomputation or the checks: Cli#check approves it once the final read says the PR merges cleanly.
  def test_the_sync_judge_returns_a_confirmed_refusal_before_any_read_that_cannot_change_it
    disagrees = "the merge's tree is not the sync merge of these heads"
    rows = [
      ["a genuine sync, mergeability known", {}, :approvable],
      ["a genuine sync, mergeability resolved on the final read", { first: nil }, :approvable],
      ["a genuine sync, mergeability still pending", { first: nil, final: nil }, :pending],
      ["a red build and a recomputation that disagrees, mergeability resolved late",
       { verdict: disagrees, checks: "failure", first: nil }, :refused],
      ["a recomputation that disagrees, mergeability resolved late", { verdict: disagrees, first: nil }, :refused],
      ["a red build, mergeability resolved late", { checks: "failure", first: nil }, :refused],
      ["a failed recomputation, mergeability pending", { verdict: :raise, first: nil }, :unjudged],
      # Review on #1558, round 32: a draft alone is no refusal (exit 7, the clean cleanup), and nothing past the PR object
      # is read for it; a draft the PR object also refuses is refused, and a draft whose head moved is stale.
      ["a failed recomputation of a draft", { verdict: :raise, draft: true }, :draft],
      ["a failed recomputation of a conflicting draft", { verdict: :raise, draft: true, first: false }, :refused],
      ["a failed recomputation of a conflicting sync", { verdict: :raise, first: false }, :refused],
      ["unreadable checks, the recomputation disagreeing", { verdict: disagrees, checks: :missing }, :refused],
      ["unreadable checks, the recomputation accepting", { checks: :missing, first: nil }, :unjudged],
    ]
    failures = rows.filter_map do |what, args, expected|
      got, = sync_check(**args)
      "#{what}: #{got}, not #{expected}" unless got == expected
    end
    _, reads = sync_check(verdict: disagrees)
    failures << "the checks were read after the recomputation refused" if reads.any? { |r| r.include?("/check-runs") }
    assert_empty failures
  end

  BINARY_PATCH = "diff --git a/app/icon.png b/app/icon.png\nindex 1111111..2222222 100644\nBinary files a/app/icon.png and b/app/icon.png differ\n".freeze

  def test_the_forward_judge_returns_a_confirmed_refusal_before_any_read_that_cannot_change_it
    approved = forward_answers(reviews: [review("muviss", "APPROVED")])
    forward_diff = "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}"
    original_diff = "repos/#{REPO}/compare/#{ORIG_PARENT}...#{ORIG_MERGE}"
    diffs = { forward_diff => FORWARD_PATCH, original_diff => ORIGINAL_PATCH }
    assert_equal :approvable, verdict_of("1535", approved, diffs)
    pr_read = "repos/#{REPO}/pulls/1535"
    compare = forward_diff # the JSON comparison; the diff read of the same path is in diffs
    original = "repos/#{REPO}/pulls/1534"
    original_reviews = "repos/#{REPO}/pulls/1534/reviews"
    checks = "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100"
    merge = "repos/#{REPO}/commits/#{ORIG_MERGE}"
    conflict = approved.merge(pr_read => forward_pr_json.merge("mergeable" => false))
    draft = approved.merge(pr_read => forward_pr_json.merge("draft" => true))
    draft_conflict = approved.merge(pr_read => forward_pr_json.merge("draft" => true, "mergeable" => false))
    two_commits = approved.merge(compare => approved[compare].merge("total_commits" => 2))
    to_develop = approved.merge(original => approved[original].merge("base" => { "ref" => "develop" }))
    unapproved = forward_answers(reviews: [])
    red = approved.merge(checks => [{ "check_runs" => [{ "name" => "build", "status" => "completed", "conclusion" => "failure" }] }])
    binary = diffs.merge(original_diff => BINARY_PATCH)
    # A forward into a release branch whose original renames that branch's notes into another version's: refused on the
    # original's patch alone.
    to_release = approved.merge(pr_read => forward_pr_json.merge("head" => { "sha" => HEAD, "ref" => "forward/pr-1534-to-release-1.8.0" },
                                                                 "base" => { "ref" => "release/1.8.0", "sha" => BASE_SHA }))
    to_release[pushes_to(RELEASE_FORWARD_BRANCH)] = [[push(HEAD, ref: "refs/heads/#{RELEASE_FORWARD_BRANCH}")]]
    cross = diffs.merge(original_diff => ORIGINAL_PATCH + LOST_RENAME)
    assert_equal :refused_keep_verified, verdict_of("1535", to_release, cross)
    # The other direction needs the destination's tree entry on both commits, read only once the diff is accepted (#1593).
    note = "docs/changelog/1.8.0.md"
    renamed = to_release.merge(compare => approved[compare].merge("files" => [FASTFILE_ENTRY, { "filename" => note, "additions" => 1, "deletions" => 0 }]),
                               **note_trees(ORIG_MERGE, "1" * 40), **note_trees(HEAD, "1" * 40))
    kept = { forward_diff => FORWARD_PATCH + KEPT_RENAME, original_diff => ORIGINAL_PATCH + CROSS_RENAME }
    other_edit = kept.merge(forward_diff => FORWARD_PATCH.sub("+new line", "+newer line") + KEPT_RENAME)
    assert_equal :approvable, verdict_of("1535", renamed, kept)
    assert_read_order("1535", [
      ["the comparison of a conflicting forward", conflict, diffs, compare, :refused],
      ["the comparison of a draft forward", draft, diffs, compare, :draft],
      ["the comparison of a conflicting draft forward", draft_conflict, diffs, compare, :refused],
      ["the comparison of an eligible forward", approved, diffs, compare, :unjudged],
      ["who pushed a forward two commits ahead", two_commits, diffs, pushes_to(FORWARD_BRANCH), :refused],
      ["who pushed an eligible forward", approved, diffs, pushes_to(FORWARD_BRANCH), :unjudged],
      ["the original of a forward two commits ahead", two_commits, diffs, original, :refused],
      ["the original of an eligible forward", approved, diffs, original, :unjudged],
      ["the reviews of an original merged into develop", to_develop, diffs, original_reviews, :refused],
      ["the reviews of an original merged into a hotfix branch", approved, diffs, original_reviews, :unjudged],
      ["the checks of a forward whose original nobody approved", unapproved, diffs, checks, :refused],
      ["the checks of a forward whose original stands", approved, diffs, checks, :unjudged],
      ["the statuses, with a red check", red, diffs, STATUS_READ, :refused],
      ["the statuses, with green checks", approved, diffs, STATUS_READ, :unjudged],
      ["the original's merge, with a red status", approved.merge(STATUS_READ => statuses("ci/x" => "failure")), diffs, merge, :refused],
      ["the original's merge, with a red check", red, diffs, merge, :refused],
      ["the original's merge, with green checks", approved, diffs, merge, :unjudged],
      ["the original's diff, with a red check", red, diffs, original_diff, :refused],
      ["the original's diff, with green checks", approved, diffs, original_diff, :unjudged],
      ["the forward's diff, the original's change binary", approved, binary, [:diff, forward_diff], :refused_keep_verified],
      ["the forward's diff, the original renaming notes across versions", to_release, cross, [:diff, forward_diff], :refused_keep_verified],
      ["the forward's diff, the original's change comparable", approved, diffs, [:diff, forward_diff], :unjudged],
      ["the original's tree, with another edit beside the rename", renamed, other_edit, "repos/#{REPO}/git/trees/#{ORIG_MERGE}", :refused_keep_verified],
      ["the original's tree, nothing else refused", renamed, kept, "repos/#{REPO}/git/trees/#{ORIG_MERGE}", :unjudged],
      ["the forward's tree, nothing else refused", renamed, kept, "repos/#{REPO}/git/trees/#{HEAD}", :unjudged],
    ])
  end
end

# The approver's own recomputation (Cli#sync_verdict) against a real repository with an origin: a genuine sync
# merge passes, and a merge whose parents are not the PR's base and main is refused whatever its tree says.
class ApprovalSyncVerdictTest < Minitest::Test
  def setup
    @dir = Dir.mktmpdir
    @origin = Dir.mktmpdir
    Open3.capture3("git", "init", "-q", "--bare", @origin)
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    write("docs/adr/0030.md", "# ADR\n\nThe decision.\n")
    write("app.txt", "base\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    @base = git("rev-parse", "HEAD")
    git("switch", "-q", "--detach", @base)
    write("docs/adr/0030.md", "# ADR\n\nThe decision.\n\nmain\n")
    git("commit", "-qam", "main amendment")
    @main = git("rev-parse", "HEAD")
    git("switch", "-q", "--detach", @base)
    write("docs/adr/0030.md", "# ADR\n\nThe decision.\n\nrelease\n")
    git("commit", "-qam", "release amendment")
    @release = git("rev-parse", "HEAD")
    git("remote", "add", "origin", @origin)
    git("push", "-q", "origin", "#{@main}:refs/heads/main")
    @sync = Dir.chdir(@dir) { ReleaseMerge::Repo.new.sync_merge(@release, @main, message: "sync")[:commit] }
    refute_nil @sync
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
    FileUtils.remove_entry(@origin) if @origin && File.directory?(@origin)
  end

  def verdict(commit, base)
    Dir.chdir(@dir) { ReleaseApproval::Cli.new(repo: "unused/unused").send(:sync_verdict, commit, base) }
  end

  SYNC_REPO = "muviss/app".freeze
  SYNC_APP = "release-app".freeze

  def cli_sync_reasons(reads, conclusion:, base_sha: @release)
    checks_path = "repos/#{SYNC_REPO}/commits/#{@sync}/check-runs?per_page=100"
    runner = lambda do |args|
      reads << args.last
      next JSON.generate([{ "statuses" => [] }]) if args.last.include?("/status?")
      raise "no answer for #{args.last}" unless args.last == checks_path

      JSON.generate([[{ "check_runs" => [{ "name" => "build", "status" => "completed", "conclusion" => conclusion }] }]])
    end
    pr = { "head" => { "sha" => @sync, "ref" => "sync/main-into-release-1.9.0" },
           "base" => { "ref" => "release/1.9.0", "sha" => base_sha },
           "user" => { "login" => "#{SYNC_APP}[bot]" }, "draft" => false, "mergeable" => true, "merged_at" => nil }
    cli = ReleaseApproval::Cli.new(repo: SYNC_REPO, runner: runner)
    Dir.chdir(@dir) { cli.send(:sync_reasons, 7, pr, SYNC_APP, @sync) }
  end

  def test_a_genuine_sync_is_recomputed_and_accepted
    assert_nil verdict(@sync, @release)
  end

  def test_a_sync_whose_first_parent_is_not_the_pr_base_is_refused
    assert_match(/first parent/, verdict(@sync, @main))
  end

  def test_a_merge_with_its_parents_reversed_is_refused
    reversed = Dir.chdir(@dir) { ReleaseMerge::Repo.new.sync_merge(@main, @release, message: "sync")[:commit] }
    refute_nil reversed
    assert_match(/first parent/, verdict(reversed, @release))
  end

  # Through the Cli, as `check` reaches it: the PR's own facts, the real recomputation from origin and the head's checks.
  # The sync rule's unit tests call sync_refusals directly, so a wrong call in the Cli (it once passed pr_facts two
  # arguments, an ArgumentError on every sync PR) went unseen.
  def test_the_cli_judges_a_genuine_sync_pr_end_to_end
    reads = []
    assert_equal [], cli_sync_reasons(reads, conclusion: "success")
    assert_equal %w[check-runs status].map { |read| "repos/#{SYNC_REPO}/commits/#{@sync}/#{read}?per_page=100" }, reads,
                 "only the head's checks and statuses are read from the API: the sync rule needs no comparison"
  end

  def test_the_cli_refuses_a_genuine_sync_pr_whose_check_failed
    assert_equal 1, cli_sync_reasons([], conclusion: "failure").size
  end

  def test_the_cli_refuses_a_sync_pr_based_on_another_head
    reasons = cli_sync_reasons([], conclusion: "success", base_sha: @main)
    assert(reasons.any? { |r| r.include?("first parent") }, reasons.inspect)
  end

  private

  def write(path, text)
    full = File.join(@dir, path)
    FileUtils.mkdir_p(File.dirname(full))
    File.write(full, text)
  end

  def git(*args)
    out, err, status = Open3.capture3("git", *args, chdir: @dir)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.force_encoding(Encoding::UTF_8).strip
  end
end

# The entrypoint's exit codes, pinned end to end: the real script, with a stub `gh` first on the PATH that serves
# canned JSON. A head that moves during the judgement is a stale target (exit 5) unless the judged commit is refused on its
# own (exit 1, the move named beside it); an API error is exit 2.
class ApprovalExitStatusTest < Minitest::Test
  GH_STUB = <<~RUBY
    #!/usr/bin/env ruby
    require "json"
    path = ARGV.last
    head = ENV.fetch("STUB_HEAD")
    base = ENV.fetch("STUB_BASE")
    other = ENV.fetch("STUB_OTHER")
    other_base = ENV.fetch("STUB_OTHER_BASE")
    if ENV["STUB_FAIL"] == "1" && path.end_with?("/pulls/7")
      warn "stub: the pull request could not be read"
      exit 1
    end
    if path.end_with?("/pulls/7")
      count_file = ENV.fetch("STUB_STATE")
      reads = File.exist?(count_file) ? File.read(count_file).to_i : 0
      File.write(count_file, (reads + 1).to_s)
      moved = ENV["STUB_MOVE"] == "1" && reads >= ENV.fetch("STUB_MOVE_FROM", "1").to_i
      puts JSON.generate("head" => { "sha" => (moved ? other : head), "ref" => ENV.fetch("STUB_HEAD_REF", "release/1.8.0") },
                         "base" => { "ref" => (ENV["STUB_RETARGET"] == "1" && reads >= 1 ? "develop" : ENV.fetch("STUB_BASE_REF", "main")), "sha" => (ENV["STUB_RETARGET"] == "1" && reads >= 1 ? other_base : base) }, "user" => { "login" => ENV.fetch("STUB_USER", "someone") },
                         "state" => "open", "draft" => ENV["STUB_DRAFT"] == "1", "mergeable" => (ENV["STUB_MERGEABLE"] == "null" ? nil : ENV["STUB_MERGEABLE"] != "false"), "merged_at" => nil)
    elsif path.include?("/git/matching-refs/tags/")
      puts JSON.generate([])
    elsif path.include?("/compare/")
      puts JSON.generate("commits" => [{ "sha" => "c1", "author" => { "login" => "release-app[bot]" } }], "total_commits" => 1,
                         "files" => [{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt" }])
    elsif path.match?(%r{/commits/[^/]+/files(\\?|\\z)})
      warn "gh: No commit found for SHA (HTTP 422)"
      exit 1
    elsif path.end_with?("/commits/c1?per_page=100")
      files = [{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt" }]
      files << { "filename" => "app/Main.kt" } if ENV["STUB_CODE"] == "1"
      puts JSON.generate([{ "sha" => "c1", "files" => files }])
    elsif path.end_with?("/commits/c1/pulls")
      puts JSON.generate([[]])
    elsif path.include?("/activity?ref=refs/heads/release/1.8.0&")
      # The release App pushed c1 and a person OTHER_SHA (#1587).
      pushes = { "c1" => %w[release-app[bot] Bot], other => %w[ann User], head => %w[release-app[bot] Bot] }
      puts JSON.generate([pushes.map { |sha, (login, type)|
        { "after" => sha, "ref" => "refs/heads/release/1.8.0", "activity_type" => "push", "actor" => { "login" => login, "type" => type } }
      }])
    elsif path.end_with?("/pulls/7/reviews")
      # No review yet: one empty page (--paginate --slurp).
      puts JSON.generate([[]])
    elsif path.include?("/status?")
      puts JSON.generate([{ "state" => "pending", "statuses" => [] }])
    elsif path.include?("/check-runs")
      puts JSON.generate([{ "check_runs" => [{ "name" => "build", "status" => "completed", "conclusion" => "success" }] }])
    else
      warn "stub: no answer for \#{path}"
      exit 1
    end
  RUBY

  REPO = "muviss/app".freeze
  APP = "release-app".freeze
  HEAD_SHA = ("a" * 40).freeze
  OTHER_SHA = ("b" * 40).freeze
  BASE = ("d" * 40).freeze
  OTHER_BASE = ("f" * 40).freeze

  def setup
    @dir = Dir.mktmpdir
    File.write(File.join(@dir, "gh"), GH_STUB)
    File.chmod(0o755, File.join(@dir, "gh"))
    @state = File.join(@dir, "reads")
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def run_check(move: false, fail_read: false, retarget: false, move_from: 1, code: false)
    env = { "STUB_MOVE_FROM" => move_from.to_s, "STUB_CODE" => code ? "1" : "0", "PATH" => "#{@dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "RELEASE_APP_SLUG" => APP,
            "STUB_HEAD" => HEAD_SHA, "STUB_OTHER" => OTHER_SHA, "STUB_BASE" => BASE, "STUB_OTHER_BASE" => OTHER_BASE, "STUB_STATE" => @state,
            "STUB_MOVE" => move ? "1" : "0", "STUB_FAIL" => fail_read ? "1" : "0", "STUB_RETARGET" => retarget ? "1" : "0" }
    Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "check", "7", HEAD_SHA, "main", BASE)
  end

  # forward-auto.yml asks this before it approves a forward (#1624).
  def test_the_pushed_command_answers_who_pushed_a_commit
    pushed = lambda do |branch, sha, slug: APP|
      env = { "PATH" => "#{@dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "RELEASE_APP_SLUG" => slug,
              "STUB_HEAD" => HEAD_SHA, "STUB_OTHER" => OTHER_SHA, "STUB_BASE" => BASE, "STUB_OTHER_BASE" => OTHER_BASE }
      Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "pushed", branch, sha).last.exitstatus
    end
    assert_equal 0, pushed.call("release/1.8.0", HEAD_SHA)
    assert_equal 1, pushed.call("release/1.8.0", OTHER_SHA), "a person pushed it"
    assert_equal 1, pushed.call("release/1.8.0", BASE), "no push names it"
    assert_equal 1, pushed.call("release/1.8.0", HEAD_SHA, slug: ""), "no release App to compare with"
    assert_equal 2, pushed.call("release/1.9.0", HEAD_SHA), "unreadable"
    assert_equal 2, pushed.call("release/1.8.0", "c1"), "not a full SHA"
  end

  # The CLI on a forward-shaped PR whose base is base_ref, which is also the argument the workflow passes.
  def run_on_base(command, base_ref, *rest)
    env = { "PATH" => "#{@dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "RELEASE_APP_SLUG" => APP,
            "APPROVER_LOGIN" => "muviss-approver[bot]", "STUB_HEAD" => HEAD_SHA, "STUB_OTHER" => OTHER_SHA, "STUB_BASE" => BASE,
            "STUB_OTHER_BASE" => OTHER_BASE, "STUB_STATE" => @state, "STUB_HEAD_REF" => "forward/pr-1534-to-develop",
            "STUB_BASE_REF" => base_ref, "STUB_USER" => "#{APP}[bot]" }
    args = command == "dismiss" ? [HEAD_SHA, BASE, base_ref, *rest] : [HEAD_SHA, base_ref, BASE]
    Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), command, "7", *args)
  end

  # Review on #1558, round 23: a back-merge whose mergeability GitHub has still not computed on the final read is neither
  # approved nor refused (exit 6), so the workflow dismisses nothing for it.
  def test_a_mergeability_still_pending_on_the_final_read_exits_six_without_a_refusal
    env = { "PATH" => "#{@dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "RELEASE_APP_SLUG" => APP,
            "STUB_HEAD" => HEAD_SHA, "STUB_OTHER" => OTHER_SHA, "STUB_BASE" => BASE, "STUB_OTHER_BASE" => OTHER_BASE,
            "STUB_STATE" => @state, "STUB_HEAD_REF" => "back-merge/v1.8.0", "STUB_BASE_REF" => "develop",
            "STUB_USER" => "#{APP}[bot]", "STUB_MERGEABLE" => "null" }
    out, err, status = Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "check", "7", HEAD_SHA, "develop", BASE)
    assert_equal 6, status.exitstatus, err
    assert_includes out, "pending"
    refute_includes err, "refused:"
  end

  # Review on #1558, round 32: a back-merge that is a draft and nothing else is exit 7, no refusal; a draft that conflicts
  # is exit 1, refused for the conflict.
  def run_draft_back_merge(mergeable)
    env = { "PATH" => "#{@dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "RELEASE_APP_SLUG" => APP,
            "STUB_HEAD" => HEAD_SHA, "STUB_OTHER" => OTHER_SHA, "STUB_BASE" => BASE, "STUB_OTHER_BASE" => OTHER_BASE,
            "STUB_STATE" => @state, "STUB_HEAD_REF" => "back-merge/v1.8.0", "STUB_BASE_REF" => "develop",
            "STUB_USER" => "#{APP}[bot]", "STUB_DRAFT" => "1", "STUB_MERGEABLE" => mergeable }
    Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "check", "7", HEAD_SHA, "develop", BASE)
  end

  def test_a_draft_back_merge_exits_seven_without_a_refusal
    out, err, status = run_draft_back_merge("true")
    assert_equal 7, status.exitstatus, err
    assert_includes out, "draft"
    refute_includes err, "refused:"
  end

  def test_a_conflicting_draft_back_merge_exits_one_for_the_conflict
    out, err, status = run_draft_back_merge("false")
    assert_equal 1, status.exitstatus, err
    assert_includes err, "refused: the PR conflicts with develop"
    assert_includes out, "not approvable"
  end

  # Git accepts `qa+next` as a branch name, so a forward retargeted there is judged and refused for its target, not stopped
  # by the CLI's argument check (exit 2) before it can say so (review on #1558, round 12).
  def test_a_forward_on_a_git_valid_branch_outside_the_policy_is_refused_for_its_target
    out, err, status = run_on_base("check", "qa+next")
    assert_equal 1, status.exitstatus, err
    assert_includes err, "the forward targets qa+next, which is neither develop nor a release branch"
    assert_includes out, "not approvable"
  end

  def test_the_final_read_accepts_a_git_valid_branch_name
    out, err, status = run_on_base("still", "qa+next")
    assert_equal 0, status.exitstatus, err
    assert_includes out, "current"
  end

  # Not just "no usage error": the dismissal runs to its end on the empty review list (review on #1558, round 15).
  def test_the_dismissal_accepts_a_git_valid_branch_name
    out, err, status = run_on_base("dismiss", "qa+next", "clean")
    assert_equal 0, status.exitstatus, err
    refute_includes err, "usage:"
    assert_includes out, "dismissed 0 approval(s) on #7"
  end

  # A name git refuses is still refused by the argument check, before anything is read.
  def test_a_branch_name_git_refuses_is_still_a_usage_error
    %w[check still].each do |command|
      _out, err, status = run_on_base(command, "qa..next")
      assert_equal 2, status.exitstatus, "#{command}: #{err}"
      assert_includes err, "usage:", command
    end
    _out, err, status = run_on_base("dismiss", "qa..next", "clean")
    assert_equal 2, status.exitstatus, err
    assert_includes err, "usage:"
  end

  def test_an_approvable_head_exits_zero
    _out, err, status = run_check
    assert_equal 0, status.exitstatus, err
  end

  # The head moved to OTHER_SHA between the reads, and nothing refused the judged commit: a stale target (exit 5), not a
  # refusal, so the workflow dismisses clean and an approval on a head that comes back is kept (review on #1558, round 11).
  def test_a_head_that_moves_during_an_approvable_judgement_exits_five_as_a_stale_target
    out, err, status = run_check(move: true)
    assert_equal 5, status.exitstatus, err
    assert_includes err, "stale target: the head moved to #{OTHER_SHA}"
    refute_includes err, "refused"
    assert_includes out, "stale target"
  end

  # The head is not the listed one at the first read: nothing is judged, and it is stale, not a refusal.
  def test_a_head_that_is_not_the_listed_one_exits_five_before_judging
    _out, err, status = run_check(move: true, move_from: 0)
    assert_equal 5, status.exitstatus, err
    assert_includes err, "stale target: the head is #{OTHER_SHA}"
    refute_includes err, "refused"
  end

  # A policy refusal of the judged commit stays a refusal when the head also moved: the move is named beside it.
  def test_a_refused_commit_whose_head_moved_stays_a_refusal
    out, err, status = run_check(move: true, code: true)
    assert_equal 1, status.exitstatus, err
    assert_includes err, "app/Main.kt"
    assert_includes err, "refused: the head moved to #{OTHER_SHA}"
    assert_includes out, "not approvable"
  end

  # A retarget between the listing and the judgement's end is a different PR: not approved, and not a refusal either: nothing
  # was judged on the new base, so the workflow dismisses clean (exit 5; review on #1558, round 9).
  def test_a_retarget_during_the_judgement_exits_five_as_a_stale_target
    out, err, status = run_check(retarget: true)
    assert_equal 5, status.exitstatus, err
    assert_includes err, "the base moved to develop"
    assert_includes out, "stale target"
  end

  def test_an_api_error_exits_two_and_approves_nothing
    _out, err, status = run_check(fail_read: true)
    assert_equal 2, status.exitstatus, err
    assert_includes err, "could not judge #7"
  end
end


# The approver's invalidation (`release_approval.rb dismiss`). The rule reads the LIVE head itself: a run that judged an
# older head must never remove the approval of a newer head, and a refused judged head that is still live loses its own.
class ApprovalDismissalTest < Minitest::Test
  REPO = "muviss/app".freeze
  APPROVER = "muviss-approver[bot]".freeze
  HEAD = ("a" * 40).freeze
  OLD = ("b" * 40).freeze
  BASE = ("d" * 40).freeze
  OTHER_BASE = ("f" * 40).freeze
  BASE_REF = "develop".freeze

  # Answers gh calls the way the real CLI would: the PR (its live head), its reviews (slurped pages), and the dismissal
  # PUTs, which it records. fail_dismissal makes a PUT raise, as a failed gh call does.
  class Gh
    attr_reader :calls

    # live_sequence: the heads successive PR reads return, the last repeating, for a head that moves during a run.
    # state and draft: what every live read of the PR says (an open, ready PR unless given).
    def initialize(live:, reviews:, fail_dismissal: false, live_sequence: [], state: "open", draft: false, head_ref: nil)
      @live = live
      @head_ref = head_ref
      @live_sequence = live_sequence.dup
      @reviews = reviews
      @fail_dismissal = fail_dismissal
      @state = state
      @draft = draft
      @calls = []
    end

    def next_live
      return @live if @live_sequence.empty?

      @live_sequence.size > 1 ? @live_sequence.shift : @live_sequence.first
    end

    def call(args)
      @calls << args
      path = args.last
      if path.end_with?("/dismissals")
        raise "gh exited 1" if @fail_dismissal

        return "{}"
      end
      return JSON.generate("state" => @state, "draft" => @draft, "head" => { "sha" => next_live, "ref" => @head_ref }, "base" => { "sha" => BASE, "ref" => BASE_REF }) if path.match?(%r{/pulls/\d+\z})
      return JSON.generate([@reviews]) if path.end_with?("/reviews")

      raise "no answer for #{path}"
    end

    def dismissed_ids
      @calls.filter_map { |args| args.last[%r{reviews/(\d+)/dismissals}, 1]&.to_i }
    end
  end

  # An approval names the base it was judged against in its body (the approve step writes that marker).
  def review(id, login, state, commit, base: BASE, ref: BASE_REF)
    { "id" => id, "user" => { "login" => login }, "state" => state, "commit_id" => commit,
      "body" => "<!-- release-approval: base=#{base} ref=#{ref} -->" }
  end

  def dismiss(gh, judged:, refused:, base: BASE, ref: BASE_REF, **change)
    ReleaseApproval::Cli.new(repo: REPO, runner: gh).dismiss_approvals(7, approver: APPROVER, judged_head: judged,
                                                                        judged_base: base, judged_ref: ref, refused: refused, **change)
  end

  # The late cleanup: H1's run finishes after H2 is approved. It judged H1 cleanly, so it removes what the live head H2
  # does not stand behind (H1's approval) and keeps H2's.
  def test_a_late_cleanup_from_an_older_head_keeps_the_live_heads_approval
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [1], dismiss(gh, judged: OLD, refused: false)
    assert_equal [1], gh.dismissed_ids
  end

  # Review on #1558, round 30: a forward that merged (closed) after the listing is left alone, whatever the cleanup's mode:
  # no dismissal is sent, as target_state leaves a closed PR alone.
  def test_a_closed_pr_is_left_alone_by_either_cleanup
    [true, false].each do |refused|
      gh = Gh.new(live: HEAD, state: "closed", reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
      assert_equal [], dismiss(gh, judged: HEAD, refused: refused)
      assert_equal [], gh.dismissed_ids
    end
  end

  # Review on #1558, round 30: a forward made a draft after the listing is refused as a draft, and the refusal cleanup then
  # runs. A draft keeps the approval its live target stands behind (the clean dismissal's rule); a stale one still goes.
  def test_a_refusal_cleanup_on_a_draft_keeps_the_approval_of_its_live_target
    gh = Gh.new(live: HEAD, draft: true, reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [1], dismiss(gh, judged: HEAD, refused: true)
    assert_equal [1], gh.dismissed_ids
  end

  # The live head was judged and refused by its own run: its approval goes with the stale ones.
  def test_a_refused_live_head_removes_its_own_approval
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [1, 2], dismiss(gh, judged: HEAD, refused: true)
    assert_equal [1, 2], gh.dismissed_ids
  end

  # A refusal of an older head leaves the live head's approval alone: that approval is another run's clean grant.
  def test_a_refusal_of_an_older_head_keeps_the_live_heads_approval
    gh = Gh.new(live: HEAD, reviews: [review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [], dismiss(gh, judged: OLD, refused: true)
    assert_equal [], gh.dismissed_ids
  end

  def test_a_clean_run_on_the_live_head_keeps_only_its_own_approval
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [1], dismiss(gh, judged: HEAD, refused: false)
  end

  def test_a_human_approval_is_never_dismissed
    gh = Gh.new(live: HEAD, reviews: [review(1, "ann", "APPROVED", OLD), review(2, APPROVER, "APPROVED", OLD)])
    assert_equal [2], dismiss(gh, judged: HEAD, refused: false)
  end

  def test_an_approval_that_is_not_approved_any_more_is_left_alone
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "DISMISSED", OLD), review(2, APPROVER, "COMMENTED", OLD)])
    assert_equal [], dismiss(gh, judged: HEAD, refused: true)
    assert_equal [], gh.dismissed_ids
  end

  # A refusal for another branch at the same commit does not dismiss a review that stands for the live branch (the judged
  # branch must match the live one before the refusal counts as the target's own).
  def test_a_refusal_for_another_branch_at_the_same_commit_keeps_the_review_for_the_live_branch
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal [], dismiss(gh, judged: HEAD, refused: true, ref: "release/1.8.0")
  end

  # The same refusal for the live branch itself does dismiss it.
  def test_a_refusal_for_the_live_branch_dismisses_its_review
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal [1], dismiss(gh, judged: HEAD, refused: true, ref: BASE_REF)
  end

  # An unreadable live head is not guessed: nothing is removed, and the run fails.
  def test_an_unreadable_live_head_raises_and_removes_nothing
    gh = Gh.new(live: nil, reviews: [review(1, APPROVER, "APPROVED", OLD)])
    error = assert_raises(RuntimeError) { dismiss(gh, judged: HEAD, refused: true) }
    assert_includes error.message, "could not be read"
    assert_equal [], gh.dismissed_ids
  end

  def test_a_failed_dismissal_raises_so_the_job_fails
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", OLD)], fail_dismissal: true)
    assert_raises(RuntimeError) { dismiss(gh, judged: HEAD, refused: true) }
  end

  # #1585: two runs dismiss one stale approval at once and GitHub refuses the second. Already dismissed is done; a review that
  # still stands after the failure, or cannot be read, fails the job.
  def test_a_dismissal_another_run_already_made_is_done
    stale = [review(1, APPROVER, "APPROVED", OLD), review(3, APPROVER, "APPROVED", OLD)]
    raced = lambda do |state|
      gh = Gh.new(live: HEAD, reviews: stale)
      lambda do |args|
        raise ReleaseApproval::GhFailed.new(1, "gh: Unprocessable (HTTP 422)") if args.last.end_with?("/1/dismissals")
        next JSON.generate("state" => state) if args.last.end_with?("/reviews/1")

        gh.call(args)
      end
    end
    assert_equal [3], dismiss(raced.call("DISMISSED"), judged: HEAD, refused: false)
    assert_raises(ReleaseApproval::GhFailed) { dismiss(raced.call("APPROVED"), judged: HEAD, refused: false) }
  end

  # #1626, owner decision (2026-12-25): forward-auto.yml's approval of a forward outlives this judge's refusal of the CHANGE
  # alone (the tree rule judged the same change), while the head and the base are the ones it was given for. Any other
  # refusal, a push, a base move or a retarget dismisses it.
  def tree_verified(commit: HEAD, base: BASE, ref: BASE_REF)
    approval = review(1, APPROVER, "APPROVED", commit, base: base, ref: ref)
    approval.merge("body" => "#{approval['body']} <!-- release-approval:tree-verified -->")
  end

  def test_a_tree_verified_forward_approval_survives_only_a_refusal_that_keeps_it
    forward = "forward/pr-1534-to-develop"
    refusal = lambda do |approval, head_ref, change|
      dismiss(Gh.new(live: HEAD, head_ref: head_ref, reviews: [approval]), judged: HEAD, refused: true, **change).empty?
    end
    kept = ->(approval, head_ref) { refusal.call(approval, head_ref, { keep_verified: true }) }
    refute refusal.call(tree_verified, forward, {}), "any other refusal dismisses it, and a caller that does not say is one"
    refute refusal.call(tree_verified, forward, { keep_verified: false })
    assert kept.call(tree_verified, forward)
    refute kept.call(review(1, APPROVER, "APPROVED", HEAD), forward), "the judge's own approval goes with its refusal"
    refute kept.call(tree_verified(commit: OLD), forward), "a push dismisses it"
    refute kept.call(tree_verified(base: OTHER_BASE), forward), "a base move dismisses it"
    refute kept.call(tree_verified(ref: "release/1.8.0"), forward), "a retarget dismisses it"
    refute kept.call(tree_verified, "back-merge/v1.8.0"), "the marker means nothing on another kind of PR"
    no_base = tree_verified.merge("body" => "<!-- release-approval:tree-verified -->")
    refute kept.call(no_base, forward), "the marker alone names no base"
  end

  # The head moves while the cleanup works. The reviews are listed first, then the head is read before EACH dismissal:
  # HEAD's approval, approved while this run worked, is kept. A head read once at the start (OLD) would call it stale.
  def test_a_successor_approval_made_during_the_cleanup_is_kept
    gh = Gh.new(live: HEAD, live_sequence: [OLD, HEAD],
                reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    # The second pass, on the head it moved to, removes the approval of the old one (#1597). HEAD's is kept by both.
    assert_equal [1], dismiss(gh, judged: OLD, refused: false)
    assert_equal [1], gh.dismissed_ids
  end

  # #1597: a push that lands after an approval was compared leaves it standing on the old head. The head is read again after
  # the pass, and a moved one gets another pass.
  def test_a_push_during_the_last_comparison_gets_another_pass
    gh = Gh.new(live: HEAD, live_sequence: [OLD, HEAD], reviews: [review(1, APPROVER, "APPROVED", OLD)])
    assert_equal [1], dismiss(gh, judged: OLD, refused: false)
    # The head did not move: one pass, one read after it.
    still = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal [], dismiss(still, judged: HEAD, refused: false)
    assert_equal [1, 2], [%r{/reviews\z}, %r{/pulls/7\z}].map { |path| still.calls.count { |args| args.last.match?(path) } }
  end

  # Each pass lists the reviews again: one approved between two passes is seen. The review is dismissed once.
  def test_another_pass_lists_the_reviews_again
    gh = Gh.new(live: HEAD, live_sequence: [OLD, HEAD], reviews: [review(1, APPROVER, "APPROVED", OLD)])
    listings = [[review(1, APPROVER, "APPROVED", OLD)], [review(1, APPROVER, "DISMISSED", OLD), review(2, APPROVER, "APPROVED", OLD)]]
    gh.define_singleton_method(:call) { |args| args.last.end_with?("/reviews") ? JSON.generate([listings.shift]) : super(args) }
    assert_equal [2], dismiss(gh, judged: OLD, refused: false)
  end

  def test_a_head_that_never_settles_fails_the_cleanup_after_a_fixed_number_of_passes
    heads = Array.new(20) { |i| format("%040x", i + 1) }
    gh = Gh.new(live: HEAD, live_sequence: heads, reviews: [review(1, APPROVER, "APPROVED", OLD)])
    assert_raises(RuntimeError) { dismiss(gh, judged: OLD, refused: false) }
    assert_equal ReleaseApproval::Cli::DISMISSAL_PASSES, gh.calls.count { |args| args.last.end_with?("/reviews") }
  end

  # The head moves to a successor after the listing: the approval of the old head goes, the successor's stays.
  def test_an_approval_of_a_head_that_moved_on_is_dismissed_once_the_successor_is_live
    gh = Gh.new(live: HEAD, live_sequence: [HEAD],
                reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [1], dismiss(gh, judged: OLD, refused: false)
  end

  # A stub gh on the PATH that exits nonzero. Its stdout is JSON on purpose: a reply from a failed call must never be
  # used as an answer, and the dismissal's exit status must reach the job as a failure (exit 2).
  STUB = <<~RUBY
    #!/usr/bin/env ruby
    require "json"
    path = ARGV.last
    File.open(ENV.fetch("STUB_LOG"), "a") { |log| log.puts(path) } if path.end_with?("/dismissals")
    if path.end_with?("/dismissals") || (ENV["STUB_FAIL_READ"] == "1" && path.match?(%r{/pulls/7\\z}))
      puts JSON.generate("message" => "refused by the stub")
      exit 1
    end
    if path.match?(%r{/pulls/\\d+\\z})
      puts JSON.generate("head" => { "sha" => ENV.fetch("STUB_LIVE") }, "base" => { "sha" => "#{BASE}", "ref" => "#{BASE_REF}" })
    else
      puts JSON.generate([[{ "id" => 1, "user" => { "login" => "muviss-approver[bot]" }, "state" => "APPROVED",
                             "commit_id" => "#{"b" * 40}" }]])
    end
  RUBY

  # Returns stdout, stderr, the status, and the dismissal paths the stub was asked for.
  def run_dismiss(fail_read: false)
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "gh"), STUB)
      File.chmod(0o755, File.join(dir, "gh"))
      log = File.join(dir, "dismissals")
      File.write(log, "")
      env = { "PATH" => "#{dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "STUB_LIVE" => "a" * 40,
              "APPROVER_LOGIN" => APPROVER, "STUB_FAIL_READ" => fail_read ? "1" : "0", "STUB_LOG" => log }
      out, err, status = Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "dismiss", "7", "a" * 40,
                                        BASE, "develop", "refused")
      [out, err, status, File.read(log).lines.map(&:strip)]
    end
  end

  # The CLI passes the mode on: a refusal of the change alone is the only one that keeps the tree-verified approval.
  def test_the_cli_keeps_a_tree_verified_approval_only_when_told_to
    stub = <<~RUBY
      #!/usr/bin/env ruby
      require "json"
      path = ARGV.last
      if path.end_with?("/dismissals") then puts "{}"
      elsif path.end_with?("/reviews") then puts JSON.generate([[#{tree_verified.inspect}]])
      else puts JSON.generate("state" => "open", "draft" => false, "head" => { "sha" => "#{HEAD}", "ref" => "forward/pr-1534-to-develop" },
                              "base" => { "sha" => "#{BASE}", "ref" => "#{BASE_REF}" })
      end
    RUBY
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "gh"), stub)
      File.chmod(0o755, File.join(dir, "gh"))
      env = { "PATH" => "#{dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "APPROVER_LOGIN" => APPROVER }
      counts = %w[refused-keep-verified refused clean].map do |mode|
        out, = Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "dismiss", "7", HEAD, BASE, BASE_REF, mode)
        out[/dismissed (\d+)/, 1]
      end
      assert_equal %w[0 1 0], counts
    end
  end

  # The CLI: a dismissal whose gh call exits nonzero is a failed job (exit 2), never a silent success.
  def test_the_cli_exits_two_when_the_dismissal_gh_call_exits_nonzero
    out, err, status, asked = run_dismiss
    assert_equal 2, status.exitstatus, err
    refute_includes out, "dismissed"
    assert_includes err, "could not dismiss the approvals on #7"
    assert_equal 1, asked.size, "the stub saw the dismissal it refused"
  end

  # Review on #1558, round 23: the review listing answers (one stale approval), and only the live read of /pulls/7 fails.
  # Nothing is dismissed on an unread target, and the job fails.
  def test_the_cli_exits_two_when_the_live_read_exits_nonzero
    out, err, status, asked = run_dismiss(fail_read: true)
    assert_equal 2, status.exitstatus, err
    refute_includes out, "dismissed"
    assert_equal [], asked, "no dismissal is sent when the live target cannot be read"
  end
  # An approval names the base it was judged against. A refusal of an older head removes the approval on the live head
  # that was judged against another base: the head matches, the base does not.
  def test_a_refusal_removes_an_approval_on_the_live_head_that_was_judged_against_another_base
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", HEAD, base: OTHER_BASE)])
    assert_equal [1], dismiss(gh, judged: OLD, refused: true)
  end

  # A marker written before the branch name was recorded names only the commit. It matches no target that carries a name,
  # so it is dismissed, and the run for the live target approves again with the name recorded.
  def test_an_approval_marked_without_a_branch_name_is_dismissed
    old = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD,
            "body" => "<!-- release-approval: base=#{BASE} -->" }
    gh = Gh.new(live: HEAD, reviews: [old])
    assert_equal [1], dismiss(gh, judged: HEAD, refused: false)
  end

  # Nothing names the base an approval was judged against, so it cannot be shown to stand behind the target. It is
  # dismissed, and the run that judged the live target approves again with its base named.
  def test_an_approval_that_names_no_base_is_dismissed
    no_base = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    gh = Gh.new(live: HEAD, reviews: [no_base])
    assert_equal [1], dismiss(gh, judged: HEAD, refused: false)
  end

end

# The back-merge workflow owns an untouched tagged back-merge (#1558): back-merge.sh decide merges it. The approval judge
# must leave that PR alone: no judgement, no refusal, no dismissal. Both read the same predicate (decide), so they cannot
# disagree about which PRs are theirs.
class BackMergeOwnershipTest < Minitest::Test
  REPO = "muviss/app".freeze
  HEAD = ("a" * 40).freeze
  OTHER = ("b" * 40).freeze
  SLUG = "release-app".freeze
  APPROVER = "muviss-approver[bot]".freeze

  # Answers the reads a back-merge PR needs, and records every write (a dismissal or a comment).
  class Gh
    attr_reader :writes

    # tag_object answers every tag read; tag_objects answers by the tag object's SHA (a nested tag, review on #1558, round 24).
    def initialize(pr:, matching: [], tag_object: nil, tag_objects: {}, reviews: [])
      @pr = pr
      @matching = matching
      @tag_object = tag_object
      @tag_objects = tag_objects
      @reviews = reviews
      @writes = []
    end

    def call(args)
      path = args.last
      return (@writes << args) && "{}" if args.include?("-X") || args.include?("--method")
      return JSON.generate(@pr) if path.match?(%r{/pulls/\d+\z})
      return JSON.generate(@matching) if path.include?("/git/matching-refs/")
      return JSON.generate(@tag_objects.fetch(path.split("/").last) { @tag_object }) if path.include?("/git/tags/")
      return JSON.generate([@reviews]) if path.end_with?("/reviews")

      raise "no answer for #{path}"
    end
  end

  def pr(head: HEAD, ref: "back-merge/v1.2.3", base: "develop", author: "#{SLUG}[bot]")
    { "number" => 7, "head" => { "sha" => head, "ref" => ref, "repo" => { "full_name" => REPO } },
      "base" => { "ref" => base, "sha" => BASE_SHA }, "user" => { "login" => author } }
  end

  BASE_SHA = ("d" * 40).freeze

  def tag_at(sha, ref: "refs/tags/v1.2.3", type: "commit")
    [{ "ref" => ref, "object" => { "type" => type, "sha" => sha } }]
  end

  def cli(gh)
    ReleaseApproval::Cli.new(repo: REPO, runner: gh)
  end

  def with_slug(value = SLUG)
    old = ENV["RELEASE_APP_SLUG"]
    ENV["RELEASE_APP_SLUG"] = value
    yield
  ensure
    ENV["RELEASE_APP_SLUG"] = old
  end

  def test_an_untouched_tagged_back_merge_is_owned_and_the_judge_returns_not_mine_without_a_write
    gh = Gh.new(pr: pr, matching: tag_at(HEAD), reviews: [{ "id" => 1, "user" => { "login" => APPROVER },
                                                            "state" => "APPROVED", "commit_id" => OTHER }])
    with_slug do
      assert cli(gh).owned_pr?(7, HEAD)
      assert_equal :not_mine, cli(gh).check(7, HEAD)
    end
    assert_empty gh.writes, "an owned PR must not be refused, dismissed or commented on"
  end

  # Review on #1558, round 11: the run read `owned` while the PR was retargeted away from develop (not owned), and it is
  # back on develop, owned, when the cleanup runs. back-merge-auto's approval (no base marker) must stay: the cleanup reads
  # ownership on its own live read. Clean and refused alike.
  def test_the_cleanup_leaves_the_approval_on_a_pr_that_is_owned_at_the_cleanup
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    [false, true].each do |refused|
      gh = Gh.new(pr: pr, matching: tag_at(HEAD), reviews: [approval])
      dismissed = with_slug do
        cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "develop",
                                     refused: refused)
      end
      assert_equal [], dismissed
      assert_empty gh.writes, "an owned PR's approval is never dismissed (refused: #{refused})"
    end
  end

  # The same approval on a PR that is not owned at the cleanup (its tag names another commit) is dismissed as before.
  def test_the_cleanup_still_dismisses_an_unmarked_approval_on_a_pr_that_is_not_owned
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    gh = Gh.new(pr: pr, matching: tag_at(OTHER), reviews: [approval])
    dismissed = with_slug do
      cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "develop",
                                   refused: false)
    end
    assert_equal [1], dismissed
  end

  # Review on #1558, round 14: without RELEASE_APP_SLUG the approver cannot tell that an untouched tagged back-merge is
  # back-merge-auto's, so it judges and refuses it. Its cleanup must still keep that workflow's approval (on the head, with
  # no base marker), on a refusal and on a clean dismissal alike.
  def unknown_slug_dismissal(matching:, approval:, refused:)
    gh = Gh.new(pr: pr, matching: matching, reviews: [approval])
    dismissed = with_slug(nil) do
      cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "develop",
                                   refused: refused)
    end
    [dismissed, gh.writes]
  end

  def test_without_the_slug_the_cleanup_keeps_the_back_merge_workflows_approval_on_an_untouched_tagged_head
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    [false, true].each do |refused|
      dismissed, writes = unknown_slug_dismissal(matching: tag_at(HEAD), approval: approval, refused: refused)
      assert_equal [], dismissed
      assert_empty writes, "an approval whose owner cannot be read is never dismissed (refused: #{refused})"
    end
  end

  def test_without_the_slug_an_unmarked_approval_on_an_untagged_head_is_still_dismissed
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    assert_equal [1], unknown_slug_dismissal(matching: tag_at(OTHER), approval: approval, refused: false).first
  end

  # The judge's own approvals carry the base marker: one the live target does not stand behind still goes.
  def test_without_the_slug_a_marked_approval_on_an_old_head_is_still_dismissed
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => OTHER,
                 "body" => "<!-- release-approval: base=#{BASE_SHA} ref=develop -->" }
    assert_equal [1], unknown_slug_dismissal(matching: tag_at(HEAD), approval: approval, refused: false).first
  end

  # An unmarked approval on an earlier head is not the one back-merge-auto posted for the tagged head: it goes.
  def test_without_the_slug_an_unmarked_approval_on_an_old_head_is_still_dismissed
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => OTHER, "body" => "" }
    assert_equal [1], unknown_slug_dismissal(matching: tag_at(HEAD), approval: approval, refused: false).first
  end

  # Review on #1558, round 17: a back-merge retargeted from develop to main (head unchanged) is not judged, and the workflow
  # runs this clean dismissal for it with the listing's base. Every approver approval judged against develop goes, the
  # judge's marked one and back-merge-auto's unmarked one alike (the PR is not owned off develop); a person's is not touched.
  def test_a_back_merge_retargeted_to_main_loses_the_approvals_judged_against_develop
    marked = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD,
               "body" => "<!-- release-approval: base=#{BASE_SHA} ref=develop -->" }
    unmarked = { "id" => 2, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    person = { "id" => 3, "user" => { "login" => "ann" }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    gh = Gh.new(pr: pr(base: "main"), matching: tag_at(HEAD), reviews: [marked, unmarked, person])
    dismissed = with_slug do
      cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "main",
                                   refused: false)
    end
    assert_equal [1, 2], dismissed
  end

  # The same call when the PR is back on develop and owned by the live read: back-merge-auto's approval stays.
  def test_a_retargeted_back_merge_that_is_back_on_develop_and_owned_keeps_its_approval
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    gh = Gh.new(pr: pr, matching: tag_at(HEAD), reviews: [approval])
    dismissed = with_slug do
      cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "main",
                                   refused: false)
    end
    assert_equal [], dismissed
    assert_empty gh.writes
  end

  # With the slug set the rule is the ownership one: a person's tagged back-merge is not owned, and its approval goes.
  def test_with_the_slug_a_persons_tagged_back_merge_loses_an_unmarked_approval
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    gh = Gh.new(pr: pr(author: "ann"), matching: tag_at(HEAD), reviews: [approval])
    dismissed = with_slug do
      cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "develop",
                                   refused: true)
    end
    assert_equal [1], dismissed
  end

  def test_an_annotated_tag_is_followed_to_the_commit_it_names
    gh = Gh.new(pr: pr, matching: tag_at(("t" * 40), type: "tag"), tag_object: { "object" => { "type" => "commit", "sha" => HEAD } })
    with_slug { assert cli(gh).owned_pr?(7, HEAD) }
  end

  # Review on #1558, round 24: a tag of a tag is peeled to its commit, as back-merge.sh's `^{commit}` peels it, by the
  # ownership check and by the missing-slug cleanup alike. One level only gave the inner tag's SHA, so the PR looked
  # unowned here and owned to the back-merge workflow.
  OUTER = ("1" * 40).freeze
  INNER = ("2" * 40).freeze
  NESTED = { OUTER => { "object" => { "type" => "tag", "sha" => INNER } },
             INNER => { "object" => { "type" => "commit", "sha" => HEAD } } }.freeze

  def test_a_tag_of_a_tag_is_peeled_to_its_commit
    gh = Gh.new(pr: pr, matching: tag_at(OUTER, type: "tag"), tag_objects: NESTED)
    with_slug { assert cli(gh).owned_pr?(7, HEAD) }
  end

  def test_without_the_slug_the_cleanup_peels_a_tag_of_a_tag_too
    approval = { "id" => 1, "user" => { "login" => APPROVER }, "state" => "APPROVED", "commit_id" => HEAD, "body" => "" }
    gh = Gh.new(pr: pr, matching: tag_at(OUTER, type: "tag"), tag_objects: NESTED, reviews: [approval])
    dismissed = with_slug(nil) do
      cli(gh).dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: BASE_SHA, judged_ref: "develop",
                                   refused: true)
    end
    assert_equal [], dismissed
    assert_empty gh.writes
  end

  def test_a_tag_that_names_no_commit_leaves_the_pr_to_the_judge
    tree = { OUTER => { "object" => { "type" => "tree", "sha" => HEAD } } }
    gh = Gh.new(pr: pr, matching: tag_at(OUTER, type: "tag"), tag_objects: tree)
    with_slug { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_a_tag_chain_that_never_reaches_a_commit_fails_the_read
    loop_tag = { OUTER => { "object" => { "type" => "tag", "sha" => OUTER } } }
    gh = Gh.new(pr: pr, matching: tag_at(OUTER, type: "tag"), tag_objects: loop_tag)
    error = assert_raises(RuntimeError) { with_slug { cli(gh).owned_pr?(7, HEAD) } }
    assert_includes error.message, "nested more than"
  end

  # Review on #1558, round 25: the bound counts lookups, and the answer of the last allowed one is read. A chain of
  # TAG_PEEL_LIMIT tag objects reaches its commit on the last lookup and is owned; one more tag object fails the read.
  def tag_chain(depth)
    shas = (1..depth).map { |i| format("%040x", i + 0xabc) }
    objects = shas.each_with_index.to_h do |sha, i|
      [sha, { "object" => i + 1 < depth ? { "type" => "tag", "sha" => shas[i + 1] } : { "type" => "commit", "sha" => HEAD } }]
    end
    Gh.new(pr: pr, matching: tag_at(shas.first, type: "tag"), tag_objects: objects)
  end

  def test_a_commit_reached_on_the_last_allowed_tag_lookup_is_the_tags_commit
    with_slug { assert cli(tag_chain(ReleaseApproval::Cli::TAG_PEEL_LIMIT)).owned_pr?(7, HEAD) }
  end

  def test_a_tag_chain_one_lookup_past_the_bound_fails_the_read
    error = assert_raises(RuntimeError) { with_slug { cli(tag_chain(ReleaseApproval::Cli::TAG_PEEL_LIMIT + 1)).owned_pr?(7, HEAD) } }
    assert_includes error.message, "nested more than"
  end

  def test_a_tag_on_another_commit_leaves_the_pr_to_the_judge
    gh = Gh.new(pr: pr, matching: tag_at(OTHER))
    with_slug { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_a_missing_tag_leaves_the_pr_to_the_judge
    with_slug { refute cli(Gh.new(pr: pr, matching: [])).owned_pr?(7, HEAD) }
  end

  # matching-refs is a prefix match: a release candidate's tag is not the version's tag.
  def test_a_candidate_tag_is_not_the_version_tag
    gh = Gh.new(pr: pr, matching: tag_at(HEAD, ref: "refs/tags/v1.2.3-rc1"))
    with_slug { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_a_back_merge_opened_by_a_person_is_not_owned
    gh = Gh.new(pr: pr(author: "ann"), matching: tag_at(HEAD))
    with_slug { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_a_head_that_moved_past_the_judged_sha_is_not_owned
    gh = Gh.new(pr: pr(head: OTHER), matching: tag_at(HEAD))
    with_slug { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_a_pr_into_a_release_branch_is_not_owned_by_the_back_merge_workflow
    gh = Gh.new(pr: pr(base: "main"), matching: tag_at(HEAD))
    with_slug { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_without_the_release_app_slug_nothing_is_owned
    gh = Gh.new(pr: pr, matching: tag_at(HEAD))
    with_slug(nil) { refute cli(gh).owned_pr?(7, HEAD) }
  end

  def test_the_legacy_predicate_merges_the_same_pr_it_is_asked_about
    verdict, status = Open3.capture2(
      { "BASE_REF" => "develop", "HEAD_REF" => "back-merge/v1.2.3", "SAME_REPO" => "true", "AUTHOR" => "#{SLUG}[bot]",
        "APP_LOGIN" => "#{SLUG}[bot]", "HEAD_SHA" => HEAD, "TESTED_SHA" => HEAD, "TAGGED_SHA" => HEAD },
      File.expand_path("../../scripts/release/back-merge.sh", __dir__), "decide"
    )
    assert status.success?
    assert_equal "merge", verdict.lines.last.strip
  end
end

# The judge step recomputes a sync merge with commit-tree, so it carries a step-scoped identity; a fresh checkout has none.
# Read from the workflow's text, like the ownership order below (#1577 review).
class ApproverJudgeIdentityTest < Minitest::Test
  def judge_env
    workflow = YAML.load_file(File.expand_path("../../.github/workflows/release-pr-approve.yml", __dir__))
    steps = workflow.fetch("jobs").values.flat_map { |job| job.fetch("steps", []) }
    step = steps.find { |s| s["run"].to_s.include?("release_approval.rb check") } or flunk "no judge step"
    step.fetch("env", {})
  end

  def test_the_judge_step_names_its_own_author_and_committer
    env = judge_env
    %w[GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL].each do |key|
      assert env[key].to_s.length.positive?, "the judge step must set #{key}"
      refute_includes env[key].to_s, "${{", "#{key} is a literal, not a caller's expression"
    end
  end
end

# The approver job checks ownership before it judges, refuses or dismisses anything, and treats "not mine" (exit 3) as a
# skip. Read from the workflow's own text: a reorder fails here, not in a rare race on a live PR.
class ApproverOwnershipOrderTest < Minitest::Test
  def judge_step
    workflow = YAML.load_file(File.expand_path("../../.github/workflows/release-pr-approve.yml", __dir__))
    runs = workflow.fetch("jobs").values.flat_map { |job| job.fetch("steps", []).filter_map { |step| step["run"] } }
    runs.find { |run| run.include?("release_approval.rb check") } or flunk "no judge step"
  end

  # The judged path: after the target filter, ownership is read before any dismissal. The filter's retarget arm (below)
  # dismisses before that read, and relies on dismiss_approvals reading ownership on its own live read.
  def test_the_ownership_check_runs_before_the_first_dismissal
    text = judge_step
    filter = text.index('case "$base:$ref" in') or flunk "no target filter"
    filter_end = text.index("esac", filter) or flunk "no target filter"
    owned = text.index("release_approval.rb owned")
    assert owned, "the judge step must ask whether the back-merge workflow owns the PR"
    assert filter_end < owned, "ownership is read on the judged path, after the target filter"
    first = text.index('dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean', filter_end)
    assert owned < first, "ownership must be read before any clean dismissal on the judged path"
  end

  # Review on #1558, round 17: a release-shaped head on a base the rule does not judge (a back-merge retargeted from develop
  # to main, head unchanged) is not skipped silently. Its arm comes after the judged targets and before the catch-all, runs
  # a clean dismissal (never a refusal), and moves on.
  def test_a_retargeted_release_head_is_dismissed_clean_before_the_catch_all_skip
    text = judge_step
    filter = text[/case "\$base:\$ref" in.*?esac/m] or flunk "no target filter"
    judged = filter.index("develop:back-merge/*|") or flunk "no judged targets"
    arm = filter.index("*:release/*|*:hotfix/*|*:back-merge/*|*:sync/main-into-release-*)") or flunk "no arm for a retargeted release head"
    catch_all = filter.index("*) echo") or flunk "no catch-all"
    assert judged < arm && arm < catch_all, "the retarget arm must sit between the judged targets and the catch-all"
    body = filter[arm...catch_all]
    assert_includes body, %(dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean)
    refute_includes body, "refused", "a target this rule does not judge is never refused"
    assert_includes body, "continue"
  end

  # The same for a main-into-release sync: judged only into release/*, and dismissed clean when it is retargeted elsewhere.
  def test_a_retargeted_sync_head_is_dismissed_clean_after_its_judged_arm
    filter = judge_step[/case "\$base:\$ref" in.*?esac/m] or flunk "no target filter"
    judged = filter.index("release/*:sync/main-into-release-*) ;;") or flunk "no judged sync target"
    arm = filter.index("|*:sync/main-into-release-*)") or flunk "no dismissal arm for a retargeted sync head"
    catch_all = filter.index("*) echo") or flunk "no catch-all"
    assert judged < arm && arm < catch_all, "a sync into release/* is judged first; a retargeted one is dismissed, not skipped"
  end

  def test_an_empty_slug_is_logged_not_silent
    assert_includes judge_step, "RELEASE_APP_SLUG is empty"
  end

  def test_not_mine_is_a_skip_before_the_refusal_branch
    text = judge_step
    assert text.index('"$status" -eq 3'), "exit 3 (not mine) must be handled"
    assert text.index('"$status" -eq 3') < text.index('"$status" -gt 1'), "exit 3 must not reach the refusal branch"
  end
end

# gemfile: ruby ">= 3.1". Set is autoloaded only from 3.2, and some APIs are newer still: a fastlane file must work on 3.1.
class RubyFloorTest < Minitest::Test
  FILES = Dir[File.expand_path("../*.rb", __dir__)].freeze

  def test_a_file_that_uses_set_requires_it
    FILES.each do |path|
      next unless File.read(path).match?(/\bto_set\b|\bSet\.|\bSet\[/)

      assert_match(/^require "set"$/, File.read(path), "#{File.basename(path)} uses Set without require \"set\" (Ruby 3.1)")
    end
  end

  def test_no_api_newer_than_ruby_31_is_used
    FILES.each do |path|
      text = File.read(path)
      ["Data.define", "bytesplice"].each do |api|
        refute text.include?(api), "#{File.basename(path)} uses #{api}, which needs Ruby 3.2"
      end
    end
  end
end

# The approve step's last gate (#1558, round 5): a PR retargeted after the judgement is a different PR, so its approvals
# are dismissed before anything is approved. The fake serves the PR (the last read repeats) and records every dismissal.
class RetargetTest < Minitest::Test
  BASE_SHA = ("d" * 40).freeze
  MAIN_SHA = ("e" * 40).freeze
  REPO = "muviss/app".freeze
  APPROVER = "muviss-approver[bot]".freeze
  HEAD = ("a" * 40).freeze
  OLD = ("b" * 40).freeze

  class Gh
    attr_reader :dismissed

    def initialize(pulls:, reviews: [], fail_dismissal: false)
      @pulls = pulls.dup
      @reviews = reviews
      @fail_dismissal = fail_dismissal
      @dismissed = []
    end

    def call(args)
      path = args.last
      if path.end_with?("/dismissals")
        raise "gh exited 1" if @fail_dismissal

        @dismissed << path[%r{reviews/(\d+)/dismissals}, 1].to_i
        return "{}"
      end
      return JSON.generate(next_pull) if path.match?(%r{/pulls/\d+\z})
      return JSON.generate([@reviews]) if path.end_with?("/reviews")

      raise "no answer for #{path}"
    end

    def next_pull
      @pulls.size > 1 ? @pulls.shift : @pulls.first
    end
  end

  def pr(head:, base:)
    sha = base == "main" ? MAIN_SHA : BASE_SHA
    { "state" => "open", "draft" => false, "head" => { "sha" => head }, "base" => { "ref" => base, "sha" => sha } }
  end

  def review(id, login, state, commit, base: BASE_SHA, ref: "develop")
    { "id" => id, "user" => { "login" => login }, "state" => state, "commit_id" => commit,
      "body" => "<!-- release-approval: base=#{base} ref=#{ref} -->" }
  end

  def state_of(gh, head: HEAD, base: BASE_SHA, ref: "develop")
    ReleaseApproval::Cli.new(repo: REPO, runner: gh).target_state(7, judged_head: head, judged_base: base, judged_ref: ref,
                                                                 approver: APPROVER)
  end

  # A base changed: every approval the approver holds is dismissed, whatever head it names. A person's is left alone.
  def test_a_retargeted_pr_dismisses_every_approver_approval
    reviews = [review(1, APPROVER, "APPROVED", HEAD), review(2, APPROVER, "APPROVED", OLD), review(3, "ann", "APPROVED", HEAD)]
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main")], reviews: reviews)
    assert_equal :base_moved, state_of(gh)
    assert_equal [1, 2], gh.dismissed
  end

  # The head AND the base moved: the approval on the live head was judged against another base too, so it goes as well.
  def test_a_retarget_with_a_moved_head_dismisses_the_approval_on_the_live_head_too
    reviews = [review(1, APPROVER, "APPROVED", HEAD), review(2, APPROVER, "APPROVED", OLD)]
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main")], reviews: reviews)
    assert_equal :base_moved, state_of(gh, head: OLD, base: BASE_SHA)
    assert_equal [1, 2], gh.dismissed
  end

  # Only the head moved: the caller dismisses what the new head does not stand behind, so nothing is dismissed here.
  def test_a_head_that_moved_alone_is_left_to_the_caller
    gh = Gh.new(pulls: [pr(head: OLD, base: "develop")], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :head_moved, state_of(gh)
    assert_equal [], gh.dismissed
  end

  def test_an_unchanged_target_is_current_and_dismisses_nothing
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop")], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :current, state_of(gh)
    assert_equal [], gh.dismissed
  end

  # The judge is given the base the listing read. A PR already on another base is stale before anything is judged.
  def test_a_pr_on_another_base_than_the_listing_read_is_stale_before_judging
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main")])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE_SHA) }
    assert_equal :stale, result
    assert_includes err, "the base is main at #{MAIN_SHA}"
    assert_no_rerun_promise(err)
  end

  # A dismissal that fails raises: the approval is not made on top of a stale one.
  def test_a_failed_dismissal_on_a_retarget_raises
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main")], reviews: [review(1, APPROVER, "APPROVED", HEAD)], fail_dismissal: true)
    assert_raises(RuntimeError) { state_of(gh) }
  end
  # The base branch keeps its name while its commit moves: the judged commit is what is compared, not the name.
  def test_a_base_commit_that_moved_under_the_same_name_is_a_base_change
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop")], reviews: [review(1, APPROVER, "APPROVED", HEAD, base: MAIN_SHA)])
    assert_equal :base_moved, state_of(gh, head: HEAD, base: MAIN_SHA)
    assert_equal [1], gh.dismissed
  end

  def test_check_reports_a_base_commit_that_moved_under_the_same_name_as_stale
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop")])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: MAIN_SHA) }
    assert_equal :stale, result
    assert_includes err, "the base is develop at #{BASE_SHA}"
  end

  # A stale run judged an older base. The approval that stands behind the live target is not dismissed by its refusal.
  def test_a_stale_run_keeps_the_approval_that_matches_the_live_target
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop")], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :base_moved, state_of(gh, head: HEAD, base: MAIN_SHA)
    assert_equal [], gh.dismissed
  end

  # A base that moves away and returns to the judged commit on the judged name is the same target again: the approval that
  # matches it stands. The base-moved path is not a refusal, so it does not dismiss the approval on the judged head.
  def test_a_base_that_returns_to_the_judged_target_keeps_the_approval_that_matches_it
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main"), pr(head: HEAD, base: "develop")],
                reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :base_moved, state_of(gh)
    assert_equal [], gh.dismissed
  end

  # A PR retargeted to another branch that points at the same commit is another target: the branch name is part of it.
  # The workflow's clean dismissal for a sync head retargeted from release/1.8.0 to main (head unchanged): the approval
  # judged against the release branch goes, a person's stays.
  def test_a_sync_retargeted_off_its_release_branch_loses_the_approval_judged_there
    reviews = [review(1, APPROVER, "APPROVED", HEAD, ref: "release/1.8.0"), review(2, "ann", "APPROVED", HEAD)]
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main")], reviews: reviews)
    dismissed = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
                                    .dismiss_approvals(7, approver: APPROVER, judged_head: HEAD, judged_base: MAIN_SHA,
                                                          judged_ref: "main", refused: false)
    assert_equal [1], dismissed
  end

  def test_a_retarget_to_another_branch_at_the_same_commit_is_a_base_change
    gh = Gh.new(pulls: [pr(head: HEAD, base: "release/1.8.0")], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :base_moved, state_of(gh)
    assert_equal [1], gh.dismissed
  end

  # A closed or draft PR is not approvable whatever its SHAs say: the still gate reports :not_open and nothing is dismissed.
  def test_a_draft_pr_with_the_judged_target_is_not_open
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop").merge("draft" => true)], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :not_open, state_of(gh)
    assert_equal [], gh.dismissed
  end

  def test_a_closed_pr_with_the_judged_target_is_not_open
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop").merge("state" => "closed")], reviews: [])
    assert_equal :not_open, state_of(gh)
  end

  # Review on #1558, round 28: a PR made a draft after its base moved is never listed for judging again, so the gate's
  # base-moved cleanup runs before it reports :not_open. The approval judged against the old base goes; one that matches
  # the live target stays.
  def test_a_draft_on_a_moved_base_commit_dismisses_the_approval_judged_against_the_old_base
    reviews = [review(1, APPROVER, "APPROVED", HEAD, base: MAIN_SHA), review(2, APPROVER, "APPROVED", HEAD)]
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop").merge("draft" => true)], reviews: reviews)
    assert_equal :not_open, state_of(gh, base: MAIN_SHA)
    assert_equal [1], gh.dismissed
  end

  def test_a_draft_retargeted_to_another_branch_dismisses_the_approval_judged_against_the_old_one
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main").merge("draft" => true)], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :not_open, state_of(gh)
    assert_equal [1], gh.dismissed
  end

  # Review on #1558, round 29 (#1636): a draft whose head alone moved is not judged either, so the gate's clean dismissal
  # runs whatever moved. The approval on the old head goes; one on the live head and base stays.
  def test_a_draft_whose_head_alone_moved_dismisses_the_approval_on_the_old_head
    reviews = [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)]
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop").merge("draft" => true)], reviews: reviews)
    assert_equal :not_open, state_of(gh, head: OLD)
    assert_equal [1], gh.dismissed
  end

  # A closed PR is left alone: nothing is approved, and nothing is dismissed on it.
  def test_a_closed_pr_whose_head_moved_dismisses_nothing
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop").merge("state" => "closed")], reviews: [review(1, APPROVER, "APPROVED", OLD)])
    assert_equal :not_open, state_of(gh, head: OLD)
    assert_equal [], gh.dismissed
  end

  def test_a_closed_pr_on_a_moved_base_dismisses_nothing
    gh = Gh.new(pulls: [pr(head: HEAD, base: "main").merge("state" => "closed")], reviews: [review(1, APPROVER, "APPROVED", HEAD)])
    assert_equal :not_open, state_of(gh)
    assert_equal [], gh.dismissed
  end

  # An open, non-draft PR with the judged target is still current.
  def test_an_open_pr_with_the_judged_target_is_current
    gh = Gh.new(pulls: [pr(head: HEAD, base: "develop")], reviews: [])
    assert_equal :current, state_of(gh)
  end
end

# The approve step reads the judged base and runs the still gate before it submits (the workflow's own text).
class ApproverRetargetOrderTest < Minitest::Test
  def step_run
    workflow = YAML.load_file(File.expand_path("../../.github/workflows/release-pr-approve.yml", __dir__))
    workflow.fetch("jobs").values.flat_map { |job| job.fetch("steps", []).filter_map { |step| step["run"] } }
            .find { |run| run.include?("release_approval.rb check") } or flunk "no judge step"
  end

  # Runs the approve step as the runner does (bash -e, `set -euo pipefail` inside) with fake `gh` and `ruby` on PATH, so the
  # order of its calls is what is tested, not the order of its text (#1609). `ruby` answers by subcommand and logs the
  # base commit that reaches `check` and `still`; `gh` logs a review POST. Extra fake behaviour comes through `still_codes`
  # (the exit codes `still` returns, one per call, the last one repeating).
  # check_code is the judge's exit code. put_fails makes every dismissal PUT fail, and review_state is what a saved review then reads as. The step runs in its own
  # directory, with the repository's scripts linked in, so the files it writes do not land in the checkout.
  def run_approve_step(still_codes:, review_post_id: "901", put_fails: false, review_state: "APPROVED", check_code: 0)
    require "tmpdir"
    Dir.mktmpdir do |dir|
      File.symlink(File.join(REPO_ROOT_FOR_STEP, "scripts"), File.join(dir, "scripts"))
      bin = File.join(dir, "bin")
      Dir.mkdir(bin)
      calls = File.join(dir, "calls.log")
      File.write(calls, "")
      File.write(File.join(dir, "still_codes"), still_codes.join("\n") + "\n")
      ruby = <<~SH
        #!/bin/sh
        sub="$2"
        case "$sub" in
          owned) echo "ruby owned" >> "$CALLS"; exit 1 ;;
          dismiss) echo "ruby dismiss $3 $4 $5 $6 $7" >> "$CALLS"; exit 0 ;;
          check) echo "ruby check base=$6" >> "$CALLS"; exit "$CHECK_CODE" ;;
          still)
            code="$(head -n 1 "$STILL_FILE")"
            [ "$(wc -l < "$STILL_FILE")" -gt 1 ] && sed -i.bak 1d "$STILL_FILE"
            echo "ruby still base=$6 -> $code" >> "$CALLS"; exit "$code" ;;
        esac
        exit 0
      SH
      gh = <<~SH
        #!/bin/sh
        case "$*" in
          *"-X POST"*) echo "gh POST $*" >> "$CALLS"; echo "$REVIEW_ID"; exit 0 ;;
          *"-X PUT"*) echo "gh PUT $*" >> "$CALLS"; exit "$PUT_STATUS" ;;
          *"commits/"*"/pulls"*) printf '7\tforward/pr-1-to-develop\tdevelop\tbase111\tfalse\n'; exit 0 ;;
          *"pulls/7 --jq .head.sha"*) echo "$HEAD_SHA"; exit 0 ;;
          *"pulls/7/reviews/"*) echo "$REVIEW_STATE"; exit 0 ;;
          *) exit 0 ;;
        esac
      SH
      { "ruby" => ruby, "gh" => gh }.each do |tool, body|
        path = File.join(bin, tool)
        File.write(path, body)
        File.chmod(0o755, path)
      end
      env = { "PATH" => "#{bin}:#{ENV['PATH']}", "CALLS" => calls, "STILL_FILE" => File.join(dir, "still_codes"),
              "GH_REPO" => "o/r", "HEAD_SHA" => "head222", "APPROVER_LOGIN" => "app[bot]", "RELEASE_APP_SLUG" => "rel",
              "GITHUB_STEP_SUMMARY" => File.join(dir, "summary"), "REVIEW_ID" => review_post_id, "GH_TOKEN" => "x",
              "PUT_STATUS" => put_fails ? "1" : "0", "REVIEW_STATE" => review_state, "CHECK_CODE" => check_code.to_s }
      _out, err, status = Open3.capture3(env, "bash", "-e", "-c", step_run, chdir: dir)
      [status, File.readlines(calls, chomp: true), err]
    end
  end
  REPO_ROOT_FOR_STEP = File.expand_path("../..", __dir__)

  # #1626: each refusal reaches the cleanup as what it is, and neither is approved. An exit the step does not know fails the job
  # with the clean cleanup, as before.
  def test_each_kind_of_refusal_reaches_the_cleanup_as_itself
    { 1 => "refused", 8 => "refused-keep-verified" }.each do |code, mode|
      status, calls, err = run_approve_step(still_codes: [0], check_code: code)
      assert status.success?, err
      assert_equal "ruby dismiss 7 head222 base111 develop #{mode}", calls.last
      refute(calls.any? { |c| c.start_with?("gh POST") }, calls.to_s)
    end
    status, calls, = run_approve_step(still_codes: [0], check_code: 9)
    refute status.success?
    assert_equal "ruby dismiss 7 head222 base111 develop clean", calls.last
  end

  def test_a_failing_still_gate_posts_no_approval_when_the_step_runs
    status, calls, err = run_approve_step(still_codes: [3])
    assert status.success?, err
    assert_includes calls, "ruby still base=base111 -> 3", "the gate ran against the judged base commit"
    assert_includes calls, "ruby check base=base111"
    refute(calls.any? { |c| c.start_with?("gh POST") }, "a refused gate must not reach the review POST: #{calls}")
  end

  # #1613: a PR closed or made a draft after the final read still gets the POST, so the step reads it again after and
  # dismisses the review it just posted by its id.
  def test_a_pr_closed_after_the_final_read_has_its_new_approval_dismissed
    status, calls, err = run_approve_step(still_codes: [0, 4], review_post_id: "901")
    assert status.success?, err
    assert_equal 1, calls.count { |c| c.start_with?("gh POST") }
    assert(calls.any? { |c| c.start_with?("gh PUT") && c.include?("reviews/901/dismissals") }, calls.to_s)
  end

  # #1585: the gate after the POST may have dismissed the review itself, so the second dismissal is refused by GitHub.
  def test_a_new_approval_that_is_dismissed_already_does_not_fail_the_step
    status, _calls, err = run_approve_step(still_codes: [0, 4], put_fails: true, review_state: "DISMISSED")
    assert status.success?, err
    status, = run_approve_step(still_codes: [0, 4], put_fails: true, review_state: "APPROVED")
    refute status.success?, "an approval still standing on a closed or draft PR fails the job"
  end

  def test_a_pr_still_open_after_the_post_keeps_its_approval
    status, calls, err = run_approve_step(still_codes: [0, 0])
    assert status.success?, err
    refute(calls.any? { |c| c.start_with?("gh PUT") }, calls.to_s)
  end

  def test_a_passing_still_gate_posts_exactly_one_approval_when_the_step_runs
    status, calls, err = run_approve_step(still_codes: [0])
    assert status.success?, err
    assert_equal 1, calls.count { |c| c.start_with?("gh POST") }, calls.to_s
    assert calls.index("ruby still base=base111 -> 0") < calls.index { |c| c.start_with?("gh POST") }, "gate before POST"
  end

  # Review on #1558, round 29 (#1636): open drafts are listed, and a release-shaped draft gets the clean dismissal only,
  # before any ownership read, judgement or approval. Closed PRs stay out of the listing.
  def test_a_release_shaped_draft_is_listed_and_only_cleaned_up
    text = step_run
    listing = text[/--jq '([^']*)'/, 1] or flunk "no listing"
    assert_includes listing, 'select(.state == "open" and'
    refute_includes listing, ".draft == false", "drafts are listed"
    assert_includes listing, ".draft] | @tsv"
    branch = text.index('if [ "$draft" != false ]; then') or flunk "no draft branch"
    clean = text.index('dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean', branch)
    assert clean, "a draft gets the clean dismissal"
    draft_block = text[branch..text.index("continue", branch) + "continue".size]
    assert_includes draft_block, "continue", "a draft is never judged"
    refute_includes draft_block, "refused"
    assert branch < text.index("release_approval.rb owned"), "drafts leave before the ownership read and the judgement"
  end

  def sweep_step
    workflow = YAML.load_file(File.expand_path("../../.github/workflows/release-pr-approve.yml", __dir__))
    workflow.dig("jobs", "approve", "steps").find { |step| step["name"] == "Withdraw stale approvals on the open drafts" } or flunk "no sweep step"
  end

  # #1636: the sweep covers the heads of the draft arm, runs whatever the judge step did, and only ever dismisses clean.
  def test_the_draft_sweep_covers_the_draft_arm_and_only_dismisses_clean
    draft_arm = step_run[/case "\$ref" in\n\s*([^\n)]+)\)/, 1]
    assert_equal draft_arm, sweep_step["run"][/case "\$ref" in\n\s*([^\n)]+)\)/, 1]
    assert_includes sweep_step["if"], "!cancelled()"
    assert_includes sweep_step["run"], "select(.draft and .head.repo.full_name == env.GH_REPO)"
    refute_match(/refused|-X POST|release_approval.rb check/, sweep_step["run"])
  end

  # A failure on one draft does not stop the others, and still fails the step. Other drafts are not this rule's.
  def test_the_draft_sweep_cleans_every_release_shaped_draft
    Dir.mktmpdir do |dir|
      File.symlink(File.join(REPO_ROOT_FOR_STEP, "scripts"), File.join(dir, "scripts"))
      calls = File.join(dir, "calls.log")
      File.write(File.join(dir, "gh"), "#!/bin/sh\nprintf '3\\tforward/pr-1-to-develop\\th3\\tdevelop\\tb3\\n4\\tfeat/x\\th4\\tdevelop\\tb4\\n5\\trelease/1.8.0\\th5\\tmain\\tb5\\n'\n")
      File.write(File.join(dir, "ruby"), "#!/bin/sh\nshift\necho \"$*\" >> \"$CALLS\"\n[ \"$2\" != \"$FAILS\" ]\n")
      %w[gh ruby].each { |tool| File.chmod(0o755, File.join(dir, tool)) }
      run = lambda do |fails|
        File.write(calls, "")
        env = { "PATH" => "#{dir}:#{ENV['PATH']}", "CALLS" => calls, "FAILS" => fails, "GH_REPO" => "o/r" }
        _out, _err, status = Open3.capture3(env, "bash", "-e", "-c", sweep_step["run"], chdir: dir)
        [status.exitstatus, File.readlines(calls, chomp: true)]
      end
      both = ["dismiss 3 h3 b3 develop clean", "dismiss 5 h5 b5 main clean"]
      assert_equal [0, both], run.call("none")
      assert_equal [1, both], run.call("3")
    end
  end

  # Every head the judge accepts when it is ready gets the clean dismissal when it is a draft, a sync PR included: otherwise a
  # sync draft listed by a run for its head keeps an approval its live target does not stand behind (#1636).
  def test_every_judged_head_is_cleaned_up_as_a_draft
    text = step_run
    draft_arm = text[/case "\$ref" in\n\s*([^\n)]+)\)/, 1] or flunk "no draft arm"
    judged_arm = text[/case "\$base:\$ref" in\n\s*([^\n)]+)\)/, 1] or flunk "no judged arm"
    judged = judged_arm.split("|").map { |pattern| pattern.split(":", 2).last }.uniq
    assert_includes judged, "sync/main-into-release-*"
    assert_empty judged - draft_arm.split("|"), "a judged head that is a draft must get the clean dismissal"
  end

  # The full argument lists: the base branch AND the base commit (a shortened call exits 2 before judging, and nothing says so).
  def test_the_judge_is_given_the_base_the_listing_read
    assert_includes step_run, %(release_approval.rb check "$number" "$HEAD_SHA" "$base" "$base_sha" 2> refusals.txt)
  end

  def test_the_still_gate_runs_before_the_approval_is_posted
    text = step_run
    still = text.index("release_approval.rb still \"$number\" \"$HEAD_SHA\" \"$base\" \"$base_sha\"")
    assert still, "the approve step must re-read the head and base through the still gate, with the base commit too"
    assert still < text.index("-X POST"), "the gate must run before the approval is posted"
    # And after the paginated review read, so a move during that read is caught (review on #1558, round 15).
    reviews = text.index('gh api --paginate "repos/$GH_REPO/pulls/$number/reviews"') or flunk "no review read"
    assert reviews < still, "the gate must run after the existing-approval read"
    assert still < text.index('if [ -n "$existing" ]'), "the gate must run before an existing approval is reused"
  end

  # A reused approval is read again after the gate: one dismissed during the final read is reported as dismissed, never
  # as current, and is not approved again in the same run (review on #1558, round 18).
  def test_a_reused_approval_is_confirmed_standing_after_the_gate
    text = step_run
    still = text.index("release_approval.rb still") or flunk "no still gate"
    reuse = text[/^ *if \[ -n "\$existing" \]; then\n.*?^ *continue\n *fi\n/m] or flunk "no reuse branch"
    assert still < text.index(reuse), "the reuse branch runs after the gate"
    read = reuse.index('gh api "repos/$GH_REPO/pulls/$number/reviews/$id" --jq .state') or flunk "the saved review is not read again"
    assert_includes reuse, "exit 1", "a failed re-read fails the job"
    approved = reuse.index('if [ "$state" = "APPROVED" ]') or flunk "the reuse does not check the review is still APPROVED"
    assert read < approved
    current = reuse.index("is already approved") or flunk "no current-approval report"
    dismissed = reuse.index("was dismissed during judging; not approved again") or flunk "a dismissal is not reported"
    # Nothing starts a run after a dismissal, so the summary tells the operator how to have the PR judged again.
    assert_includes reuse[dismissed..], "Rerun its checks, or push to its head, to have it judged again."
    assert reuse.index('if [ -n "$standing" ]') < current, "already approved is reported only for a standing review"
    assert current < dismissed
    refute_includes reuse, "-X POST", "a dismissed approval is not approved again in this run"
  end

  # Review on #1558, round 23: the saved review's state is read apart from the target. After the saved-review reads the
  # target gate runs again, before "already approved" is reported; a base move goes through the gate's own cleanup (exit 3)
  # with the recovery message, and nothing is approved in its place.
  def test_a_reused_approval_is_reported_only_after_the_target_is_read_again
    text = step_run
    reuse = text[/^ *if \[ -n "\$existing" \]; then\n.*?^ *continue\n *fi\n/m] or flunk "no reuse branch"
    read = reuse.index('gh api "repos/$GH_REPO/pulls/$number/reviews/$id" --jq .state') or flunk "the saved review is not read"
    gate = reuse.index('release_approval.rb still "$number" "$HEAD_SHA" "$base" "$base_sha"') or flunk "no target gate after the reads"
    current = reuse.index("is already approved") or flunk "no current-approval report"
    assert read < gate && gate < current, "the gate runs after the saved-review reads and before the reuse is reported"
    arms = reuse[gate..]
    assert_match(/^ *0\) echo "#\$number is already approved/, arms, "only a current target reports the reuse")
    base_arm = arms[/^ *3\)\n.*?;;/m] or flunk "no base-moved arm"
    assert_includes base_arm, "Rerun its checks, or push to it, to have it judged."
    head_arm = arms[/^ *1\)\n.*?;;/m] or flunk "no head-moved arm"
    assert_includes head_arm, %(dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean)
    assert_match(/^ *\*\)\n.*?exit 1/m, arms, "an unreadable target fails the job")
    refute_includes reuse, "-X POST", "nothing is approved in place of a dismissed approval in this run"
  end

  # Review on #1558, round 23: exit 6 (mergeability still pending) is not a refusal. It is handled before the refusal and
  # error branches, dismisses nothing, and tells the operator how to have the PR judged again.
  def test_a_pending_mergeability_dismisses_nothing_and_says_how_to_retry
    text = step_run
    pending = text.index('"$status" -eq 6') or flunk "exit 6 is not handled"
    assert pending < text.index('"$status" -gt 1'), "exit 6 must not reach the error branch"
    assert pending < text.index('"$status" -ne 0'), "exit 6 must not reach the refusal cleanup"
    branch = text[pending..][/\A.*?continue/m]
    refute_includes branch, "dismiss", "a pending mergeability dismisses nothing"
    assert_includes branch, "Rerun its checks to have it judged again."
    # Review on #1558, round 24: the clean sweep before the judgement may already have removed an approval, so the summary
    # says only the pending verdict withdrew nothing, and names that earlier cleanup.
    refute_includes branch, "no approval was withdrawn for it"
    assert_includes branch, "The pending verdict withdrew no approval; the cleanup before judging"
    sweep = text.rindex('dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean', pending) or flunk "no clean sweep before the judgement"
    assert sweep < text.index("release_approval.rb check"), "the clean sweep runs before the judgement"
  end

  # Review on #1558, round 32: exit 7 (a draft nothing else refuses) is no refusal. It is handled before the error and
  # refusal branches and dismisses clean, so an approval the live target stands behind is kept, and the next PR is judged.
  def test_a_draft_result_is_a_clean_dismissal_before_the_refusal_branch
    text = step_run
    # A word-boundary match: `-eq 77` (or any other code that starts with 7) does not handle exit 7.
    draft = text.index(/"\$status" -eq 7\b/) or flunk "exit 7 is not handled"
    assert draft < text.index('"$status" -gt 1'), "exit 7 must not reach the error branch"
    assert draft < text.index('"$status" -ne 0'), "exit 7 must not reach the refusal cleanup"
    branch = text[draft..][/\A.*?continue/m]
    assert_includes branch, %(dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean)
    refute_includes branch, %("$base" refused), "a draft is never dismissed as a refusal"
    refute_includes branch, "target moved", "the summary must not say the target moved"
    assert_includes branch, "rerun its checks, or push to it, to have it judged."
  end

  # Exit 2 from the judge (a failed empty-forward notice, an API error) prints the rule's reason before the cleanup, so a
  # dismissal that fails cannot hide it, and the job still fails (review on #1558, round 15).
  def test_a_judgement_that_could_not_be_made_reports_its_reason_before_the_cleanup
    branch = step_run[/"\$status" -gt 1.*?exit 1/m] or flunk "no error branch"
    reason = branch.index("refusals.txt") or flunk "the error branch must print the rule's reason"
    cleanup = branch.index('dismiss "$number"') or flunk "the error branch must still dismiss"
    assert reason < cleanup, "the reason must be printed before the dismissal"
  end

  # Review on #1558, round 25: a judgement that could not run reached no verdict, so its cleanup is the clean one and an
  # approval that still stands behind the live target is kept. Only exit 1 (a policy refusal) dismisses as refused.
  def test_a_judgement_that_could_not_be_made_dismisses_clean_and_still_fails
    branch = step_run[/"\$status" -gt 1.*?exit 1/m] or flunk "no error branch"
    assert_includes branch, %(dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean)
    refute_includes branch, %("$base" refused), "an outage is no refusal"
    assert_match(/clean\s+exit 1\z/, branch, "the job still fails after the cleanup")
    refusal = step_run[/if \[ "\$status" -ne 0 \]; then.*?continue/m] or flunk "no refusal branch"
    assert_includes refusal, %(dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" refused)
  end

  # Exit 5 (stale target) is a clean dismissal and the next PR, never the refusal branch: a refusal cleans up the approval on
  # the listed base, which the run never judged (review on #1558, round 9).
  def test_a_stale_target_is_a_clean_dismissal_before_the_refusal_branch
    text = step_run
    stale = text.index('"$status" -eq 5')
    refusal = text.index('"$status" -gt 1')
    assert stale && refusal && stale < refusal, "the stale branch must come before the refusal branch"
    branch = text[stale...refusal]
    assert_includes branch, %(dismiss "$number" "$HEAD_SHA" "$base_sha" "$base" clean)
    refute_includes branch, "refused", "a stale target is never dismissed as a refusal"
    assert_includes branch, "continue", "the next PR is judged"
  end

  # Review on #1558, round 10: no run judges a PR whose base moved, because a base move brings no CI run for its head.
  # The summary must not say that one does; it names the step that does judge it (a rerun of its checks, or a push).
  def test_a_stale_target_summary_does_not_claim_a_later_run_judges_it
    branch = step_run[/"\$status" -eq 5.*?continue/m] or flunk "no stale branch"
    refute_includes branch, "the run for the new base judges it"
    assert_includes branch, "Rerun its checks, or push to it, to have it judged."
    # Round 11: a head move is stale too, so the summary carries the rule's reason (which moved), not a fixed "base moved".
    assert_includes branch, "refusals.txt"
    refute_includes branch, "its base moved during judging"
  end
end

# The producer's deliberate empty forward (a cherry-pick that needs a person's conflict resolution). Its verdict needs no
# original and no diff: a failed read of either must not stop the comment that says so.
class EmptyForwardReadTest < Minitest::Test
  REPO = "muviss/app".freeze
  HEAD = ("a" * 40).freeze
  BASE = ("d" * 40).freeze

  class Gh
    attr_reader :comments

    # heads: the head each PR read returns, the last repeating (a head that moves during the judgement). refs: the base
    # branch each read returns, the same way (a branch renamed during the judgement).
    # lifecycles: the [state, draft] each read returns, the same way (a PR closed or made a draft during the judgement).
    def initialize(heads: [HEAD], refs: ["develop"], lifecycles: [["open", false]])
      @comments = []
      @heads = heads.dup
      @refs = refs.dup
      @lifecycles = lifecycles.dup
    end

    def next_lifecycle
      @lifecycles.size > 1 ? @lifecycles.shift : @lifecycles.first
    end

    def next_head
      @heads.size > 1 ? @heads.shift : @heads.first
    end

    def next_ref
      @refs.size > 1 ? @refs.shift : @refs.first
    end

    def call(args)
      path = args.find { |arg| arg.start_with?("repos/") } || args.last
      raise "the empty forward's diff must not be read" if args.include?("Accept: application/vnd.github.diff")
      return(@comments << args) && "{}" if args.include?("POST") && path.end_with?("/comments")
      return "[[]]" if path.end_with?("/comments")
      return JSON.generate(pr(next_head, next_ref, *next_lifecycle)) if path.match?(%r{/pulls/7\z})
      return JSON.generate("files" => [], "commits" => [], "total_commits" => 0) if path.include?("/compare/")

      raise "no answer for #{path}"
    end

    def pr(head, ref, state, draft)
      { "number" => 7, "state" => state, "draft" => draft, "mergeable" => true, "merged_at" => nil,
        "head" => { "sha" => head, "ref" => "forward/pr-1534-to-develop" }, "base" => { "ref" => ref, "sha" => BASE },
        "user" => { "login" => "release-app[bot]" } }
    end
  end

  def setup
    @saved_slug = ENV["RELEASE_APP_SLUG"]
    ENV["RELEASE_APP_SLUG"] = "release-app"
  end

  def teardown
    ENV["RELEASE_APP_SLUG"] = @saved_slug
  end

  def test_an_empty_forward_is_refused_with_its_comment_even_when_the_original_cannot_be_read
    gh = Gh.new
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE) }
    refute result
    assert_includes err, ReleaseApproval::EMPTY_FORWARD
    assert_equal 1, gh.comments.size
    assert(gh.comments.first.any? { |arg| arg.include?(HEAD) }, "the notice names the commit it is about")
    assert(gh.comments.first.any? { |arg| arg.include?("has no changes against the target branch") }, "the notice says what it found")
  end

  # The head moves after the pinned comparison was read: the notice would land on the new head and name no commit, so it is
  # not posted, and the head that moved is judged on its own.
  def test_a_head_that_moves_after_the_pinned_read_gets_no_empty_forward_notice
    other = ("c" * 40).freeze
    gh = Gh.new(heads: [HEAD, other])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE) }
    refute result
    assert_includes err, "the head moved to #{other}"
    assert_empty gh.comments
  end

  # The PR closes, or becomes a draft, after it was judged empty: the final read says so, and no notice is posted, because the
  # workflow's last gate runs only after the judge returns. The verdict stays the empty-forward refusal (review on #1558,
  # round 31).
  def test_an_empty_forward_closed_on_the_final_read_gets_no_notice
    gh = Gh.new(lifecycles: [["open", false], ["closed", false]])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE) }
    refute result
    assert_includes err, ReleaseApproval::EMPTY_FORWARD
    assert_includes err, "no empty-forward notice: the PR is closed on the final read"
    assert_empty gh.comments
  end

  def test_an_empty_forward_made_a_draft_on_the_final_read_gets_no_notice
    gh = Gh.new(lifecycles: [["open", false], ["open", true]])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE) }
    refute result
    assert_includes err, ReleaseApproval::EMPTY_FORWARD
    assert_includes err, "no empty-forward notice: the PR is a draft on the final read"
    assert_empty gh.comments
  end

  # The base branch is part of the target: a rename to another branch during the judgement is stale (nothing refused), and
  # the notice (about a commit on the judged branch) is not posted.
  def test_a_base_branch_renamed_during_the_judgement_is_stale_and_gets_no_notice
    gh = Gh.new(refs: ["develop", "release/1.8.0"])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE) }
    assert_equal :stale, result
    assert_includes err, "the base branch changed to release/1.8.0 during the judgement"
    assert_no_rerun_promise(err)
    assert_empty gh.comments
  end

  # The initial read names another branch at the same commit: refused before anything is judged.
  def test_a_base_branch_other_than_the_judged_one_is_stale_before_judging
    gh = Gh.new(refs: ["release/1.8.0"])
    cli = ReleaseApproval::Cli.new(repo: REPO, runner: gh)
    result = nil
    _out, err = capture_io { result = cli.check(7, HEAD, expected_base: "develop", expected_base_sha: BASE) }
    assert_equal :stale, result
    assert_includes err, "the base branch is release/1.8.0, not develop"
    assert_no_rerun_promise(err)
    assert_empty gh.comments
  end
end

# Paths, rename scores and nested changelogs in a diff, as the judge reads them.
class DiffPathTest < Minitest::Test
  TEXT_WITH_SPACE_B = <<~DIFF.freeze
    diff --git a/docs/a b/c.md b/docs/a b/c.md
    index 1111111..2222222 100644
    --- a/docs/a b/c.md
    +++ b/docs/a b/c.md
    @@ -1 +1 @@
    -old
    +new
  DIFF

  RENAME_WITH_SPACE_B = <<~DIFF.freeze
    diff --git a/docs/old b/x.md b/docs/new b/x.md
    similarity index 90%
    rename from docs/old b/x.md
    rename to docs/new b/x.md
    index 1111111..2222222 100644
    --- a/docs/old b/x.md
    +++ b/docs/new b/x.md
    @@ -1 +1 @@
    -old
    +new
  DIFF

  def rename_at(score, to: "docs/new.md")
    <<~DIFF
      diff --git a/docs/old.md b/#{to}
      similarity index #{score}%
      rename from docs/old.md
      rename to #{to}
      index 1111111..2222222 100644
      --- a/docs/old.md
      +++ b/#{to}
      @@ -1 +1 @@
      -old
      +new
    DIFF
  end

  # A path with " b/" in it is read whole from its ---/+++ lines, not split at the first " b/" of its header.
  def test_a_text_change_to_a_path_containing_b_slash_is_read_whole
    assert_equal ["docs/a b/c.md"], ReleaseApproval.changed_lines(TEXT_WITH_SPACE_B).keys
    assert_equal ["docs/a b/c.md"], ReleaseApproval.send(:diff_paths, TEXT_WITH_SPACE_B).to_a
  end

  # A rename names both sides from its rename lines, and both sides count as paths.
  def test_a_rename_of_a_path_containing_b_slash_names_both_sides
    assert_equal ["docs/new b/x.md"], ReleaseApproval.changed_lines(RENAME_WITH_SPACE_B).keys
    assert_equal ["docs/old b/x.md", "docs/new b/x.md"].sort, ReleaseApproval.send(:diff_paths, RENAME_WITH_SPACE_B).to_a.sort
  end

  # A header-only change (a mode change) names its path only in the diff --git line: a path with " b/" is read whole there.
  def test_a_mode_change_to_a_path_containing_b_slash_is_read_whole
    mode = "diff --git a/docs/a b/c.md b/docs/a b/c.md\nold mode 100644\nnew mode 100755\n"
    assert_equal ["docs/a b/c.md"], ReleaseApproval.changed_lines(mode).keys
    assert_equal ["docs/a b/c.md"], ReleaseApproval.send(:diff_paths, mode).to_a
  end

  # A pure rename (no hunk, no ---/+++ lines) names both sides from its rename lines alone.
  def test_a_pure_rename_of_a_path_containing_b_slash_names_both_sides_from_its_rename_lines
    pure = "diff --git a/docs/old b/x.md b/docs/new b/x.md\nsimilarity index 100%\nrename from docs/old b/x.md\nrename to docs/new b/x.md\n"
    assert_equal ["docs/old b/x.md", "docs/new b/x.md"].sort, ReleaseApproval.send(:diff_paths, pure).to_a.sort
  end

  # The similarity score is not a change: a clean cherry-pick moves it (93% on one base, 94% on another) and is the same.
  def test_a_similarity_score_that_moves_does_not_change_the_comparison
    assert ReleaseApproval.same_change?(rename_at(93), rename_at(94))
  end

  # The rename's destination still counts: a cherry-pick that renames to another path is not the same change.
  def test_a_rename_to_another_path_is_not_the_same_change
    refute ReleaseApproval.same_change?(rename_at(93), rename_at(93, to: "docs/elsewhere.md"))
  end

  # The producer resets only top-level changelogs (forward-fix.sh), so a nested one stays in the expected patch.
  def test_a_nested_changelog_is_kept_and_a_top_level_one_is_dropped_on_a_release_branch
    nested = "diff --git a/docs/changelog/archive/1.7.1.md b/docs/changelog/archive/1.7.1.md\n--- a/docs/changelog/archive/1.7.1.md\n" \
             "+++ b/docs/changelog/archive/1.7.1.md\n@@ -1 +1 @@\n-a\n+b\n"
    top = "diff --git a/docs/changelog/1.7.1.md b/docs/changelog/1.7.1.md\n--- a/docs/changelog/1.7.1.md\n" \
          "+++ b/docs/changelog/1.7.1.md\n@@ -1 +1 @@\n-a\n+b\n"
    kept = ReleaseApproval.drop_other_notes(nested + top, "release/1.8.0")
    assert_includes kept, "docs/changelog/archive/1.7.1.md"
    refute_includes kept, "docs/changelog/1.7.1.md"
  end
end

# The approval a PR's author's reviews stand behind for the release rule: any standing approval counts for a fix, the
# owner or a second collaborator alike. The strict owner-or-CodeRabbit rule is for a forward's original only.
class ApprovedRuleTest < Minitest::Test
  REPO = "muviss/app".freeze

  class Gh
    def initialize(reviews)
      @reviews = reviews
    end

    def call(args)
      return JSON.generate([@reviews]) if args.last.end_with?("/reviews")

      raise "no answer for #{args.last}"
    end
  end

  def approved?(reviews)
    pr = { "number" => 1540, "base" => { "ref" => "release/1.8.0" }, "head" => { "ref" => "fix/login" },
           "user" => { "login" => "dev", "type" => "User" }, "merged_at" => "2026-12-01T00:00:00Z" }
    ReleaseApproval::Cli.new(repo: REPO, runner: Gh.new(reviews)).send(:pull_request_facts, pr).approved
  end

  def review(login, state = "APPROVED")
    { "user" => { "login" => login, "type" => "User" }, "state" => state }
  end

  def test_a_fix_approved_by_the_owner_and_by_a_second_collaborator_is_approved
    assert approved?([review("muviss"), review("ann")])
  end

  def test_a_fix_approved_only_by_a_second_collaborator_is_approved
    assert approved?([review("ann")])
  end

  # Restored at the owner's decision: an ordinary fix counts any standing approval, a bot's included.
  def test_a_bots_approval_of_a_fix_counts_as_the_base_rule_always_did
    bot = { "user" => { "login" => "some-app[bot]", "type" => "Bot" }, "state" => "APPROVED" }
    assert approved?([bot])
  end

  def test_a_fix_nobody_approved_is_not_approved
    refute approved?([review("ann", "COMMENTED")])
  end

  # Review on #1558, round 16: the strict forward rule is for the release App's own forwards (release-forward.yml's test:
  # a forward/* head in this repository, opened by the App), not for any PR whose branch has a forward's name.
  APP = "release-app".freeze

  def merged_pr(head_ref:, author:, head_repo: REPO)
    { "number" => 1541, "base" => { "ref" => "release/1.8.0" },
      "head" => { "ref" => head_ref, "sha" => "f" * 40, "repo" => head_repo && { "full_name" => head_repo } },
      "user" => { "login" => author, "type" => author.end_with?("[bot]") ? "Bot" : "User" }, "merged_at" => "2026-12-01T00:00:00Z" }
  end

  def approved_with_slug?(pr, reviews, slug: APP)
    saved = ENV["RELEASE_APP_SLUG"]
    ENV["RELEASE_APP_SLUG"] = slug
    ReleaseApproval::Cli.new(repo: REPO, runner: Gh.new(reviews)).send(:pull_request_facts, pr).approved
  ensure
    ENV["RELEASE_APP_SLUG"] = saved
  end

  def test_a_persons_fix_from_a_forward_named_branch_keeps_the_ordinary_rule
    pr = merged_pr(head_ref: "forward/pr-42-to-release-1.8.0", author: "dev")
    assert approved_with_slug?(pr, [review("ann")])
  end

  def test_the_release_apps_forward_keeps_the_strict_rule
    pr = merged_pr(head_ref: "forward/pr-42-to-release-1.8.0", author: "#{APP}[bot]")
    refute approved_with_slug?(pr, [review("ann")])
    assert approved_with_slug?(pr, [review("muviss")])
    refute approved_with_slug?(pr, [review("muviss"), review("ann")])
  end

  def test_a_forward_named_head_in_a_fork_is_not_a_forward
    pr = merged_pr(head_ref: "forward/pr-42-to-release-1.8.0", author: "#{APP}[bot]", head_repo: "someone/app")
    assert approved_with_slug?(pr, [review("ann")])
    deleted_fork = merged_pr(head_ref: "forward/pr-42-to-release-1.8.0", author: "dev", head_repo: nil)
    assert approved_with_slug?(deleted_fork, [review("ann")])
  end

  # With no slug the App cannot be told apart: a same-repository forward-named PR keeps the strict rule (the closed side).
  def test_without_a_slug_a_forward_named_head_keeps_the_strict_rule
    pr = merged_pr(head_ref: "forward/pr-42-to-release-1.8.0", author: "dev")
    refute approved_with_slug?(pr, [review("ann")], slug: "")
  end

  # Review on #1558, round 25: a bot-opened ordinary fix is a fix, read through pull_request_facts from its author's type,
  # with or without the slug. A forward's bot-opened original is refused elsewhere (forward_refusals), not here.
  def test_a_bot_opened_ordinary_fix_counts_its_standing_approval
    pr = merged_pr(head_ref: "renovate/kotlin-2.4.1", author: "renovate[bot]")
    assert_equal "Bot", pr.dig("user", "type")
    assert approved_with_slug?(pr, [review("ann")])
    assert approved_with_slug?(pr, [review("ann")], slug: "")
    refute approved_with_slug?(pr, [review("ann", "COMMENTED")])
  end
end

# Bounded retries of the reads (#1584): a secondary rate limit or a 5xx only, never a write, and closed when they run out.
class ReadRetryTest < Minitest::Test
  RATE = "gh: You have exceeded a secondary rate limit. Please wait a few minutes before you try again. (HTTP 403)".freeze

  # A Cli whose gh fails with each of ERRORS in turn, then answers. Returns [cli, calls, waits].
  def cli_failing(*errors, deadline: Time.now.to_i + 1000)
    calls = []
    waits = []
    runner = lambda do |args|
      calls << args
      error = errors.shift
      raise ReleaseApproval::GhFailed.new(1, error) if error

      "{}"
    end
    [ReleaseApproval::Cli.new(repo: "o/r", runner: runner, sleeper: waits.method(:<<), deadline: deadline), calls, waits]
  end

  def test_a_transient_failure_is_retried_with_backoff
    cli, calls, waits = cli_failing(RATE, "gh: Bad Gateway (HTTP 502)")
    assert_equal({}, cli.send(:api, "x"))
    assert_equal [5, 20], waits
    assert_equal 3, calls.size
  end

  def test_the_retries_run_out_and_the_read_fails_closed
    cli, calls, waits = cli_failing(*[RATE] * 9)
    error = assert_raises(ReleaseApproval::RetriesExhausted) { cli.send(:raw, "x") }
    assert_includes error.message, "a rate limit"
    assert_equal [5, 20, 60], waits
    assert_equal 4, calls.size
  end

  def test_no_wait_starts_that_would_end_after_the_deadline
    cli, _calls, waits = cli_failing(RATE, deadline: Time.now.to_i + 2)
    assert_raises(ReleaseApproval::RetriesExhausted) { cli.send(:api, "x") }
    assert_empty waits
  end

  # The primary limit resets within the hour, not within a retry; a 404 or a 403 without the secondary text is an answer.
  def test_other_failures_are_not_retried
    ["gh: Not Found (HTTP 404)", "gh: API rate limit exceeded for installation (HTTP 403)", ""].each do |error|
      cli, calls, = cli_failing(error)
      assert_raises(ReleaseApproval::GhFailed) { cli.send(:api, "x") }
      assert_equal 1, calls.size, error
    end
  end

  def test_a_dismissal_is_never_repeated
    cli, calls, waits = cli_failing(RATE)
    assert_raises(ReleaseApproval::GhFailed) { cli.dismiss_review(7, 1) }
    assert_equal 1, calls.count { |args| args.include?("PUT") }
    assert_empty waits
  end

  # Runs COMMAND with a gh that fails FAILURES times with STDERR, then prints "answer". A fake sleep records the waits.
  def with_gh(stderr, failures, *command, deadline: Time.now.to_i + 1000)
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "gh"), "#!/bin/sh\necho x >> #{dir}/calls\nif [ $(wc -l < #{dir}/calls) -le #{failures} ]; then echo '#{stderr}' >&2; exit 1; fi\necho answer\n")
      File.write(File.join(dir, "sleep"), "#!/bin/sh\necho \"$1\" >> #{dir}/waits\n")
      %w[gh sleep].each { |tool| File.chmod(0o755, File.join(dir, tool)) }
      summary = File.join(dir, "summary")
      env = { "PATH" => "#{dir}:#{ENV['PATH']}", "GITHUB_STEP_SUMMARY" => summary, "APPROVAL_RETRY_DEADLINE" => deadline.to_s,
              "GH_REPO" => "o/r", "APPROVER_LOGIN" => "a[bot]" }
      out, err, status = Open3.capture3(env, *command)
      lines = ->(name) { File.exist?(File.join(dir, name)) ? File.readlines(File.join(dir, name), chomp: true) : [] }
      { out: out, err: err, status: status.exitstatus, waits: lines.call("waits"), summary: lines.call("summary").join }
    end
  end

  WRAPPER = File.expand_path("../../scripts/release/retry-read.sh", __dir__)

  def test_the_workflows_wrapper_follows_the_same_rule
    ok = with_gh(RATE, 2, WRAPPER, "gh", "api", "x")
    assert_equal ["answer\n", 0, %w[5 20]], ok.values_at(:out, :status, :waits)
    spent = with_gh(RATE, 9, WRAPPER, "gh", "api", "x")
    assert_equal ["", 1, %w[5 20 60]], spent.values_at(:out, :status, :waits)
    assert_includes spent[:summary], "the retries ran out"
    other = with_gh("gh: Not Found (HTTP 404)", 9, WRAPPER, "gh", "api", "x")
    assert_equal [1, [], ""], other.values_at(:status, :waits, :summary)
    late = with_gh(RATE, 9, WRAPPER, "gh", "api", "x", deadline: 0)
    assert_equal [1, []], late.values_at(:status, :waits)
  end

  def test_the_cli_says_in_the_summary_that_the_retries_ran_out
    got = with_gh(RATE, 9, "ruby", File.expand_path("../release_approval.rb", __dir__), "owned", "7", "a" * 40, deadline: 0)
    assert_equal 2, got[:status]
    assert_includes got[:summary], "could not read #7: GitHub kept answering a read with a rate limit"
    refute_includes got[:err], "secondary", "gh's own text is not shown"
  end
end

# The tree evidence for a forward already merged into a release branch (#1608), against a real repository.
class MergedForwardTreeTest < Minitest::Test
  def setup
    @dir = Dir.mktmpdir
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    @base = save("icon.bin" => "\x00old", "c.yml" => "debug:\n  minify: false\nx\nx\nx\nx\nrelease:\n  minify: false\n")
    @fix = save("icon.bin" => "\x00new", "c.yml" => "debug:\n  minify: true\nx\nx\nx\nx\nrelease:\n  minify: false\n")
    git("switch", "-q", "--detach", @base)
    save("other.txt" => "target")
  end

  def teardown
    FileUtils.remove_entry(@dir)
  end

  def git(*args)
    out, err, status = Open3.capture3("git", *args, chdir: @dir)
    raise err unless status.success?

    out.strip
  end

  def save(files)
    files.each { |path, text| File.binwrite(File.join(@dir, path), text) }
    git("add", "-A")
    git("commit", "-q", "-m", "c")
    git("rev-parse", "HEAD")
  end

  def refusals(sha, merge: @fix)
    Dir.chdir(@dir) { ReleaseApproval::Cli.new(repo: "o/r").send(:tree_refusals, { number: 1534, merge: merge }, "release/1.8.0", sha) }
  end

  def test_a_clean_binary_forward_is_confirmed_by_its_tree
    git("cherry-pick", @fix)
    assert_equal [], refusals(git("rev-parse", "HEAD"))
  end

  def test_the_edit_in_the_other_section_is_refused_by_its_tree
    wrong = save("icon.bin" => "\x00new", "c.yml" => "debug:\n  minify: false\nx\nx\nx\nx\nrelease:\n  minify: true\n")
    assert_match(/not the original's change/, refusals(wrong).first)
  end

  def test_a_commit_that_cannot_be_read_is_no_verdict
    git("cherry-pick", @fix)
    assert_raises(RuntimeError) { refusals(git("rev-parse", "HEAD"), merge: "f" * 40) }
  end
end

# `red HEAD_SHA`: forward-auto.yml's question before it approves and before it merges (#1971), answered by the rule the
# cleanup dismisses by. 0 none is red, 1 one is, 2 it cannot be read.
class RedCommandTest < Minitest::Test
  STUB = <<~RUBY
    #!/usr/bin/env ruby
    require "json"
    case ARGV.last
    when %r{/check-runs} then ENV["STUB_CHECKS"].empty? ? exit(1) : puts(JSON.generate([{ "check_runs" => JSON.parse(ENV["STUB_CHECKS"]) }]))
    when %r{/status} then puts JSON.generate([{ "statuses" => JSON.parse(ENV["STUB_STATUSES"]) }])
    when %r{/actions/jobs/88} then puts JSON.generate("runner_id" => 0, "steps" => [])
    else exit 1
    end
  RUBY

  def red(checks, statuses = [], sha: "a" * 40)
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "gh"), STUB)
      File.chmod(0o755, File.join(dir, "gh"))
      env = { "PATH" => "#{dir}:#{ENV['PATH']}", "GH_REPO" => "o/r", "STUB_CHECKS" => checks && JSON.generate(checks), "STUB_STATUSES" => JSON.generate(statuses) }
      env["STUB_CHECKS"] ||= ""
      out, _err, status = Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "red", sha)
      [status.exitstatus, out.strip]
    end
  end

  def test_red_names_what_the_cleanup_would_dismiss_for
    ok = { "name" => "build", "status" => "completed", "conclusion" => "success" }
    waiting = { "name" => "ios", "status" => "queued" }
    never_ran = { "id" => 88, "name" => "ios", "status" => "completed", "conclusion" => "cancelled", "app" => { "slug" => "github-actions" } }
    assert_equal 0, red([ok]).first
    assert_equal 0, red([ok, waiting], [{ "context" => "a", "state" => "pending" }]).first
    assert_equal 0, red([ok, never_ran]).first
    assert_equal [1, "check lint is failure"], red([ok, waiting, ok.merge("name" => "lint", "conclusion" => "failure")])
    assert_equal [1, "commit status a is failure"], red([ok], [{ "context" => "a", "state" => "failure" }])
    assert_equal 2, red(nil).first
    assert_equal 2, red([ok], sha: "main").first
  end
end
