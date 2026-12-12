require "minitest/autorun"
require "fileutils"
require "open3"
require "stringio"
require "tmpdir"
require_relative "../release_merge"

# ChangelogUnion is the pure rule: sections are keyed by version, a version on
# one side only is added, a version on both sides with the same text is kept
# once, and a version whose text differs on the two sides is refused rather
# than dropped. The git tests below run the real plumbing in a throwaway repo.
class ChangelogUnionTest < Minitest::Test
  HEADER = "# Changelog\n\nFrozen history.\n\n".freeze

  def union(main, branch)
    ReleaseMerge::ChangelogUnion.merge(main, branch)
  end

  def test_a_branch_section_lands_above_the_mains_newer_ones
    main = HEADER + "## 1.3.0 — 2026-10-26\n\nmain 1.3.0\n\n## 1.2.0 — 2026-10-19\n\nold\n"
    branch = HEADER + "## 1.4.0 — 2026-11-02\n\nbranch 1.4.0\n\n## 1.2.0 — 2026-10-19\n\nold\n"
    expected = HEADER + "## 1.4.0 — 2026-11-02\n\nbranch 1.4.0\n\n## 1.3.0 — 2026-10-26\n\nmain 1.3.0\n\n## 1.2.0 — 2026-10-19\n\nold\n"
    assert_equal expected, union(main, branch)
  end

  def test_a_section_both_sides_carry_with_the_same_text_is_kept_once
    text = HEADER + "## 1.2.0 — x\n\nold\n"
    assert_equal text, union(text, text)
  end

  def test_a_version_whose_text_differs_on_the_two_sides_is_refused_not_dropped
    main = HEADER + "## 1.3.0 — x\n\nmain says this\n"
    branch = HEADER + "## 1.3.0 — x\n\nbranch says that\n"
    error = assert_raises(ReleaseMerge::Unresolvable) { union(main, branch) }
    assert_match(/1\.3\.0/, error.message)
  end

  def test_sections_come_out_newest_first_even_when_the_branch_is_older
    main = HEADER + "## 1.2.0 — x\n\nold\n"
    branch = HEADER + "## 1.10.0 — y\n\nten\n\n## 1.2.1 — z\n\nfix\n"
    versions = union(main, branch).scan(/^## (\d+\.\d+\.\d+)/).flatten
    assert_equal %w[1.10.0 1.2.1 1.2.0], versions
  end

  def test_a_header_that_names_the_frozen_history_wins_over_an_older_one
    main = "# Changelog\n\nold header\n\n## 1.2.0 — x\n\nold\n"
    branch = "# Changelog\n\nFrozen history: see docs/changelog/.\n\n## 1.4.0 — y\n\nnew\n"
    assert_match(/docs\/changelog/, union(main, branch).lines.first(4).join)
  end

  # #1331 review: a side whose last section has no trailing newline must not have the next heading joined to it.
  def test_a_last_section_without_a_trailing_newline_is_not_joined_to_the_next_heading
    main = HEADER + "## 1.3.0 — x\n\nnew"
    branch = HEADER + "## 1.2.0 — y\n\nold\n"
    merged = union(main, branch)
    assert_includes merged, "new\n## 1.2.0"
    assert_equal %w[1.3.0 1.2.0], merged.scan(/^## (\d+\.\d+\.\d+)/).flatten
  end

  def test_a_heading_without_a_version_is_refused
    error = assert_raises(ReleaseMerge::Unresolvable) { union(HEADER + "## Unreleased\n", HEADER) }
    assert_match(/Unreleased/, error.message)
  end
end

# push_main is the only call that moves main. Against a real origin it must
# refuse a main that moved, and never force.
class ReleaseMergePushTest < Minitest::Test
  def setup
    @origin = Dir.mktmpdir
    @dir = Dir.mktmpdir
    git_in(@origin, "init", "-q", "--bare", "-b", "main")
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    git("remote", "add", "origin", @origin)
    write("a.txt", "one\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    git("push", "-q", "origin", "main")
    @base = git("rev-parse", "HEAD")
  end

  def teardown
    FileUtils.remove_entry(@origin) if @origin && File.directory?(@origin)
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def repo = ReleaseMerge::Repo.new(dir: @dir)

  def test_a_fast_forward_pushes_and_moves_main
    write("a.txt", "two\n")
    git("commit", "-q", "-am", "next")
    tip = git("rev-parse", "HEAD")
    repo.push_main(tip, expected: @base)
    assert_equal tip, git_in(@origin, "rev-parse", "refs/heads/main")
  end

  def test_a_main_that_moved_is_refused_and_nothing_is_forced
    write("a.txt", "theirs\n")
    git("commit", "-q", "-am", "someone else's merge")
    theirs = git("rev-parse", "HEAD")
    git("push", "-q", "origin", "main")
    write("a.txt", "mine\n")
    git("commit", "-q", "-am", "ours")
    ours = git("rev-parse", "HEAD")
    assert_raises(ReleaseMerge::MainMoved) { repo.push_main(ours, expected: @base) }
    assert_equal theirs, git_in(@origin, "rev-parse", "refs/heads/main"), "origin keeps its own main"
  end

  def test_a_sha_that_does_not_descend_from_main_is_refused_by_git
    git("switch", "-q", "--orphan", "unrelated")
    write("b.txt", "unrelated\n")
    git("add", "-A")
    git("commit", "-q", "-m", "unrelated")
    unrelated = git("rev-parse", "HEAD")
    assert_raises(RuntimeError) { repo.push_main(unrelated, expected: @base) }
    assert_equal @base, git_in(@origin, "rev-parse", "refs/heads/main")
  end

  # The release-branch guard is in the same atomic push as main: a branch that moved after the read refuses the
  # main update too, so main never takes a union of a head that is no longer the approved one.
  def test_a_branch_that_moves_after_the_read_refuses_the_main_update_too
    write("a.txt", "r1\n")
    git("commit", "-q", "-am", "r1")
    h1 = git("rev-parse", "HEAD")
    git("push", "-q", "origin", "HEAD:refs/heads/release/1.0.0")
    write("a.txt", "r2\n")
    git("commit", "-q", "-am", "r2")
    git("push", "-q", "origin", "HEAD:refs/heads/release/1.0.0")
    git("reset", "-q", "--hard", @base)
    write("a.txt", "union\n")
    git("commit", "-q", "-am", "union")
    union = git("rev-parse", "HEAD")
    error = assert_raises(ReleaseMerge::BranchMoved) do
      repo.push_main(union, expected: @base, branch: "release/1.0.0", head: h1)
    end
    assert_match(/release\/1\.0\.0 is at/, error.message)
    assert_equal @base, git_in(@origin, "rev-parse", "refs/heads/main"), "the atomic push moved neither ref"
  end

  private

  def write(path, text)
    File.write(File.join(@dir, path), text)
  end

  def git(*args)
    git_in(@dir, *args)
  end

  def git_in(dir, *args)
    out, err, status = Open3.capture3("git", *args, chdir: dir)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.force_encoding(Encoding::UTF_8).strip
  end
end

# The plumbing against a real repository: the merge commit is built from the
# objects alone, so no ref moves until the caller pushes it.
class ReleaseMergeRepoTest < Minitest::Test
  # A missing file at a real revision is an empty side; an unresolvable revision raises (it is not the same answer).
  def test_show_reads_a_missing_file_as_empty_and_an_unresolvable_revision_as_an_error
    assert_equal "", repo.send(:show, @base, "no-such-file.txt")
    assert_equal "base\n", repo.send(:show, @base, "app.txt")
    assert_raises(RuntimeError) { repo.send(:show, "0" * 40, "app.txt") }
  end

  def setup
    @dir = Dir.mktmpdir
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.2.0 — x\n\nold\n")
    write("app.txt", "base\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    @base = git("rev-parse", "HEAD")
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.3.0 — y\n\nmain 1.3.0\n\n## 1.2.0 — x\n\nold\n")
    git("commit", "-q", "-am", "main: 1.3.0")
    @main = git("rev-parse", "HEAD")
    git("switch", "-q", "-c", "release", @base)
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.4.0 — z\n\nbranch 1.4.0\n\n## 1.2.0 — x\n\nold\n")
    write("feature.txt", "from the branch\n")
    git("add", "-A")
    git("commit", "-q", "-m", "release: 1.4.0")
    @branch = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def repo = ReleaseMerge::Repo.new(dir: @dir)

  def test_a_changelog_only_conflict_becomes_a_merge_commit_with_both_sides
    result = repo.merge_commit(@main, @branch, message: "Merge release/1.4.0")
    assert_equal ["CHANGELOG.md"], result[:conflicts]
    refute_nil result[:commit]
    assert_equal [@main, @branch].join(" "), git("log", "-1", "--format=%P", result[:commit]), "main first, then the branch"
    changelog = git("show", "#{result[:commit]}:CHANGELOG.md")
    assert_operator changelog.index("## 1.4.0"), :<, changelog.index("## 1.3.0"), "the branch's section sits above main's"
    assert_equal 1, changelog.scan("## 1.2.0").size, "a section both sides carry is kept once"
    assert_equal "from the branch", git("show", "#{result[:commit]}:feature.txt")
  end

  def test_building_the_commit_moves_no_ref
    before = git("rev-parse", "refs/heads/main")
    repo.merge_commit(@main, @branch, message: "m")
    assert_equal before, git("rev-parse", "refs/heads/main")
  end

  def test_a_conflict_in_another_file_builds_nothing
    write("app.txt", "main edit\n")
    git("commit", "-q", "-am", "main: app")
    main = git("rev-parse", "HEAD")
    git("switch", "-q", "release")
    write("app.txt", "branch edit\n")
    git("commit", "-q", "-am", "release: app")
    branch = git("rev-parse", "HEAD")
    result = repo.merge_commit(main, branch, message: "m")
    assert_includes result[:conflicts], "app.txt"
    assert_nil result[:commit], "a path that is not allow-listed is never resolved here"
  end

  # #1394: git quotes a path with a newline in newline-split output, and a path with a space at its edge is easy to
  # misread. The conflict list must carry the path exactly, so the resolver lookup sees what git wrote.
  def test_a_conflicted_path_with_a_newline_or_an_edge_space_is_read_exactly
    odd = "odd\nname "
    write(odd, "main edit\n")
    git("add", "-A")
    git("commit", "-q", "-m", "main: odd")
    main = git("rev-parse", "HEAD")
    git("switch", "-q", "release")
    write(odd, "branch edit\n")
    git("add", "-A")
    git("commit", "-q", "-m", "release: odd")
    branch = git("rev-parse", "HEAD")
    result = repo.merge_commit(main, branch, message: "m")
    assert_includes result[:conflicts], odd
    assert_nil result[:commit], "a path that is not allow-listed is never resolved here"
  end

  def test_a_clean_merge_needs_no_resolution
    git("switch", "-q", "-c", "clean", @base)
    write("other.txt", "only the branch\n")
    git("add", "-A")
    git("commit", "-q", "-m", "clean")
    clean = git("rev-parse", "HEAD")
    result = repo.merge_commit(@base, clean, message: "m")
    assert_equal [], result[:conflicts]
    assert_equal "only the branch", git("show", "#{result[:commit]}:other.txt")
  end

  private

  def write(path, text)
    File.write(File.join(@dir, path), text)
  end

  def git(*args)
    out, err, status = Open3.capture3("git", *args, chdir: @dir)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.force_encoding(Encoding::UTF_8).strip
  end
end

# verify_union (#854): the union commit is read back and must be exactly main's side plus CHANGELOG.md. Pass cases
# are what the Sunday merge builds; hold cases are doctored trees and parents, each made by hand so the check, not
# git, is what refuses them.
class VerifyUnionTest < Minitest::Test
  def setup
    @dir = Dir.mktmpdir
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.2.0 — x\n\nold\n")
    write("app.txt", "base\n")
    write("shared.txt", "one\ntwo\nthree\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    @base = git("rev-parse", "HEAD")
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.3.0 — y\n\nmain 1.3.0\n\n## 1.2.0 — x\n\nold\n")
    git("commit", "-q", "-am", "main: 1.3.0")
    @main = git("rev-parse", "HEAD")
    git("switch", "-q", "-c", "release", @base)
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.4.0 — z\n\nbranch 1.4.0\n\n## 1.2.0 — x\n\nold\n")
    write("feature.txt", "from the branch\n")
    git("add", "-A")
    git("commit", "-q", "-m", "release: 1.4.0")
    @head = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def repo = ReleaseMerge::Repo.new(dir: @dir)

  def union_of(main = @main, head = @head)
    repo.merge_commit(main, head, message: "union")[:commit]
  end

  # A commit with `parents` whose tree is `rev`'s tree with `edits` applied (path => text, or nil to delete).
  def doctored(rev, edits, parents)
    Dir.mktmpdir do |idx_dir|
      env = { "GIT_INDEX_FILE" => File.join(idx_dir, "index") }
      git_env(env, "read-tree", rev)
      edits.each do |path, text|
        if text.nil?
          git_env(env, "update-index", "--force-remove", path)
        else
          blob = git_env(env, "hash-object", "-w", "--stdin", stdin: text)
          git_env(env, "update-index", "--add", "--cacheinfo", "100644,#{blob},#{path}")
        end
      end
      tree = git_env(env, "write-tree")
      args = ["commit-tree", tree]
      parents.each { |p| args += ["-p", p] }
      git_env({}, *args, stdin: "doctored")
    end
  end

  # #882: after a person merges main into the branch by hand, main is an ancestor of the head, so the Sunday merge is
  # clean and GitHub makes it. No union is built, so the union check does not run and nothing is held on it.
  def test_after_a_hand_merge_of_main_the_sunday_merge_is_clean_and_needs_no_union
    git("switch", "-q", "release")
    _out, _err, status = Open3.capture3("git", "merge", "--no-ff", "--no-commit", @main, chdir: @dir)
    refute status.success?, "the CHANGELOG sides conflict, as they do on the branch"
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.4.0 — z\n\nbranch 1.4.0\n\n## 1.3.0 — y\n\nmain 1.3.0\n\n## 1.2.0 — x\n\nold\n")
    git("add", "-A")
    git("commit", "-q", "--no-edit")
    head = git("rev-parse", "HEAD")
    result = repo.merge_commit(@main, head, message: "m")
    assert_equal [], result[:conflicts], "main is already in the head, so git merges it cleanly"
    refute_nil result[:commit], "the clean merge is GitHub's to make; no union is built"
  end

  def test_the_sunday_union_is_exactly_main_plus_changelog
    assert_nil repo.verify_union(union_of, main: @main, head: @head)
  end

  def test_main_clean_changes_beside_a_changelog_union_pass
    git("switch", "-q", "main")
    write("main.txt", "main only\n")
    git("add", "-A"); git("commit", "-q", "-m", "main: main.txt")
    main = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
    assert_nil repo.verify_union(union_of(main), main: main, head: @head), "main's own change is main's side"
  end

  def test_an_extra_edit_to_a_branch_only_path_holds_and_names_it
    commit = doctored(union_of, { "feature.txt" => "hand edit\n" }, [@main, @head])
    reason = repo.verify_union(commit, main: @main, head: @head)
    assert_match(/feature\.txt/, reason)
  end

  def test_a_main_change_reverted_to_the_head_version_holds
    git("switch", "-q", "main")
    write("main.txt", "main only\n")
    git("add", "-A"); git("commit", "-q", "-m", "main: main.txt")
    main = git("rev-parse", "HEAD")
    commit = doctored(union_of(main), { "main.txt" => nil }, [main, @head])
    assert_match(/main\.txt/, repo.verify_union(commit, main: main, head: @head))
  end

  def test_a_changelog_that_is_not_the_union_holds
    commit = doctored(union_of, { "CHANGELOG.md" => "# Changelog\n\nHand written.\n" }, [@main, @head])
    assert_match(/CHANGELOG\.md is not the union/, repo.verify_union(commit, main: @main, head: @head))
  end

  def test_a_changelog_stored_as_a_symlink_holds
    blob = git_env({}, "hash-object", "-w", "--stdin", stdin: "CHANGELOG.md")
    Dir.mktmpdir do |idx_dir|
      env = { "GIT_INDEX_FILE" => File.join(idx_dir, "index") }
      git_env(env, "read-tree", union_of)
      git_env(env, "update-index", "--add", "--cacheinfo", "120000,#{blob},CHANGELOG.md")
      tree = git_env(env, "write-tree")
      commit = git_env({}, "commit-tree", tree, "-p", @main, "-p", @head, stdin: "symlink")
      assert_match(/CHANGELOG\.md is missing or not a regular file/, repo.verify_union(commit, main: @main, head: @head))
    end
  end

  def test_parents_in_the_wrong_order_hold
    commit = doctored(union_of, {}, [@head, @main])
    assert_match(/parents are not/, repo.verify_union(commit, main: @main, head: @head))
  end

  def test_a_commit_with_one_parent_holds
    commit = doctored(union_of, {}, [@main])
    assert_match(/parents are not/, repo.verify_union(commit, main: @main, head: @head))
  end

  def test_a_path_both_sides_changed_that_git_merged_cleanly_holds
    git("switch", "-q", "main")
    write("shared.txt", "ONE\ntwo\nthree\n")
    git("commit", "-q", "-am", "main: first line")
    main = git("rev-parse", "HEAD")
    git("switch", "-q", "release")
    write("shared.txt", "one\ntwo\nTHREE\n")
    git("commit", "-q", "-am", "release: last line")
    head = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
    commit = doctored(union_of(main, head), {}, [main, head])
    reason = repo.verify_union(commit, main: main, head: head)
    assert_match(/shared\.txt changed on both sides/, reason)
  end

  # Round 2 of #1576: unrelated histories are a reason, and an executable changelog union still verifies.
  def test_an_executable_changelog_union_verifies
    blob = git("rev-parse", "#{union_of}:CHANGELOG.md")
    Dir.mktmpdir do |idx_dir|
      env = { "GIT_INDEX_FILE" => File.join(idx_dir, "index") }
      git_env(env, "read-tree", union_of)
      git_env(env, "update-index", "--add", "--cacheinfo", "100755,#{blob},CHANGELOG.md")
      tree = git_env(env, "write-tree")
      commit = git_env({}, "commit-tree", tree, "-p", @main, "-p", @head, stdin: "exec union")
      assert_nil repo.verify_union(commit, main: @main, head: @head)
    end
  end

  def test_two_merge_bases_hold
    git("switch", "-q", "-c", "m1", @base)
    write("m.txt", "m1\n"); git("add", "-A"); git("commit", "-q", "-m", "m1")
    m1 = git("rev-parse", "HEAD")
    git("switch", "-q", "-c", "h1", @base)
    write("h.txt", "h1\n"); git("add", "-A"); git("commit", "-q", "-m", "h1")
    h1 = git("rev-parse", "HEAD")
    git("switch", "-q", "m1")
    git("merge", "-q", "--no-ff", "-m", "m2", h1)
    m2 = git("rev-parse", "HEAD")
    git("switch", "-q", "h1")
    git("merge", "-q", "--no-ff", "-m", "h2", m1)
    h2 = git("rev-parse", "HEAD")
    assert_equal 2, repo.send(:merge_bases, m2, h2).size, "the setup is a criss-cross"
    commit = doctored(m2, {}, [m2, h2])
    assert_match(/2 merge bases, not one/, repo.verify_union(commit, main: m2, head: h2))
  end

  private

  def write(path, text)
    File.write(File.join(@dir, path), text)
  end

  def git(*args)
    git_env({}, *args)
  end

  def git_env(env, *args, stdin: nil)
    out, err, status = Open3.capture3(env, "git", *args, chdir: @dir, stdin_data: stdin.to_s)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.force_encoding(Encoding::UTF_8).strip
  end
end

# The required contexts of main, read from its rules, judged on the head (#793 decision A): a context
# with no passing run is not green, for CLEAN and DIRTY alike. No network: `gh` is a fake keyed by path.
class RequiredChecksTest < Minitest::Test
  SHA = ("a" * 40).freeze
  SLUG = "owner/repo".freeze
  RULES = "repos/owner/repo/rules/branches/main".freeze
  DEVELOP_RULES = "repos/owner/repo/rules/branches/develop".freeze
  RUNS = "repos/owner/repo/commits/#{SHA}/check-runs".freeze
  STATUSES = "repos/owner/repo/commits/#{SHA}/statuses".freeze
  APP = 15_368

  def run_of(name, conclusion, id: 1, status: "completed", app_id: APP)
    { "id" => id, "name" => name, "status" => status, "conclusion" => conclusion, "app_id" => app_id }
  end

  # A requirement as the rules endpoint's jq prints it: the context and the integration it is pinned to.
  def req(name, pin = nil)
    { "context" => name, "integration_id" => pin }
  end

  # The names that are not met. Strings are unpinned requirements.
  def missing(required, runs: [], statuses: [])
    list = required.map { |r| r.is_a?(String) ? req(r) : r }
    ReleaseMerge::RequiredChecks.missing(list, runs, statuses).map { |r| r["context"] }
  end

  # Replies keyed by path. Each line is what `gh api --paginate --jq` prints: objects as JSON.
  def gh_with(rules: [], develop: [], runs: [], statuses: [], fail: nil)
    replies = { RULES => rules, DEVELOP_RULES => develop, RUNS => runs, STATUSES => statuses }
    lambda do |*args|
      path = args.first.sub(/\?.*/, "")
      next [nil, 1] if fail == path

      lines = replies.fetch(path) { raise "unexpected #{path}" }
      [lines.map { |l| l.is_a?(String) ? l : JSON.generate(l) }.join("\n"), 0]
    end
  end

  def test_a_context_whose_newest_run_passed_is_green
    assert_empty missing(["build"], runs: [run_of("build", "success")])
  end

  def test_a_skipped_context_is_green
    assert_empty missing(["ios"], runs: [run_of("ios", "skipped")])
  end

  def test_a_context_with_no_run_is_not_green
    assert_equal ["Release tooling tests"], missing(["Release tooling tests"], runs: [run_of("build", "success")])
  end

  def test_a_context_still_running_is_not_green
    assert_equal ["build"], missing(["build"], runs: [run_of("build", nil, status: "in_progress")])
  end

  def test_a_context_that_only_cancelled_is_not_green
    assert_equal ["build"], missing(["build"], runs: [run_of("build", "cancelled")])
  end

  def test_an_older_pass_does_not_cover_a_newer_rerun_still_running
    # The rerun has no conclusion yet; the older success it supersedes must not make the context green.
    runs = [run_of("build", "success", id: 1), run_of("build", nil, id: 2, status: "in_progress")]
    assert_equal ["build"], missing(["build"], runs: runs)
  end

  def test_an_older_pass_does_not_cover_a_newer_rerun_still_queued
    runs = [run_of("build", "success", id: 1), run_of("build", nil, id: 2, status: "queued")]
    assert_equal ["build"], missing(["build"], runs: runs)
  end

  def test_a_newer_failure_outweighs_an_older_pass
    runs = [run_of("build", "success", id: 1), run_of("build", "failure", id: 2)]
    assert_equal ["build"], missing(["build"], runs: runs)
  end

  def test_a_rerun_that_passed_after_a_failure_is_green
    runs = [run_of("build", "failure", id: 1), run_of("build", "success", id: 2)]
    assert_empty missing(["build"], runs: runs)
  end

  def test_a_passing_run_does_not_cover_a_failing_status
    statuses = [{ "context" => "build", "state" => "failure" }]
    assert_equal ["build"], missing(["build"], runs: [run_of("build", "success")], statuses: statuses)
  end

  def test_a_passing_commit_status_is_green_for_an_unpinned_context
    assert_empty missing(["Analyze"], statuses: [{ "context" => "Analyze", "state" => "success" }])
  end

  def test_a_same_name_check_from_another_integration_leaves_a_pinned_context_unmet
    # The regression the review asked for: a green "build" from integration 7 must not satisfy a context pinned to 42.
    runs = [run_of("build", "success", app_id: 7)]
    assert_equal ["build"], missing([req("build", 42)], runs: runs)
  end

  def test_a_pinned_context_is_met_by_its_own_integrations_green_run
    runs = [run_of("build", "success", app_id: 42)]
    assert_empty missing([req("build", 42)], runs: runs)
  end

  def test_a_commit_status_never_satisfies_a_pinned_context
    statuses = [{ "context" => "build", "state" => "success" }]
    assert_equal ["build"], missing([req("build", 42)], statuses: statuses)
  end

  def test_a_pinned_context_only_sees_its_own_integrations_failure_when_it_is_the_newest
    runs = [run_of("build", "success", id: 1, app_id: 42), run_of("build", "failure", id: 2, app_id: 42)]
    assert_equal ["build"], missing([req("build", 42)], runs: runs)
  end

  def test_unmet_names_the_contexts_missing_on_the_head
    gh = gh_with(rules: ["build", "Release tooling tests"].map { |c| req(c) }, runs: [run_of("build", "success")])
    assert_equal ["Release tooling tests"], ReleaseMerge::RequiredChecks.unmet(sha: SHA, slug: SLUG, gh: gh)
  end

  def test_a_context_required_only_by_develop_is_judged_too
    # A back-merge lands on develop: its own contexts count, on top of main's, so the merge is never judged by fewer.
    gh = gh_with(rules: [req("build")], develop: [req("Features reach the landing")], runs: [run_of("build", "success")])
    assert_equal ["Features reach the landing"], ReleaseMerge::RequiredChecks.unmet(sha: SHA, slug: SLUG, gh: gh)
  end

  def test_an_unreadable_rules_endpoint_holds_rather_than_passing
    gh = gh_with(fail: RULES)
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) { ReleaseMerge::RequiredChecks.unmet(sha: SHA, slug: SLUG, gh: gh) }
  end

  def test_no_required_contexts_on_either_branch_is_an_error_not_a_pass
    gh = gh_with(rules: [], develop: [])
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) { ReleaseMerge::RequiredChecks.unmet(sha: SHA, slug: SLUG, gh: gh) }
  end

  def test_a_malformed_sha_or_slug_is_refused_before_any_call
    gh = ->(*) { raise "no call expected" }
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) { ReleaseMerge::RequiredChecks.unmet(sha: "main", slug: SLUG, gh: gh) }
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) { ReleaseMerge::RequiredChecks.unmet(sha: SHA, slug: "a b", gh: gh) }
  end

  def cli_unmet(gh, sha: SHA)
    out = StringIO.new
    err = StringIO.new
    code = ReleaseMerge::Cli.run(["unmet", sha], repo: nil, out: out, err: err, slug: SLUG, gh: gh)
    [code, err.string]
  end

  def test_the_cli_exits_0_when_every_required_context_is_green
    code, _err = cli_unmet(gh_with(rules: [req("build")], runs: [run_of("build", "success")]))
    assert_equal 0, code
  end

  def test_the_cli_holds_with_exit_2_and_names_the_missing_context
    code, err = cli_unmet(gh_with(rules: [req("build"), req("Release notes are final")], runs: [run_of("build", "success")]))
    assert_equal ReleaseMerge::Cli::HELD, code
    assert_includes err, "Release notes are final"
  end

  def test_the_cli_exits_1_when_the_rules_cannot_be_read_without_echoing_stderr
    code, err = cli_unmet(gh_with(fail: RULES))
    assert_equal 1, code
    assert_includes err, "gh api exited 1"
  end

  def test_the_cli_refuses_a_missing_sha_with_usage
    out = StringIO.new
    err = StringIO.new
    assert_equal 64, ReleaseMerge::Cli.run(["unmet"], repo: nil, out: out, err: err, slug: SLUG, gh: gh_with)
  end
end

# release.yml promotes the newest vX.Y.Z-rcN tag, so the merge is only safe when that tag is built from the approved
# head (#793). Fake gh: the matching-refs listing, and the peel of an annotated tag.
class ReleaseCandidateTest < Minitest::Test
  SLUG = "owner/repo".freeze
  REFS = "repos/owner/repo/git/matching-refs/tags/v1.4.0-rc".freeze
  A = ("a" * 40).freeze
  B = ("b" * 40).freeze
  T = ("d" * 40).freeze

  def ref(number, sha, type: "commit", name: nil)
    { "ref" => name || "refs/tags/v1.4.0-rc#{number}", "sha" => sha, "type" => type }
  end

  # `peeled` maps an annotated tag object's sha to the commit it names.
  def gh_with(refs, peeled: {}, fail: false)
    lambda do |*args|
      path = args.first.sub(/\?.*/, "")
      next [nil, 1] if fail
      next [refs.map { |r| JSON.generate(r) }.join("\n"), 0] if path == REFS
      next [peeled.fetch(path.split("/").last), 0] if path.start_with?("repos/owner/repo/git/tags/")

      raise "unexpected #{path}"
    end
  end

  def newest(gh)
    ReleaseMerge::ReleaseCandidate.newest_commit(SLUG, "1.4.0", gh: gh)
  end

  def test_the_newest_candidate_is_the_highest_number
    assert_equal B, newest(gh_with([ref(1, A), ref(2, B)]))
  end

  def test_rc10_is_newer_than_rc9
    assert_equal B, newest(gh_with([ref(9, A), ref(10, B)]))
  end

  def test_an_annotated_candidate_tag_is_peeled_to_its_commit
    gh = gh_with([ref(1, A), ref(2, T, type: "tag")], peeled: { T => B })
    assert_equal B, newest(gh)
  end

  def test_no_candidate_is_nil
    assert_nil newest(gh_with([]))
  end

  def test_a_ref_that_is_not_an_rc_number_is_ignored
    assert_equal A, newest(gh_with([ref(1, A), ref(nil, B, name: "refs/tags/v1.4.0-rcx")]))
  end

  def test_an_older_candidate_at_the_head_is_not_enough
    # The newer candidate was built from another commit: production would get that build, not the head.
    gh = gh_with([ref(1, A), ref(2, B)])
    refute ReleaseMerge::ReleaseCandidate.at?(SLUG, "1.4.0", A, gh: gh)
  end

  def test_the_newest_candidate_at_the_head_is_accepted
    assert ReleaseMerge::ReleaseCandidate.at?(SLUG, "1.4.0", B, gh: gh_with([ref(1, A), ref(2, B)]))
  end

  def test_an_unreadable_listing_is_an_error_not_a_pass
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) { newest(gh_with([], fail: true)) }
  end

  def test_a_malformed_version_is_refused_before_any_call
    gh = ->(*) { raise "no call expected" }
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) do
      ReleaseMerge::ReleaseCandidate.newest_commit(SLUG, "1.4.0 --x", gh: gh)
    end
  end

  def test_the_cli_exits_0_when_the_newest_candidate_is_at_the_head
    code = ReleaseMerge::Cli.run(["rc", "1.4.0", B], repo: nil, out: StringIO.new, err: StringIO.new, slug: SLUG, gh: gh_with([ref(1, A), ref(2, B)]))
    assert_equal 0, code
  end

  def test_the_cli_holds_with_exit_2_naming_the_commit_the_newest_candidate_is_built_from
    err = StringIO.new
    code = ReleaseMerge::Cli.run(["rc", "1.4.0", A], repo: nil, out: StringIO.new, err: err, slug: SLUG, gh: gh_with([ref(1, A), ref(2, B)]))
    assert_equal ReleaseMerge::Cli::HELD, code
    assert_includes err.string, B
  end

  def test_the_cli_refuses_a_non_sha_before_any_call
    code = ReleaseMerge::Cli.run(["rc", "1.4.0", "not-a-sha"], repo: nil, out: StringIO.new, err: StringIO.new, slug: SLUG, gh: ->(*) { raise "no call" })
    assert_equal 64, code
  end
end

# An approval counts only on the head it was given on (#793 adversarial pass: a stale approval must hold).
class ApprovedOnHeadTest < Minitest::Test
  SHA = ("b" * 40).freeze
  OLD = ("c" * 40).freeze
  REVIEWS = "repos/owner/repo/pulls/7/reviews".freeze

  # The reply is what the request's --jq prints: one object per APPROVED review (its commit and reviewer), one per
  # line. Every review here is by `maintainer`, who has write access; the permission lookup is answered per login.
  def gh_with(approved_commits, fail: false, permissions: { "maintainer" => "write" }, fail_permission: [])
    reviews = approved_commits.map { |commit| JSON.generate("commit_id" => commit, "login" => "maintainer") }
    lambda do |*args|
      next [nil, 1] if fail

      path = args.first.sub(/\?.*/, "")
      if path == REVIEWS
        [reviews.join("\n"), 0]
      else
        login = path[%r{collaborators/([^/]+)/permission}, 1]
        next [nil, 1] if fail_permission.include?(login)

        [permissions.fetch(login, "none"), 0]
      end
    end
  end

  # Approving reviews by the given logins on one commit, with each login's permission (absent means none).
  PERMISSION_OF = { "reader" => "read", "admin-user" => "admin", "maintainer-user" => "maintain" }.freeze

  def reviews_by(logins, commit: SHA)
    lambda do |*args|
      path = args.first.sub(/\?.*/, "")
      next [logins.map { |login| JSON.generate("commit_id" => commit, "login" => login) }.join("\n"), 0] if path == REVIEWS

      login = path[%r{collaborators/([^/]+)/permission}, 1]
      [PERMISSION_OF.fetch(login, "none"), 0]
    end
  end

  def approved?(gh, commit: SHA)
    ReleaseMerge::RequiredChecks.approved_on?(sha: commit, slug: "owner/repo", pr: 7, gh: gh)
  end

  def changes_requested?(gh, commit: SHA)
    ReleaseMerge::RequiredChecks.changes_requested_on?(sha: commit, slug: "owner/repo", pr: 7, gh: gh)
  end

  # #1393: a request for changes on this head holds the push, whoever filed it; one on another commit does not.
  def test_a_request_for_changes_on_this_head_is_seen
    gh = lambda do |*args|
      [args.last.include?("CHANGES_REQUESTED") ? JSON.generate("commit_id" => SHA) : "", 0]
    end
    assert changes_requested?(gh)
  end

  def test_a_request_for_changes_on_another_commit_is_not_this_head
    gh = ->(*_args) { [JSON.generate("commit_id" => OLD), 0] }
    refute changes_requested?(gh)
  end

  def test_no_request_for_changes_means_the_head_is_not_held
    refute changes_requested?(->(*_args) { ["", 0] })
  end

  def test_an_unreadable_review_list_is_unreadable_not_clean
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) { changes_requested?(->(*_args) { [nil, 1] }) }
  end

  def test_a_read_only_approval_of_this_head_does_not_count
    refute approved?(reviews_by(["reader"]))
  end

  def test_an_approval_by_an_admin_or_a_maintainer_of_this_head_counts
    assert approved?(reviews_by(["admin-user"]))
    assert approved?(reviews_by(["maintainer-user"]))
  end

  def test_a_read_only_approval_does_not_hide_a_write_approval_of_this_head
    assert approved?(reviews_by(["reader", "admin-user"]))
  end

  def test_an_approver_whose_permission_cannot_be_read_does_not_count
    gh = gh_with([SHA], fail_permission: ["maintainer"])
    refute approved?(gh)
  end

  def test_an_approver_with_no_permission_on_the_repository_does_not_count
    gh = gh_with([SHA], permissions: {})
    refute approved?(gh)
  end

  def test_a_login_that_is_not_a_github_login_is_refused_before_any_permission_call
    line = JSON.generate("commit_id" => SHA, "login" => "x/../admin")
    calls = []
    gh = lambda do |*args|
      calls << args.first
      args.first.end_with?("/reviews") ? [line, 0] : [nil, 1]
    end
    refute approved?(gh)
    assert_empty calls.grep(%r{/permission\z})
  end

  def test_the_cli_holds_with_exit_2_for_a_read_only_approval_of_this_head
    code = ReleaseMerge::Cli.run(["approved", "7", SHA], repo: nil, out: StringIO.new, err: StringIO.new, slug: "owner/repo", gh: reviews_by(["reader"]))
    assert_equal ReleaseMerge::Cli::HELD, code
  end

  def test_an_approval_of_this_head_counts
    gh = gh_with([SHA])
    assert ReleaseMerge::RequiredChecks.approved_on?(sha: SHA, slug: "owner/repo", pr: 7, gh: gh)
  end

  def test_an_approval_of_an_older_head_does_not_count
    gh = gh_with([OLD])
    refute ReleaseMerge::RequiredChecks.approved_on?(sha: SHA, slug: "owner/repo", pr: 7, gh: gh)
  end

  def test_a_dismissed_approval_of_this_head_does_not_count
    # The request's jq keeps APPROVED reviews only, so a dismissed review never reaches the list.
    gh = gh_with([])
    refute ReleaseMerge::RequiredChecks.approved_on?(sha: SHA, slug: "owner/repo", pr: 7, gh: gh)
  end

  def test_unreadable_reviews_hold_rather_than_approve
    assert_raises(ReleaseMerge::RequiredChecks::Unreadable) do
      ReleaseMerge::RequiredChecks.approved_on?(sha: SHA, slug: "owner/repo", pr: 7, gh: gh_with([], fail: true))
    end
  end

  def test_the_cli_holds_with_exit_2_for_a_stale_approval
    out = StringIO.new
    err = StringIO.new
    code = ReleaseMerge::Cli.run(["approved", "7", SHA], repo: nil, out: out, err: err, slug: "owner/repo", gh: gh_with([OLD]))
    assert_equal ReleaseMerge::Cli::HELD, code
    assert_includes err.string, "no approving review"
  end

  def test_the_cli_exits_0_for_an_approval_of_this_head
    code = ReleaseMerge::Cli.run(["approved", "7", SHA], repo: nil, out: StringIO.new, err: StringIO.new, slug: "owner/repo", gh: gh_with([SHA]))
    assert_equal 0, code
  end

  def test_the_cli_refuses_a_pr_number_that_is_not_a_number_before_any_call
    gh = ->(*) { raise "no call expected" }
    code = ReleaseMerge::Cli.run(["approved", "7 --x", SHA], repo: nil, out: StringIO.new, err: StringIO.new, slug: "owner/repo", gh: gh)
    assert_equal 1, code
  end
end

# The command line the workflows call (#717 manual merge, #732 rehearsal), run in
# process against a real origin: what it prints, what it exits with, and whether
# origin's main moved. Exit codes: 0 done, 2 held, 3 git merges it cleanly.
class ReleaseMergeCliTest < Minitest::Test
  CHANGELOG_HEAD = "# Changelog\n\nHeader.\n\n".freeze

  def setup
    @origin = Dir.mktmpdir
    @dir = Dir.mktmpdir
    git_in(@origin, "init", "-q", "--bare", "-b", "main")
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    git("remote", "add", "origin", @origin)
    write("CHANGELOG.md", CHANGELOG_HEAD + "## 1.2.0 — x\n\nold\n")
    write("app.txt", "base\n")
    git("add", "-A"); git("commit", "-q", "-m", "base")
    git("push", "-q", "origin", "main")
    @base = git("rev-parse", "HEAD")
    write("CHANGELOG.md", CHANGELOG_HEAD + "## 1.3.0 — y\n\nmain 1.3.0\n\n## 1.2.0 — x\n\nold\n")
    git("commit", "-q", "-am", "main: 1.3.0")
    git("push", "-q", "origin", "main")
    git("switch", "-q", "-c", "release/1.4.0", @base)
    write("CHANGELOG.md", CHANGELOG_HEAD + "## 1.4.0 — z\n\nbranch 1.4.0\n\n## 1.2.0 — x\n\nold\n")
    write("feature.txt", "from the branch\n")
    git("add", "-A"); git("commit", "-q", "-m", "release: 1.4.0")
    git("push", "-q", "origin", "release/1.4.0")
    @branch = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
    @main = git("rev-parse", "HEAD")
  end

  def teardown
    FileUtils.remove_entry(@origin) if @origin && File.directory?(@origin)
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  # #882: the manual path never pushes to a release branch, so `sync` is gone (a usage error). `union` is the
  # manual path's verified union into main (#717, #854): it needs a branch and the head it was approved on.
  def test_sync_is_gone_and_union_needs_a_branch_and_a_head
    code, _out, err = cli("sync", "release/1.4.0")
    assert_equal 64, code
    assert_includes err, "usage"
    code, _out, err = cli("union", "release/1.4.0")
    assert_equal 64, code, err
    code, _out, err = cli("union", "feature/x", @branch)
    assert_equal 64, code, err
    assert_equal @branch, git_in(@origin, "rev-parse", "refs/heads/release/1.4.0"), "origin's branch is untouched"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main")
  end

  # #717 behaviour on the manual path: a CHANGELOG.md-only conflict is resolved with the Sunday union, verified
  # before it is pushed to main, and nothing is pushed to the release branch.
  def test_union_pushes_the_verified_union_to_main_and_not_the_branch
    code, out, err = cli("union", "release/1.4.0", @branch)
    assert_equal 0, code, err
    commit = out.strip
    assert_equal commit, git_in(@origin, "rev-parse", "refs/heads/main"), "main moved to the union"
    assert_equal @branch, git_in(@origin, "rev-parse", "refs/heads/release/1.4.0"), "the release branch is untouched"
    assert_equal [commit, @main, @branch].join(" "), git_in(@origin, "rev-list", "--parents", "-n", "1", commit)
    changelog = git_in(@origin, "show", "#{commit}:CHANGELOG.md")
    assert_includes changelog, "## 1.4.0"
    assert_includes changelog, "## 1.3.0"
    assert_equal "from the branch\n", git_in(@origin, "show", "#{commit}:feature.txt") + "\n"
  end

  def test_union_check_verifies_and_pushes_nothing
    code, out, err = cli("union", "release/1.4.0", @branch, "--check")
    assert_equal 0, code, err
    refute_empty out.strip
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main does not move"
  end

  def test_union_holds_a_conflict_outside_the_changelog_and_pushes_nothing
    git("switch", "-q", "release/1.4.0")
    write("app.txt", "from the branch\n")
    git("commit", "-q", "-am", "branch: app.txt")
    git("push", "-q", "origin", "release/1.4.0")
    branch = git("rev-parse", "HEAD")
    write_and_push_main_edit("app.txt", "from main\n")
    code, _out, err = cli("union", "release/1.4.0", branch)
    assert_equal 2, code
    assert_includes err, "app.txt"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main does not move"
  end

  def test_union_holds_a_branch_that_moved_since_it_was_read_and_pushes_nothing
    code, _out, err = cli("union", "release/1.4.0", @base)
    assert_equal 2, code
    assert_includes err, "nothing was pushed"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main")
  end

  # #1331 review: GitHub may still say DIRTY while git merges the refs cleanly. That is not a conflict the verifier
  # refuses, so it gets its own exit code (the workflow re-polls on it) and nothing is pushed.
  def test_union_of_a_branch_git_merges_cleanly_exits_clean_and_pushes_nothing
    git("switch", "-q", "-c", "release/1.5.0", @main)
    write("other.txt", "clean\n"); git("add", "-A"); git("commit", "-q", "-m", "release: clean")
    git("push", "-q", "origin", "release/1.5.0")
    branch = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
    code, _out, err = cli("union", "release/1.5.0", branch)
    assert_equal ReleaseMerge::Cli::CLEAN, code, err
    refute_equal ReleaseMerge::Cli::HELD, ReleaseMerge::Cli::CLEAN
    assert_includes err, "cleanly"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main does not move"
  end

  # #1331 review: the branch is read before the union is built; if it moves to another head before the push, the
  # union of the old head must not reach main.
  def test_union_holds_a_branch_that_moves_before_the_push_and_pushes_nothing
    moved = nil
    repo = ReleaseMerge::Repo.new(dir: @dir)
    test = self
    # The branch moves right after fetch_branch read it at the approved head, so the union is built from that head.
    calls = 0
    repo.define_singleton_method(:fetch_branch) do |branch|
      sha = super(branch)
      calls += 1
      moved = test.send(:push_a_new_branch_commit) if calls == 1
      sha
    end
    out = StringIO.new
    err = StringIO.new
    code = ReleaseMerge::Cli.run(["union", "release/1.4.0", @branch], repo: repo, out: out, err: err)
    assert_equal ReleaseMerge::Cli::HELD, code, err.string
    assert_includes err.string, "release/1.4.0"
    assert_includes err.string, "nothing was pushed"
    assert_equal moved, git_in(@origin, "rev-parse", "refs/heads/release/1.4.0")
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main does not move"
  end

  def test_rehearse_prints_the_verdict_and_tree_and_moves_nothing
    code, out, err = cli("rehearse", "1.4.0")
    assert_equal 0, code, err
    assert_includes out, "verdict: union of both sides for CHANGELOG.md"
    assert_match(/^tree [0-9a-f]{40}$/, out)
    assert_includes out, "changes on main"
    assert_includes out, "not pushed"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main")
    assert_empty git_in(@origin, "for-each-ref", "refs/heads/rehearsal")
  end

  def test_rehearse_push_puts_the_merge_on_a_throwaway_ref_and_deletes_it
    code, out, err = cli("rehearse", "1.4.0", "--push")
    assert_equal 0, code, err
    assert_includes out, "pushed to refs/heads/rehearsal/1.4.0"
    assert_empty git_in(@origin, "for-each-ref", "refs/heads/rehearsal"), "the ref is deleted after"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main does not move"
  end

  def test_rehearse_holds_a_branch_with_a_path_outside_the_allow_list
    write_and_push_main_edit("app.txt", "main edit\n")
    git("switch", "-q", "-c", "release/1.5.0", @base)
    write("app.txt", "branch edit\n"); git("commit", "-q", "-am", "release: app")
    git("push", "-q", "origin", "release/1.5.0")
    code, out, _err = cli("rehearse", "1.5.0", "--push")
    assert_equal ReleaseMerge::Cli::HELD, code
    assert_includes out, "verdict: held"
    assert_empty git_in(@origin, "for-each-ref", "refs/heads/rehearsal")
  end

  def test_delete_ref_ignores_a_ref_that_is_already_gone
    # Raises, and fails the test, unless a missing ref is treated as deleted.
    ReleaseMerge::Repo.new(dir: @dir).delete_ref("refs/heads/rehearsal/never-pushed")
  end

  def test_rehearse_push_reports_a_ref_that_will_not_delete
    # A pre-receive hook on origin refuses every deletion, so the push lands and the cleanup cannot.
    hook = File.join(@origin, "hooks", "pre-receive")
    File.write(hook, "#!/bin/sh\nwhile read old new ref; do\n  [ \"$new\" = 0000000000000000000000000000000000000000 ] && exit 1\ndone\nexit 0\n")
    File.chmod(0o755, hook)
    code, out, err = cli("rehearse", "1.4.0", "--push")
    assert_equal 1, code
    assert_includes out, "pushed to refs/heads/rehearsal/1.4.0"
    assert_includes err, "may remain on origin"
    assert_equal "refs/heads/rehearsal/1.4.0", git_in(@origin, "for-each-ref", "--format=%(refname)", "refs/heads/rehearsal")
  end

  def test_a_version_that_is_not_x_y_z_is_refused
    code, _out, err = cli("rehearse", "1.4.0 --push")
    assert_equal 64, code
    assert_includes err, "usage"
    assert_empty git_in(@origin, "for-each-ref", "refs/heads/rehearsal")
  end

  def test_an_unknown_command_is_a_usage_error
    code, _out, err = cli("bogus")
    assert_equal 64, code
    assert_includes err, "usage"
  end

  # #1332: the rehearsal judges drift against the head, so a main-only change holds the verdict and moves nothing.
  def test_rehearse_holds_when_main_carries_a_change_the_branch_lacks
    write_and_push_main_edit("app.txt", "hotfix\n")
    code, out, _err = cli("rehearse", "1.4.0")
    assert_equal 2, code
    assert_includes out, "verdict: held, main has 1 change that release/1.4.0 was not built from"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main is untouched"
  end

  # #1332: drift is judged on origin's main against the candidate sha. Clean when main only carries CHANGELOG.md.
  def test_drift_is_clean_when_main_carries_only_changelog
    code, out, err = cli("drift", "release/1.4.0", @branch)
    assert_equal 0, code, err
    assert_equal "", out
  end

  def test_drift_holds_naming_a_main_only_change_the_candidate_lacks
    write_and_push_main_edit("app.txt", "hotfix\n")
    code, out, err = cli("drift", "release/1.4.0", @branch)
    assert_equal 2, code
    assert_equal "app.txt\n", out
    assert_includes err, "held: main has 1 change that release/1.4.0 was not built from"
    assert_includes err, "A release branch conflicts with main"
  end

  # #1369 review: the head moved H0 -> H1 while ship waited, and the checkout only has H0. drift fetches the branch,
  # so H1 is readable and judged, rather than the run stopping on an object it cannot read.
  def test_drift_judges_a_head_pushed_after_the_checkout
    moved = push_a_new_branch_commit
    code, out, err = cli("drift", "release/1.4.0", moved)
    assert_equal 0, code, err
    assert_equal "", out
  end

  # A branch origin does not have cannot be fetched: that is unreadable (1), never a pass.
  def test_drift_of_a_branch_origin_lacks_is_unreadable_not_clean
    code, out, _err = cli("drift", "hotfix/1.3.1", @branch)
    assert_equal 1, code
    assert_equal "", out
  end

  def test_drift_is_a_usage_error_without_a_release_or_hotfix_branch_name
    code, _out, err = cli("drift", "main", @branch)
    assert_equal 64, code
    assert_includes err, "usage"
  end

  # #1393: the union's own read of the review, just before the push. The fake answers each review query by the
  # --jq it is given, as gh would: a request for changes and an approval are different filters on the same path.
  def review_gh(approved: [], changes: [])
    lambda do |*args|
      jq = args.last.to_s
      next [changes.map { |commit| JSON.generate("commit_id" => commit) }.join("\n"), 0] if jq.include?("CHANGES_REQUESTED")
      next [approved.map { |commit| JSON.generate("commit_id" => commit, "login" => "maintainer") }.join("\n"), 0] if jq.include?("APPROVED")

      [args.first.include?("/collaborators/") ? "write" : "", 0]
    end
  end

  def cli_with_gh(gh, *argv)
    out = StringIO.new
    err = StringIO.new
    code = ReleaseMerge::Cli.run(argv, repo: ReleaseMerge::Repo.new(dir: @dir), out: out, err: err, slug: "owner/repo", gh: gh)
    [code, out.string, err.string]
  end

  def test_union_with_an_approval_and_no_request_for_changes_pushes
    code, out, err = cli_with_gh(review_gh(approved: [@branch]), "union", "release/1.4.0", @branch, "--pr", "7")
    assert_equal 0, code, err
    assert_equal out.strip, git_in(@origin, "rev-parse", "refs/heads/main"), "main moved to the union"
  end

  def test_a_request_for_changes_filed_after_the_approval_holds_the_union_and_pushes_nothing
    code, _out, err = cli_with_gh(review_gh(approved: [@branch], changes: [@branch]), "union", "release/1.4.0", @branch, "--pr", "7")
    assert_equal ReleaseMerge::Cli::HELD, code, err
    assert_includes err, "request for changes"
    assert_includes err, "nothing was pushed"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main"), "main does not move"
  end

  def test_no_approval_on_the_head_holds_the_union_with_the_pr_option
    code, _out, err = cli_with_gh(review_gh(approved: []), "union", "release/1.4.0", @branch, "--pr", "7")
    assert_equal ReleaseMerge::Cli::HELD, code, err
    assert_includes err, "no approving review"
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main")
  end

  def test_a_request_for_changes_on_an_older_commit_does_not_hold_this_head
    older = ("e" * 40)
    code, _out, err = cli_with_gh(review_gh(approved: [@branch], changes: [older]), "union", "release/1.4.0", @branch, "--pr", "7")
    assert_equal 0, code, err
  end

  def test_union_pr_option_must_be_a_number
    code, _out, err = cli_with_gh(review_gh(approved: [@branch]), "union", "release/1.4.0", @branch, "--pr", "7x")
    assert_equal 64, code, err
    assert_equal @main, git_in(@origin, "rev-parse", "refs/heads/main")
  end

  private

  # Pushes one more commit to origin's release/1.4.0 from a second clone, as a late push to the branch would.
  def push_a_new_branch_commit
    other = Dir.mktmpdir
    git_in(other, "clone", "-q", "-b", "release/1.4.0", @origin, ".")
    git_in(other, "-c", "user.email=t@example.com", "-c", "user.name=test", "commit", "-q", "--allow-empty", "-m", "late")
    git_in(other, "push", "-q", "origin", "release/1.4.0")
    git_in(other, "rev-parse", "HEAD")
  ensure
    FileUtils.remove_entry(other) if other && File.directory?(other)
  end

  # Moves origin's main by one commit that edits `path`, as a later merge into main would.
  def write_and_push_main_edit(path, text)
    git("switch", "-q", "main")
    write(path, text); git("commit", "-q", "-am", "main: #{path}")
    git("push", "-q", "origin", "main")
    @main = git("rev-parse", "HEAD")
  end

  def cli(*argv)
    out = StringIO.new
    err = StringIO.new
    code = ReleaseMerge::Cli.run(argv, repo: ReleaseMerge::Repo.new(dir: @dir), out: out, err: err)
    [code, out.string, err.string]
  end

  def write(path, text)
    File.write(File.join(@dir, path), text)
  end

  def git(*args)
    git_in(@dir, *args)
  end

  def git_in(dir, *args)
    out, err, status = Open3.capture3("git", *args, chdir: dir)
    raise "git #{args.join(' ')} failed: #{err}" unless status.success?

    out.force_encoding(Encoding::UTF_8).strip
  end
end

# #1332: the drift hold. main may carry CHANGELOG.md and other versions' release metadata that a branch lacks;
# anything else main carries that the candidate was not built from holds. Real repos, real merge-tree.
class ReleaseMetadataTest < Minitest::Test
  def test_another_versions_changelog_note_and_play_notes_are_exempt
    assert ReleaseMerge::ReleaseMetadata.other_version?("docs/changelog/1.0.0.md", "1.1.0")
    assert ReleaseMerge::ReleaseMetadata.other_version?("fastlane/release-notes/v1.0.0/en-US.txt", "1.1.0")
    assert ReleaseMerge::ReleaseMetadata.other_version?("fastlane/release-notes/v1.0.0/fr-FR.txt", "1.1.0")
  end

  def test_the_version_being_shipped_is_never_exempt
    refute ReleaseMerge::ReleaseMetadata.other_version?("docs/changelog/1.1.0.md", "1.1.0")
    refute ReleaseMerge::ReleaseMetadata.other_version?("fastlane/release-notes/v1.1.0/en-US.txt", "1.1.0")
  end

  def test_loose_and_nested_names_are_not_exempt
    [
      "docs/changelog/1.0.0.md.orig",
      "docs/changelog/1.0.01.md",
      "docs/changelog/1.0.0.md/extra.md",
      "docs/changelog/v1.0.0.md",
      "docs/changelog/1.0.0.txt",
      "fastlane/release-notes/v1.0.0x/en-US.txt",
      "fastlane/release-notes/v1.0.01/en-US.txt",
      "fastlane/release-notes/v1.0.0/sub/en-US.txt",
      "fastlane/release-notes/1.0.0/en-US.txt",
      "fastlane/release-notes/v1.0.0",
      "app/fastlane/release-notes/v1.0.0/en-US.txt",
      "CHANGELOG.md"
    ].each do |path|
      refute ReleaseMerge::ReleaseMetadata.other_version?(path, "1.1.0"), path
    end
  end
end

class DriftTest < Minitest::Test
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

  def setup
    @dir = Dir.mktmpdir
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.0.0 — x\n\nold\n")
    write("app/src.txt", "v0\n")
    git("add", "-A"); git("commit", "-q", "-m", "base")
    @base = git("rev-parse", "HEAD")
    git("switch", "-q", "-c", "develop")
    git("switch", "-q", "-c", "release/1.1.0")
    write("app/feat.txt", "feature\n")
    git("add", "-A"); git("commit", "-q", "-m", "release: 1.1.0 start")
    @head = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def repo = ReleaseMerge::Repo.new(dir: @dir)

  def commit_on_main(files, message)
    files.each { |path, text| write(path, text) }
    git("add", "-A"); git("commit", "-q", "-m", message)
    git("rev-parse", "HEAD")
  end

  # The normal staggered release: 1.0.0 (already merged) left its note and Play notes on main, which 1.1.0 never had.
  def test_a_staggered_release_passes_with_only_the_previous_versions_metadata_on_main
    commit_on_main({ "docs/changelog/1.0.0.md" => "notes\n", "fastlane/release-notes/v1.0.0/en-US.txt" => "Play\n",
                     "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.0.0 — x\n\nold\n## 0.9.0 — y\n\nolder\n" }, "merge 1.0.0")
    assert_equal [], repo.drift(repo.rev_parse("main"), @head, "1.1.0")
  end

  def test_a_hotfix_on_main_that_the_candidate_was_not_built_from_holds_and_is_named
    commit_on_main({ "app/src.txt" => "v0 hotfixed\n", "docs/changelog/1.0.0.md" => "notes\n" }, "hotfix 1.0.1 merged")
    assert_equal ["app/src.txt"], repo.drift(repo.rev_parse("main"), @head, "1.1.0")
  end

  def test_a_change_main_and_the_branch_both_carry_is_not_drift
    commit_on_main({ "app/src.txt" => "fixed\n" }, "fix on main")
    git("switch", "-q", "release/1.1.0")
    write("app/src.txt", "fixed\n")
    git("commit", "-q", "-am", "fix forwarded")
    built = git("rev-parse", "HEAD")
    git("switch", "-q", "main")
    assert_equal [], repo.drift(repo.rev_parse("main"), built, "1.1.0")
  end

  def test_the_shipped_versions_own_metadata_on_main_holds
    commit_on_main({ "docs/changelog/1.1.0.md" => "notes\n" }, "stray 1.1.0 note")
    assert_equal ["docs/changelog/1.1.0.md"], repo.drift(repo.rev_parse("main"), @head, "1.1.0")
  end

  # #1369 review: an exemption matches the exact path bytes. A main-only "CHANGELOG.md " or " CHANGELOG.md" is a
  # different file, not the changelog, and holds under its own name.
  def test_a_path_that_only_looks_exempt_after_stripping_spaces_holds
    paths = ["CHANGELOG.md ", " CHANGELOG.md", "docs/changelog/1.0.0.md "]
    commit_on_main(paths.to_h { |path| [path, "x\n"] }, "lookalikes")
    assert_equal paths.sort, repo.drift(repo.rev_parse("main"), @head, "1.1.0").sort
  end

  def test_the_drift_reason_names_the_paths_and_points_at_the_runbook
    reason = ReleaseMerge.drift_reason(["app/src.txt"], "release/1.1.0")
    assert_includes reason, "app/src.txt"
    assert_includes reason, "release/1.1.0"
    assert_includes reason, "A release branch conflicts with main"
    assert_includes ReleaseMerge.drift_reason(%w[a b], "hotfix/1.0.1"), "2 changes"
  end
end

# The sync merge (#c): main merged INTO a release branch. Each conflict resolves only by its fixed rule; a code
# conflict fails closed. verify_sync recomputes the merge from the two heads and compares trees, so a commit made by
# hand is refused however it is shaped.
class SyncMergeTest < Minitest::Test
  ADR = "docs/adr/0030-staged-releases.md"
  NOTES = "fastlane/release-notes/v1.2.0/en-US.txt"

  def setup
    @dir = Dir.mktmpdir
    git("init", "-q", "-b", "main")
    git("config", "user.email", "t@example.com")
    git("config", "user.name", "test")
    git("config", "commit.gpgsign", "false")
    write("CHANGELOG.md", "# Changelog\n\nHeader.\n\n## 1.2.0 — x\n\nold\n")
    write("app.txt", "base\n")
    write(ADR, "# ADR 30\n\nThe decision.\n")
    write(NOTES, "base notes\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    @base = git("rev-parse", "HEAD")
    git("switch", "-q", "-c", "release", @base)
  end

  def teardown
    FileUtils.remove_entry(@dir) if @dir && File.directory?(@dir)
  end

  def repo = (@repo ||= ReleaseMerge::Repo.new(dir: @dir))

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

  # Main gets `main_edits`, the release branch gets `release_edits`; returns [release_head, main_head].
  def diverge(release_edits, main_edits)
    git("switch", "-q", "--detach", @base)
    main_edits.each { |path, text| write(path, text) }
    git("add", "-A")
    git("commit", "-q", "-m", "main edit")
    main = git("rev-parse", "HEAD")
    git("switch", "-q", "release")
    release_edits.each { |path, text| write(path, text) }
    git("add", "-A")
    git("commit", "-q", "-m", "release edit")
    [git("rev-parse", "HEAD"), main]
  end

  def test_both_sides_amending_an_adr_resolve_to_the_union_and_build_a_merge
    release, main = diverge({ ADR => "# ADR 30\n\nThe decision.\n\n2026-12-03 release amendment\n" },
                            { ADR => "# ADR 30\n\nThe decision.\n\n2026-12-12 main amendment\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_equal [release, main], git("rev-list", "--parents", "-n", "1", result[:commit]).split[1..]
    text = git("show", "#{result[:commit]}:#{ADR}")
    assert_includes text, "release amendment"
    assert_includes text, "main amendment"
    refute_includes text, "<<<<<<<"
  end

  def test_a_code_conflict_is_refused_for_a_person_with_no_commit
    release, main = diverge({ "app.txt" => "release\n" }, { "app.txt" => "main\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:commit]
    assert_match(/app\.txt/, result[:reason])
  end

  def test_a_conflicting_release_note_takes_the_release_branch_side
    release, main = diverge({ NOTES => "release notes\n" }, { NOTES => "main notes\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_equal "release notes", git("show", "#{result[:commit]}:#{NOTES}")
  end

  def test_a_note_the_release_deleted_stays_deleted
    git("switch", "-q", "--detach", @base)
    write(NOTES, "main notes\n")
    git("commit", "-qam", "main edits the note")
    main = git("rev-parse", "HEAD")
    git("switch", "-q", "release")
    git("rm", "-q", NOTES)
    git("commit", "-q", "-m", "release deletes the note")
    release = git("rev-parse", "HEAD")
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_equal "", git("ls-tree", result[:commit], NOTES)
  end

  def test_a_changelog_conflict_takes_the_changelog_union
    release, main = diverge({ "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.4.0 — z\n\nbranch\n\n## 1.2.0 — x\n\nold\n" },
                            { "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.3.0 — y\n\nmain\n\n## 1.2.0 — x\n\nold\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_equal %w[1.4.0 1.3.0 1.2.0], git("show", "#{result[:commit]}:CHANGELOG.md").scan(/^## (\d+\.\d+\.\d+)/).flatten
  end

  # Round 1 of #1576: a quoted path is read as its name, a refused resolution is a reason, the mode is kept, and the
  # changelog header is main's unless the frozen-history rule names the release's.
  # Puts a file on the base (under the release branch, so the diverge helper starts from it), and moves @base to it.
  def base_with(path, text, mode: "100644")
    git("switch", "-q", "release")
    write(path, text)
    File.chmod(0o755, File.join(@dir, path)) if mode == "100755"
    git("add", "-A")
    git("commit", "-q", "-m", "base #{path}")
    @base = git("rev-parse", "HEAD")
  end

  def test_an_adr_whose_name_needs_quoting_still_resolves_to_the_union
    quoted = "docs/adr/quote\".md"
    base_with(quoted, "# Q\n\nbase\n")
    release, main = diverge({ quoted => "# Q\n\nbase\n\nrelease amendment\n" },
                            { quoted => "# Q\n\nbase\n\nmain amendment\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_includes git("show", "#{result[:commit]}:#{quoted}"), "main amendment"
  end

  def test_a_changelog_section_both_sides_changed_differently_is_a_reason_not_an_exception
    release, main = diverge({ "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.3.0 — x\n\nrelease text\n\n## 1.2.0 — x\n\nold\n" },
                            { "CHANGELOG.md" => "# Changelog\n\nHeader.\n\n## 1.3.0 — x\n\nmain text\n\n## 1.2.0 — x\n\nold\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:commit]
    assert_match(/1\.3\.0/, result[:reason])
  end

  def test_a_note_both_sides_edit_keeps_its_executable_mode
    base_with(NOTES, "base notes\n", mode: "100755")
    release, main = diverge({ NOTES => "release notes\n" }, { NOTES => "main notes\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_equal "100755", git("ls-tree", result[:commit], NOTES).split.first
  end

  def test_the_changelog_keeps_the_frozen_history_header_the_release_names
    release, main = diverge({ "CHANGELOG.md" => "# Changelog\n\nFrozen history: see docs/changelog/.\n\n## 1.4.0 — z\n\nbranch\n\n## 1.2.0 — x\n\nold\n" },
                            { "CHANGELOG.md" => "# Changelog\n\nold header\n\n## 1.3.0 — y\n\nmain\n\n## 1.2.0 — x\n\nold\n" })
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:reason]
    assert_match(/docs\/changelog/, git("show", "#{result[:commit]}:CHANGELOG.md").lines.first(4).join)
  end

  def test_two_merge_bases_are_refused
    release, main = diverge({ "feature.txt" => "x\n" }, { "other.txt" => "y\n" })
    repo.define_singleton_method(:merge_bases) { |*_args| [@base, "deadbeef"] }
    result = repo.sync_merge(release, main, message: "sync")
    assert_nil result[:commit]
    assert_match(/merge bases/, result[:reason])
  end

  def test_unrelated_histories_are_a_reason_not_an_exception
    git("switch", "-q", "--orphan", "unrelated")
    write("other.txt", "unrelated\n")
    git("add", "-A")
    git("commit", "-q", "-m", "unrelated root")
    unrelated = git("rev-parse", "HEAD")
    git("switch", "-q", "release")
    result = repo.sync_merge("release", unrelated, message: "sync")
    assert_nil result[:commit]
    assert_match(/merge bases/, result[:reason])
    assert_equal [], result[:conflicts]
  end

  def test_verify_sync_accepts_the_builders_own_commit
    release, main = diverge({ ADR => "# ADR 30\n\nThe decision.\n\nrelease\n" },
                            { ADR => "# ADR 30\n\nThe decision.\n\nmain\n" })
    commit = repo.sync_merge(release, main, message: "sync")[:commit]
    assert_nil repo.verify_sync(commit, release: release, main: main)
  end

  def test_verify_sync_refuses_a_commit_whose_tree_was_changed_by_hand
    release, main = diverge({ "feature.txt" => "x\n" }, { "other.txt" => "y\n" })
    built = repo.sync_merge(release, main, message: "sync")[:commit]
    write("evil.txt", "not in either side\n")
    git("add", "-A")
    tampered_tree = git("write-tree")
    forged = git("commit-tree", tampered_tree, "-p", release, "-p", main, "-m", "forged")
    refute_equal git("rev-parse", "#{built}^{tree}"), git("rev-parse", "#{forged}^{tree}")
    assert_match(/tree/, repo.verify_sync(forged, release: release, main: main))
  end

  def test_verify_sync_refuses_reversed_parents
    release, main = diverge({ "feature.txt" => "x\n" }, { "other.txt" => "y\n" })
    reversed = repo.sync_merge(main, release, message: "sync")[:commit]
    assert_match(/parents/, repo.verify_sync(reversed, release: release, main: main))
  end
end
