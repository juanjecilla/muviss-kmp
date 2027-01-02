require "minitest/autorun"
require "fileutils"
require "open3"
require "tmpdir"
require_relative "../release_carriage"

# Whether a replacement release carries every commit of the version it replaces (#1879), over real repositories: a bare
# origin, the clone that builds the release lines, and the checkout the command runs in. Nothing here is faked, because
# the answer rests on what git itself says about ancestry, diffs and merges.
class ReleaseCarriageTest < Minitest::Test
  OLD = "1.8.0".freeze
  NEW = "1.9.0".freeze

  def setup
    @dir = Dir.mktmpdir
    @work = File.join(@dir, "work")
    @checkout = File.join(@dir, "checkout")
    sh(@dir, "git", "init", "-q", "--bare", "-b", "develop", "origin.git")
    sh(@dir, "git", "clone", "-q", "origin.git", "work")
    sh(@work, "git", "symbolic-ref", "HEAD", "refs/heads/develop")
    @lines = (1..40).map { |n| "line #{n}" }
    commit("base", "app.txt" => text, "other.txt" => "other\n")
    push("develop")
    cut(OLD)
  end

  def teardown
    FileUtils.remove_entry(@dir)
  end

  # ---- the repositories ------------------------------------------------------

  ENV_ID = { "GIT_AUTHOR_NAME" => "t", "GIT_AUTHOR_EMAIL" => "t@invalid", "GIT_COMMITTER_NAME" => "t",
             "GIT_COMMITTER_EMAIL" => "t@invalid", "GIT_CONFIG_GLOBAL" => "/dev/null", "GIT_CONFIG_SYSTEM" => "/dev/null" }.freeze

  def sh(dir, *cmd, ok: true)
    out, err, status = Open3.capture3(ENV_ID, *cmd, chdir: dir)
    raise "#{cmd.join(' ')}: #{err}#{out}" if ok && !status.success?

    out.strip
  end

  def git(*args, ok: true)
    sh(@work, "git", *args, ok: ok)
  end

  # app.txt with some lines replaced: {5 => "five"}.
  def text(changes = {})
    @lines.each_with_index.map { |line, i| "#{changes.fetch(i + 1, line)}\n" }.join
  end

  def commit(subject, files)
    files.each do |path, body|
      FileUtils.mkdir_p(File.dirname(File.join(@work, path)))
      File.binwrite(File.join(@work, path), body)
    end
    git("add", "-A")
    git("commit", "-q", "--allow-empty", "-m", subject)
    git("rev-parse", "HEAD")
  end

  def push(*refs)
    git("push", "-q", "--force", "origin", *refs)
  end

  # A release branch from develop, with the notes only it has, as start-release.sh writes them.
  def cut(version)
    git("switch", "-q", "-c", "release/#{version}", "develop")
    commit("chore(release): start #{version}", "fastlane/release-notes/v#{version}/en-US.txt" => "notes of #{version}\n",
                                               "docs/changelog/#{version}.md" => "changes of #{version}\n")
    push("release/#{version}")
  end

  def on(branch)
    git("switch", "-q", branch)
    yield.tap { push(branch) }
  end

  def fix(subject = "fix: five (#10)", files = { "app.txt" => text(5 => "five") })
    on("release/#{OLD}") { commit(subject, files) }
  end

  # A fresh clone each time, as the workflow's checkout is.
  def result
    FileUtils.rm_rf(@checkout)
    sh(@dir, "git", "clone", "-q", "origin.git", "checkout")
    ReleaseCarriage::Repo.new(dir: @checkout).compare(OLD, NEW)
  end

  def missing
    result.missing.map(&:sha)
  end

  # ---- carried ---------------------------------------------------------------

  def test_a_version_with_only_its_own_release_notes_has_nothing_to_carry
    cut(NEW)
    assert_empty missing
  end

  def test_a_commit_the_replacement_contains_is_carried
    fix
    git("switch", "-q", "-c", "release/#{NEW}", "release/#{OLD}")
    push("release/#{NEW}")
    assert_empty missing
  end

  def test_a_cherry_picked_fix_is_carried_although_its_sha_and_its_line_numbers_differ
    sha = fix
    cut(NEW)
    on("release/#{NEW}") do
      commit("feat: a new first line", "app.txt" => "a new first line\n#{text}")
      git("cherry-pick", sha)
    end
    assert_empty missing
  end

  # forward-fix.sh leaves the notes of another version out of a forward, so the two patches differ there and nowhere else.
  def test_a_forward_that_left_out_the_versions_own_notes_is_carried
    fix("fix: five, with its note (#10)", "app.txt" => text(5 => "five"),
                                          "fastlane/release-notes/v#{OLD}/en-US.txt" => "notes of #{OLD}, edited\n")
    cut(NEW)
    on("release/#{NEW}") { commit("chore(release): forward #10 to release/#{NEW} (#11)", "app.txt" => text(5 => "five")) }
    assert_empty missing
  end

  def test_a_merged_pull_request_is_carried_by_one_commit_with_the_whole_change
    on("release/#{OLD}") do
      git("switch", "-q", "-c", "fix/two-steps")
      commit("step one", "app.txt" => text(5 => "half"))
      commit("step two", "app.txt" => text(5 => "five"))
      git("switch", "-q", "release/#{OLD}")
      git("merge", "-q", "--no-ff", "-m", "Merge pull request #10", "fix/two-steps")
    end
    cut(NEW)
    on("release/#{NEW}") { commit("chore(release): forward #10 (#11)", "app.txt" => text(5 => "five")) }
    assert_empty missing
  end

  def test_a_clean_merge_is_carried_once_each_of_its_commits_is
    picked = nil
    on("release/#{OLD}") do
      git("switch", "-q", "-c", "fix/two-files")
      picked = [commit("one", "app.txt" => text(5 => "five")), commit("two", "other.txt" => "changed\n")]
      git("switch", "-q", "release/#{OLD}")
      git("merge", "-q", "--no-ff", "-m", "Merge pull request #10", "fix/two-files")
    end
    cut(NEW)
    on("release/#{NEW}") { picked.each { |sha| git("cherry-pick", sha) } }
    assert_empty missing
  end

  # ---- not carried -----------------------------------------------------------

  def test_a_fix_the_replacement_lacks_is_missing_with_its_subject
    sha = fix
    cut(NEW)
    found = result.missing
    assert_equal [sha], found.map(&:sha)
    assert_equal "fix: five (#10)", found.first.subject
    assert_nil found.first.hint
  end

  def test_a_fix_only_on_develop_is_missing_from_a_replacement_cut_before_it
    cut(NEW)
    sha = fix
    on("develop") { git("cherry-pick", sha) }
    assert_equal [sha], missing
  end

  # The patch of a forward whose conflict a person resolved differs from the fix, so it proves nothing by itself: the fix
  # is missing, and the forward is named for a person to compare.
  def test_a_forward_with_a_resolved_conflict_is_missing_and_names_the_forward
    sha = fix
    cut(NEW)
    forward = on("release/#{NEW}") do
      commit("refactor: line 5", "app.txt" => text(5 => "line five, reworded"))
      commit("chore(release): forward #10 to release/#{NEW} (#11)", "app.txt" => text(5 => "five, reworded"))
    end
    found = result.missing
    assert_equal [sha], found.map(&:sha)
    assert_includes found.first.hint, forward
    assert_includes found.first.hint, "forward #10 to release/#{NEW} (#11)"
  end

  def test_a_forward_of_another_pull_request_is_no_hint
    fix
    cut(NEW)
    on("release/#{NEW}") { commit("chore(release): forward #100 to release/#{NEW} (#101)", "other.txt" => "x\n") }
    assert_nil result.missing.first.hint
  end

  def test_a_partial_forward_is_missing
    sha = fix("fix: two files (#10)", "app.txt" => text(5 => "five"), "other.txt" => "changed\n")
    cut(NEW)
    on("release/#{NEW}") { commit("half", "app.txt" => text(5 => "five")) }
    assert_equal [sha], missing
  end

  def test_an_indentation_only_difference_is_missing
    sha = fix("fix: indent (#10)", "app.txt" => text(5 => "  line 5"))
    cut(NEW)
    on("release/#{NEW}") { commit("other indent", "app.txt" => text(5 => "    line 5")) }
    assert_equal [sha], missing
  end

  def test_two_different_binary_changes_to_one_path_do_not_match
    sha = fix("fix: icon (#10)", "icon.bin" => "\x00\x01\x02".b)
    cut(NEW)
    on("release/#{NEW}") { commit("another icon", "icon.bin" => "\x00\x01\x03".b) }
    assert_equal [sha], missing
  end

  def test_the_same_binary_change_matches
    sha = fix("fix: icon (#10)", "icon.bin" => "\x00\x01\x02".b)
    cut(NEW)
    on("release/#{NEW}") { git("cherry-pick", sha) }
    assert_empty missing
  end

  def test_a_mode_change_alone_is_missing
    sha = on("release/#{OLD}") do
      git("update-index", "--chmod=+x", "other.txt")
      git("commit", "-q", "-m", "fix: executable (#10)")
      git("reset", "-q", "--hard")
      git("rev-parse", "HEAD")
    end
    cut(NEW)
    assert_equal [sha], missing
  end

  # A subject proves nothing: the exemption is by path, and by this version's own notes only.
  def test_a_commit_that_calls_itself_release_housekeeping_but_changes_code_is_missing
    sha = fix("chore(release): refresh the #{OLD} release notes",
              "app.txt" => text(5 => "five"), "docs/changelog/#{OLD}.md" => "edited\n")
    cut(NEW)
    assert_equal [sha], missing
  end

  def test_a_change_to_the_replacements_own_notes_is_compared
    sha = fix("docs: the next notes (#10)", "fastlane/release-notes/v#{NEW}/en-US.txt" => "a promise\n")
    cut(NEW)
    assert_equal [sha], missing
  end

  # A merge can hold work of its own. Its two sides being carried says nothing about that.
  def test_a_merge_with_a_resolution_of_its_own_is_missing_even_when_both_sides_are_carried
    merge = nil
    on("release/#{OLD}") do
      git("switch", "-q", "-c", "side")
      commit("side", "app.txt" => text(5 => "side"))
      git("switch", "-q", "release/#{OLD}")
      commit("ours", "app.txt" => text(5 => "ours"))
      git("merge", "-q", "side", ok: false)
      merge = commit("Merge side", "app.txt" => text(5 => "ours and side"))
    end
    cut(NEW)
    on("release/#{NEW}") do
      commit("side", "app.txt" => text(5 => "side"))
      commit("back", "app.txt" => text)
      commit("ours", "app.txt" => text(5 => "ours"))
    end
    assert_equal [merge], missing
  end

  # Git recomputes no merge of three sides, so nothing can be said about it.
  def test_an_octopus_merge_is_missing
    merge = nil
    on("release/#{OLD}") do
      { "a" => "a.txt", "b" => "b.txt" }.each do |branch, path|
        git("switch", "-q", "-c", branch, "release/#{OLD}")
        commit(branch, path => "x\n")
      end
      git("switch", "-q", "release/#{OLD}")
      commit("ours", "c.txt" => "x\n")
      git("merge", "-q", "-m", "octopus", "a", "b")
      merge = git("rev-parse", "HEAD")
    end
    cut(NEW)
    on("release/#{NEW}") { %w[a b c].each { |name| commit(name, "#{name}.txt" => "x\n") } }
    assert_equal [merge], missing
  end

  # ---- which commits stand for a version -------------------------------------

  def tag(name, ref = "HEAD", annotated: false)
    git("tag", *(annotated ? ["-a", "-m", name] : []), name, ref)
    push("refs/tags/#{name}")
  end

  def test_a_deleted_branch_is_read_from_its_newest_candidate_by_number
    tag("v#{OLD}-rc9", "release/#{OLD}")
    sha = fix
    tag("v#{OLD}-rc10", "release/#{OLD}", annotated: true)
    cut(NEW)
    git("push", "-q", "origin", "--delete", "release/#{OLD}")
    answer = result
    assert_equal [sha], answer.missing.map(&:sha)
    assert_equal "v#{OLD}-rc10", answer.version_ref
    assert answer.branch_deleted, "the caller can say that later commits cannot be seen"
  end

  def test_a_branch_ahead_of_its_newest_candidate_is_read_to_its_head
    tag("v#{OLD}-rc1", "release/#{OLD}")
    sha = fix
    cut(NEW)
    answer = result
    assert_equal [sha], answer.missing.map(&:sha)
    assert_equal "release/#{OLD}", answer.version_ref
    refute answer.branch_deleted
  end

  def test_a_version_with_no_branch_and_no_candidate_cannot_be_compared
    cut(NEW)
    git("push", "-q", "origin", "--delete", "release/#{OLD}")
    error = assert_raises(ReleaseCarriage::Unreadable) { result }
    assert_match(/no release\/1\.8\.0 branch and no release candidate tag/, error.message)
  end

  # A replacement that shipped is its final tag: a fix pushed to its branch afterwards is in no build.
  def test_a_shipped_replacement_is_read_from_its_final_tag_not_its_branch
    sha = fix
    cut(NEW)
    tag("v#{NEW}", "release/#{NEW}")
    on("release/#{NEW}") { git("cherry-pick", sha) }
    answer = result
    assert_equal [sha], answer.missing.map(&:sha)
    assert_equal "v#{NEW}", answer.by_ref
  end

  def test_a_replacement_with_no_branch_and_no_tag_cannot_be_compared
    fix
    assert_raises(ReleaseCarriage::Unreadable) { result }
  end

  # ---- it cannot tell --------------------------------------------------------

  def checkout_then
    FileUtils.rm_rf(@checkout)
    sh(@dir, "git", "clone", "-q", "origin.git", "checkout")
    yield
    ReleaseCarriage::Repo.new(dir: @checkout).compare(OLD, NEW)
  end

  def test_an_unreadable_origin_raises
    cut(NEW)
    error = assert_raises(ReleaseCarriage::Unreadable) { checkout_then { FileUtils.mv(File.join(@dir, "origin.git"), File.join(@dir, "gone")) } }
    assert_match(/ls-remote/, error.message)
  end

  # origin decides what the branch is. A checkout that is behind it must not answer from its own older copy.
  def test_a_branch_that_moved_after_the_checkout_raises
    cut(NEW)
    error = assert_raises(ReleaseCarriage::Unreadable) { checkout_then { fix } }
    assert_match(/release\/1\.8\.0 .*not in this checkout/, error.message)
  end

  def test_a_shallow_checkout_raises
    cut(NEW)
    FileUtils.rm_rf(@checkout)
    sh(@dir, "git", "clone", "-q", "--depth", "1", "--no-single-branch", "file://#{@dir}/origin.git", "checkout")
    error = assert_raises(ReleaseCarriage::Unreadable) { ReleaseCarriage::Repo.new(dir: @checkout).compare(OLD, NEW) }
    assert_match(/shallow/, error.message)
  end

  # Someone's own diff settings must not turn a carried fix into a missing one, or the other way round.
  def test_the_checkouts_diff_settings_do_not_change_the_answer
    sha = fix
    cut(NEW)
    on("release/#{NEW}") { git("cherry-pick", sha) }
    settings = { "diff.noprefix" => "true", "color.ui" => "always", "diff.context" => "0", "diff.external" => "false", "log.showSignature" => "true" }
    answer = checkout_then { settings.each { |key, value| sh(@checkout, "git", "config", key, value) } }
    assert_empty answer.missing

    lacking = on("release/#{OLD}") { commit("fix: nine (#12)", "app.txt" => text(5 => "five", 9 => "nine")) }
    answer = checkout_then { settings.each { |key, value| sh(@checkout, "git", "config", key, value) } }
    assert_equal [lacking], answer.missing.map(&:sha)
  end

  def test_output_that_is_no_patch_raises_rather_than_reading_as_an_empty_commit
    reader = ReleaseCarriage::PatchReader.new(NEW)
    reader.feed("\0#{'a' * 40}\0#{'b' * 40}\0fix\n")
    reader.feed("\n")
    assert_raises(ReleaseCarriage::Unreadable) { reader.feed("\e[1mdiff --git a/x b/x\e[m\n") }
  end
end
