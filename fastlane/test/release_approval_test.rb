# Table tests for fastlane/release_approval.rb (#1521). Run:
#   ruby fastlane/test/release_approval_test.rb
require "minitest/autorun"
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
end
