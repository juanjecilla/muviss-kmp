# Table tests for fastlane/release_approval.rb (#1521). Run:
#   ruby fastlane/test/release_approval_test.rb
require "minitest/autorun"
require "open3"
require_relative "../release_approval"

class ReleaseApprovalTest < Minitest::Test
  BRANCH = "release/1.8.0".freeze
  APP = "muviss-release".freeze

  def commit(sha, author: "someone", files: [], prs: [])
    ReleaseApproval::Commit.new(sha: sha, author: author, files: files, prs: prs)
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
    assert_equal "the PR for this commit did not merge into release/1.8.0", refusals(c).first[:reason]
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

  def review(login, state)
    { "user" => { "login" => login }, "state" => state }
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

  # A fake gh: a path maps to a JSON value; a list (--paginate --slurp) maps to its pages.
  class FakeGh
    attr_reader :calls

    def initialize(answers)
      @answers = answers
      @calls = []
    end

    def call(args)
      @calls << args
      path = args.last
      value = @answers.fetch(path) { raise "no answer for #{path}" }
      JSON.generate(value)
    end
  end

  REPO = "muviss/app".freeze
  HEAD = ("a" * 40).freeze
  OLD = ("b" * 40).freeze
  BASE_SHA = ("d" * 40).freeze

  def pr_json(head: HEAD, ref: BRANCH, base: "main")
    { "head" => { "sha" => head, "ref" => ref }, "base" => { "ref" => base, "sha" => BASE_SHA } }
  end

  def answers(pr: pr_json, total: nil, commits: [[{ "sha" => "c1", "author" => { "login" => APP + "[bot]" } }]],
              details: { "c1" => { "files" => [{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt" }] } },
              pulls: { "c1" => [[{ "number" => 90, "base" => { "ref" => BRANCH }, "merged_at" => "t" }]] },
              reviews: { 90 => [[review("ann", "APPROVED")]] },
              checks: [[{ "name" => "build", "status" => "completed", "conclusion" => "success" }]])
    a = {
      "repos/#{REPO}/pulls/7" => pr,
      "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" => { "commits" => commits.flatten(1),
                                                      "total_commits" => total || commits.flatten(1).size },
      "repos/#{REPO}/commits/c1/files?per_page=100" => [Array(details["c1"]["files"])],
      "repos/#{REPO}/commits/c1/pulls" => pulls["c1"],
      "repos/#{REPO}/pulls/90/reviews" => reviews[90],
      "repos/#{REPO}/commits/#{HEAD}/check-runs?per_page=100" => checks.map { |page| { "check_runs" => page } },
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
    assert ok
  end

  def test_a_head_other_than_the_one_expected_is_refused_without_judging_its_commits
    ok, gh = judge(answers(pr: pr_json(head: OLD)))
    refute ok
    refute(gh.calls.any? { |c| c.last.end_with?("/commits") }, "the commits of a moved head are not read")
  end

  def test_a_head_that_moves_during_the_judgement_is_refused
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
    refute ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check("7", HEAD)
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  # H1 -> H2 -> H1: the branch goes to an eligible H2 and back to H1 between the reads. The commits judged are H1's,
  # read by the range that ends at H1's sha; H2's commit listing is never read, so H2 cannot authorise H1.
  def test_a_head_cycle_back_to_the_judged_head_is_judged_on_that_heads_commits
    bad_h1 = [[{ "sha" => "c1", "author" => { "login" => APP + "[bot]" } }]]
    h2_listing = [[{ "sha" => "e2", "author" => { "login" => APP + "[bot]" } }]]
    a = answers(commits: bad_h1, details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } })
    a["repos/#{REPO}/pulls/7/commits"] = h2_listing
    reads = 0
    a["repos/#{REPO}/pulls/7"] = -> { reads += 1; reads == 2 ? pr_json(head: OLD) : pr_json }
    gh = FakeGh.new(a)
    gh.define_singleton_method(:call) do |args|
      value = @answers.fetch(args.last)
      value = value.call if value.is_a?(Proc)
      @calls << args
      JSON.generate(value)
    end
    ENV["RELEASE_APP_SLUG"] = APP
    refute ReleaseApproval::Cli.new(repo: REPO, runner: gh.method(:call)).check("7", HEAD)
    refute(gh.calls.any? { |c| c.last.end_with?("/pulls/7/commits") }, "the live listing, which H2 can move, is never read")
  ensure
    ENV.delete("RELEASE_APP_SLUG")
  end

  def test_the_commit_set_is_read_from_the_judged_head_range_only
    ok, gh = judge(answers)
    assert ok
    assert(gh.calls.any? { |c| c.last == "repos/#{REPO}/compare/#{BASE_SHA}...#{HEAD}" }, "the range is keyed on SHAs")
  end

  # The commits endpoint lists at most 250. A range that lists fewer than its total is refused, not judged on
  # the first page: an unapproved commit after the 250th must not go unseen.
  def test_a_commit_set_that_is_truncated_is_refused_as_incomplete
    page = Array.new(250) { |i| { "sha" => "c#{i}", "author" => { "login" => APP + "[bot]" } } }
    ok, = judge(answers(commits: [page], total: 300))
    refute ok
  end

  # Bot commit file listings are read to the end of every page. The commit object carries only its first 300 files,
  # so a code file on page two of a 300-file commit must be seen, not skipped.
  def notes_file(i)
    { "filename" => "fastlane/release-notes/v1.8.0/#{i}.txt" }
  end

  def judge_with_file_pages(pages)
    a = answers
    a["repos/#{REPO}/commits/c1/files?per_page=100"] = pages
    judge(a)
  end

  def test_a_code_file_on_page_two_of_a_300_file_bot_commit_is_refused
    page1 = Array.new(300) { |i| notes_file(i) }
    a = answers(pulls: { "c1" => [[]] })
    a["repos/#{REPO}/commits/c1/files?per_page=100"] = [page1, [{ "filename" => "app/Feature.kt" }]]
    ok, = judge(a)
    refute ok, "an unreviewed bot commit: no approved PR stands behind it"
  end

  def test_a_bot_commit_whose_every_page_is_notes_is_approved_after_the_first_page_is_full
    page1 = Array.new(300) { |i| notes_file(i) }
    ok, gh = judge_with_file_pages([page1, [notes_file(300)]])
    assert ok
    assert(gh.calls.any? { |c| c.last == "repos/#{REPO}/commits/c1/files?per_page=100" }, "the file listing is paginated")
  end

  # GitHub lists at most 3000 files for one commit. A listing that reaches the cap cannot be known to be whole, so the
  # commit is refused even when every file it shows is notes.
  def test_a_file_listing_that_reaches_the_cap_is_refused_as_incomplete
    pages = Array.new(30) { |p| Array.new(100) { |i| notes_file(p * 100 + i) } }
    ok, = judge_with_file_pages(pages)
    refute ok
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
    assert ok
  end

  def test_an_approval_overturned_on_the_fix_pr_is_not_counted
    ok, = judge(answers(reviews: { 90 => [[review("ann", "APPROVED"), review("ann", "CHANGES_REQUESTED")]] },
                        details: { "c1" => { "files" => [{ "filename" => "app/Feature.kt" }] } },
                        commits: [[{ "sha" => "c1", "author" => { "login" => "someone" } }]]))
    refute ok
  end

  def test_a_back_merge_or_forward_is_not_judged_here
    ok, = judge(answers(pr: pr_json(ref: "back-merge/v1.8.0", base: "develop")))
    refute ok
    ok, = judge(answers(pr: pr_json(ref: "forward/pr-7-to-release-1.8.0", base: "release/1.8.0")))
    refute ok
  end

  def test_a_release_pr_into_a_branch_other_than_main_is_not_judged_here
    ok, = judge(answers(pr: pr_json(base: "develop")))
    refute ok
  end

  # The script's exit codes: 0 approvable, 1 refused, 2 usage or a judgement that could not be made.
  def test_a_malformed_argument_exits_two_and_judges_nothing
    script = File.expand_path("../release_approval.rb", __dir__)
    _out, err, status = Open3.capture3("ruby", script, "check", "7", "not-a-sha")
    assert_equal 2, status.exitstatus
    assert_includes err, "usage"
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

  def test_a_merge_of_an_approved_forward_into_the_release_branch_is_approvable
    forwarded = commit("m2", author: "someone", files: ["fastlane/Fastfile"],
                             prs: [pr(1535, base: BRANCH, merged: true, approved: true)])
    assert_equal [], refusals(forwarded)
  end
end

# The entrypoint's exit codes, pinned end to end: the real script, with a stub `gh` first on the PATH that serves
# canned JSON. A head that moves during the judgement is a refusal (exit 1, the run succeeds); an API error is exit 2.
class ApprovalExitStatusTest < Minitest::Test
  GH_STUB = <<~RUBY
    #!/usr/bin/env ruby
    require "json"
    path = ARGV.last
    head = ENV.fetch("STUB_HEAD")
    base = ENV.fetch("STUB_BASE")
    other = ENV.fetch("STUB_OTHER")
    if ENV["STUB_FAIL"] == "1" && path.end_with?("/pulls/7")
      warn "stub: the pull request could not be read"
      exit 1
    end
    if path.end_with?("/pulls/7")
      count_file = ENV.fetch("STUB_STATE")
      reads = File.exist?(count_file) ? File.read(count_file).to_i : 0
      File.write(count_file, (reads + 1).to_s)
      moved = ENV["STUB_MOVE"] == "1" && reads >= 1
      puts JSON.generate("head" => { "sha" => (moved ? other : head), "ref" => "release/1.8.0" },
                         "base" => { "ref" => "main", "sha" => base }, "user" => { "login" => "someone" },
                         "draft" => false, "mergeable" => true, "merged_at" => nil)
    elsif path.include?("/compare/")
      puts JSON.generate("commits" => [{ "sha" => "c1", "author" => { "login" => "muviss-release[bot]" } }], "total_commits" => 1)
    elsif path.end_with?("/commits/c1/files?per_page=100")
      puts JSON.generate([[{ "filename" => "fastlane/release-notes/v1.8.0/en-US.txt" }]])
    elsif path.end_with?("/commits/c1/pulls")
      puts JSON.generate([[]])
    elsif path.include?("/check-runs")
      puts JSON.generate([{ "check_runs" => [{ "name" => "build", "status" => "completed", "conclusion" => "success" }] }])
    else
      warn "stub: no answer for \#{path}"
      exit 1
    end
  RUBY

  REPO = "muviss/app".freeze
  APP = "muviss-release".freeze
  HEAD_SHA = ("a" * 40).freeze
  OTHER_SHA = ("b" * 40).freeze
  BASE = ("d" * 40).freeze

  def setup
    @dir = Dir.mktmpdir
    File.write(File.join(@dir, "gh"), GH_STUB)
    File.chmod(0o755, File.join(@dir, "gh"))
    @state = File.join(@dir, "reads")
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def run_check(move: false, fail_read: false)
    env = { "PATH" => "#{@dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "RELEASE_APP_SLUG" => APP,
            "STUB_HEAD" => HEAD_SHA, "STUB_OTHER" => OTHER_SHA, "STUB_BASE" => BASE, "STUB_STATE" => @state,
            "STUB_MOVE" => move ? "1" : "0", "STUB_FAIL" => fail_read ? "1" : "0" }
    Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "check", "7", HEAD_SHA)
  end

  def test_an_approvable_head_exits_zero
    _out, err, status = run_check
    assert_equal 0, status.exitstatus, err
  end

  # The head moved to OTHER_SHA between the reads: refused, a successful refusal, not a failed judgement.
  def test_a_head_that_moves_during_the_judgement_exits_one_as_a_refusal
    out, err, status = run_check(move: true)
    assert_equal 1, status.exitstatus, err
    assert_includes err, "the head moved to #{OTHER_SHA}"
    assert_includes out, "not approvable"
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

  # Answers gh calls the way the real CLI would: the PR (its live head), its reviews (slurped pages), and the dismissal
  # PUTs, which it records. fail_dismissal makes a PUT raise, as a failed gh call does.
  class Gh
    attr_reader :calls

    def initialize(live:, reviews:, fail_dismissal: false)
      @live = live
      @reviews = reviews
      @fail_dismissal = fail_dismissal
      @calls = []
    end

    def call(args)
      @calls << args
      path = args.last
      if path.end_with?("/dismissals")
        raise "gh exited 1" if @fail_dismissal

        return "{}"
      end
      return JSON.generate("head" => { "sha" => @live }) if path.match?(%r{/pulls/\d+\z})
      return JSON.generate([@reviews]) if path.end_with?("/reviews")

      raise "no answer for #{path}"
    end

    def dismissed_ids
      @calls.filter_map { |args| args.last[%r{reviews/(\d+)/dismissals}, 1]&.to_i }
    end
  end

  def review(id, login, state, commit)
    { "id" => id, "user" => { "login" => login }, "state" => state, "commit_id" => commit }
  end

  def dismiss(gh, judged:, refused:)
    ReleaseApproval::Cli.new(repo: REPO, runner: gh).dismiss_approvals(7, approver: APPROVER, judged: judged, refused: refused)
  end

  # The late cleanup: H1's run finishes after H2 is approved. It judged H1 cleanly, so it removes what the live head H2
  # does not stand behind (H1's approval) and keeps H2's.
  def test_a_late_cleanup_from_an_older_head_keeps_the_live_heads_approval
    gh = Gh.new(live: HEAD, reviews: [review(1, APPROVER, "APPROVED", OLD), review(2, APPROVER, "APPROVED", HEAD)])
    assert_equal [1], dismiss(gh, judged: OLD, refused: false)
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

  # A stub gh on the PATH that exits nonzero. Its stdout is JSON on purpose: a reply from a failed call must never be
  # used as an answer, and the dismissal's exit status must reach the job as a failure (exit 2).
  STUB = <<~RUBY
    #!/usr/bin/env ruby
    require "json"
    path = ARGV.last
    if path.end_with?("/dismissals") || ENV["STUB_FAIL_READ"] == "1"
      puts JSON.generate("message" => "refused by the stub")
      exit 1
    end
    if path.match?(%r{/pulls/\\d+\\z})
      puts JSON.generate("head" => { "sha" => ENV.fetch("STUB_LIVE") })
    else
      puts JSON.generate([[{ "id" => 1, "user" => { "login" => "muviss-approver[bot]" }, "state" => "APPROVED",
                             "commit_id" => "#{"b" * 40}" }]])
    end
  RUBY

  def run_dismiss(fail_read: false)
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "gh"), STUB)
      File.chmod(0o755, File.join(dir, "gh"))
      env = { "PATH" => "#{dir}#{File::PATH_SEPARATOR}#{ENV['PATH']}", "GH_REPO" => REPO, "STUB_LIVE" => "a" * 40,
              "APPROVER_LOGIN" => APPROVER, "STUB_FAIL_READ" => fail_read ? "1" : "0" }
      Open3.capture3(env, "ruby", File.expand_path("../release_approval.rb", __dir__), "dismiss", "7", "a" * 40, "refused")
    end
  end

  # The CLI: a dismissal whose gh call exits nonzero is a failed job (exit 2), never a silent success.
  def test_the_cli_exits_two_when_the_dismissal_gh_call_exits_nonzero
    out, err, status = run_dismiss
    assert_equal 2, status.exitstatus, err
    refute_includes out, "dismissed"
    assert_includes err, "could not dismiss the approvals on #7"
  end

  def test_the_cli_exits_two_when_the_live_read_exits_nonzero
    _out, err, status = run_dismiss(fail_read: true)
    assert_equal 2, status.exitstatus, err
  end
end
