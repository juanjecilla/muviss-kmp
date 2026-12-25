# Merging a release branch into main when git can only refuse it (#712).
#
# The Sunday step merges release/X.Y.Z into main with a merge commit. GitHub
# refuses a merge it cannot create cleanly, and the only paths that conflict
# between two release branches are generated files that each branch changed at
# the same spot. For those, the result is known: the union of both sides'
# version sections. ReleaseMerge builds that merge commit from git objects only,
# so the caller decides whether to move main with it (release_promote.rb pushes
# it as the release App). The nightly sync (#c) pushes only to its own
# sync/main-into-release-X branch, through push_sync.
#
# ALLOWED_CONFLICTS is the whole list. A conflict in any other path is not
# resolved here, and the caller holds with the path named.
#
# The Sunday rehearsal (release-promote.yml, #732) and the Sunday step use the same plumbing through the command
# line at the bottom of this file. The manual path (ship-release.yml) resolves the same CHANGELOG.md-only conflict
# with the same verified union (`union`, #717), once the head is approved and the newest RC is built from it. It
# pushes that union to main, never to the release branch (#882). Any other conflict is resolved by a person, by hand.
require "json"
require "open3"
require "tmpdir"

module ReleaseMerge
  ALLOWED_CONFLICTS = %w[CHANGELOG.md].freeze

  # The paths a sync merge (main INTO a release branch, #c) may resolve, and how. Nothing else is resolved: a code
  # conflict is a person's, and so is a conflict on a path this list does not name.
  SYNC_ADR = %r{\Adocs/adr/[^/]+\.md\z}.freeze
  SYNC_NOTES = %r{\A(?:fastlane/release-notes/v[^/]+/[^/]+|docs/changelog/[^/]+\.md)\z}.freeze
  # The nightly's own sync branch for a release line: the only branch name push_sync writes to.
  SYNC_BRANCH = %r{\Async/main-into-release-(\d+\.\d+\.\d+)\z}.freeze

  # git's empty tree, which every repository can read without storing it: the attribute source of merge_tree.
  EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904".freeze

  # A conflict this module will not guess at. The message names what it is.
  class Unresolvable < StandardError; end

  # A push that did not move main. Never retried with force.
  class MainMoved < StandardError; end
  class BranchMoved < StandardError; end

  # CHANGELOG.md: one `## X.Y.Z — date` section per version, under a header. The
  # union keeps every version once, newest first. The header comes from main,
  # unless the branch's is the one that points at docs/changelog/ (the frozen
  # note, #711), which is the newer text. A version whose text differs on the two
  # sides is refused: keeping one would drop the other.
  module ChangelogUnion
    PATH = "CHANGELOG.md".freeze
    HEADING = /\A## (\d+\.\d+\.\d+)\b/
    FROZEN_NOTE = "docs/changelog".freeze

    module_function

    def merge(main, branch)
      main_head, main_sections = split(main)
      branch_head, branch_sections = split(branch)

      by_version = {}
      main_sections.each { |version, text| by_version[version] = text }
      branch_sections.each do |version, text|
        if by_version.key?(version)
          raise Unresolvable, "#{version} has different text on each side of the merge" unless by_version[version] == text
        else
          by_version[version] = text
        end
      end

      ordered = by_version.sort_by { |version, _| Gem::Version.new(version) }.reverse
      # Every section ends in a newline, or the last one of a side without a trailing newline would swallow the
      # next heading (`old## 1.1.0`, #1331 review).
      header(main_head, branch_head) + ordered.map { |_, text| text.end_with?("\n") ? text : "#{text}\n" }.join
    end

    def header(main_head, branch_head)
      return main_head if main_head == branch_head
      return branch_head if branch_head.include?(FROZEN_NOTE) && !main_head.include?(FROZEN_NOTE)

      main_head
    end

    # [header text, [[version, section text], ...]] for one file.
    def split(text)
      head = +""
      sections = []
      text.each_line do |line|
        if line.start_with?("## ")
          match = HEADING.match(line)
          raise Unresolvable, "a section heading names no version: #{line.strip.inspect}" unless match

          version = match[1]
          raise Unresolvable, "#{version} appears twice on one side" if sections.any? { |v, _| v == version }

          sections << [version, +line]
        elsif sections.empty?
          head << line
        else
          sections.last[1] << line
        end
      end
      [head, sections]
    end
  end

  # Release metadata a version writes on its own branch (start-release.sh and release-rc.yml, #1332): one changelog
  # note and one set of Play notes per version. A release cut while an earlier version was still in beta never had
  # that earlier version's files, so main carries them and the branch does not. The drift check exempts them, and
  # only a path naming exactly another version: never the version being shipped, never a longer or prefixed name
  # (1.0.0 vs 1.0.01), never a nested path.
  module ReleaseMetadata
    # A canonical version only: no leading zeros, so 1.0.01 names no version and is never exempt.
    VERSION = '(?:0|[1-9]\\d*)\\.(?:0|[1-9]\\d*)\\.(?:0|[1-9]\\d*)'
    CHANGELOG_NOTE = %r{\Adocs/changelog/(#{VERSION})\.md\z}.freeze
    PLAY_NOTES = %r{\Afastlane/release-notes/v(#{VERSION})/[^/]+\z}.freeze

    module_function

    def other_version?(path, version)
      match = CHANGELOG_NOTE.match(path) || PLAY_NOTES.match(path)
      !match.nil? && match[1] != version
    end
  end

  # The one sentence a held merge says about drift (Sunday step, ship, rehearse). Names the paths, capped like rehearse.
  def self.drift_reason(paths, branch)
    shown = paths.first(25)
    "main has #{paths.size} change#{paths.size == 1 ? '' : 's'} that #{branch} was not built from (#1332): " \
      "#{shown.join(', ')}#{paths.size > shown.size ? ', ...' : ''}. Merge main into #{branch} by hand " \
      "(docs/RELEASING.md, \"A release branch conflicts with main\"), approve the new head, and the next run builds a new candidate"
  end

  # The union of main and head as a commit that may be pushed to main (#712, #854), built and read back the same way
  # for the Sunday step and the manual path (#717). Pushes nothing. Returns {status:, conflicts:, commit:, reason:}:
  # :ok with the verified commit; :clean when git merges it without a union (GitHub's refusal is then not explained);
  # :blocked when a conflict is not allow-listed (commit nil); :unverified with the reason the union does not verify.
  def self.verified_union(git, main:, head:, message:)
    built = git.merge_commit(main, head, message: message)
    conflicts = built[:conflicts]
    # Before :clean, which reads an empty conflict list: heads git refuses to merge conflict in no path either (#1735).
    return { status: :unverified, conflicts: conflicts, reason: built[:reason] } if built[:reason]
    return { status: :clean, conflicts: conflicts } if conflicts.empty?
    return { status: :blocked, conflicts: conflicts } unless built[:commit]

    reason = git.verify_union(built[:commit], main: main, head: head)
    return { status: :unverified, conflicts: conflicts, reason: reason } if reason

    { status: :ok, conflicts: conflicts, commit: built[:commit] }
  end

  # Git plumbing for one repository. `dir` is the repository; nil is the working
  # directory. Every method reads or writes objects only, except push_main and
  # main_sha, which talk to origin.
  class Repo
    RESOLVERS = { "CHANGELOG.md" => ->(main, branch) { ChangelogUnion.merge(main, branch) } }.freeze

    def initialize(dir: nil)
      @dir = dir
    end

    # The paths a merge of `branch` into `main` would conflict on; [] when clean.
    def conflicts(main, branch)
      merge_tree(main, branch)[:conflicts]
    end

    # {conflicts:, commit:}. The commit is a two-parent merge (main first) whose
    # tree is the clean merge, or, when every conflict is allow-listed, the same
    # tree with each conflicted file replaced by its resolution. It is nil when a
    # conflict is not allow-listed: nothing is guessed at for those. No ref moves.
    # Heads with no common ancestor give a nil commit and a reason: as in sync_merge, merge-tree would exit 128 (#1735).
    def merge_commit(main, branch, message:)
      unrelated = unrelated_reason(main, branch)
      return { conflicts: [], commit: nil, reason: unrelated } if unrelated

      merged = merge_tree(main, branch)
      conflicts = merged[:conflicts]
      return { conflicts: conflicts, commit: nil } unless (conflicts - ALLOWED_CONFLICTS).empty?

      tree = conflicts.empty? ? merged[:tree] : resolved_tree(merged[:tree], main, branch, conflicts)
      { conflicts: conflicts, commit: commit_tree(tree, [main, branch], message) }
    end

    # nil when `commit` is exactly the union of `head` (the checked release head) into `main`; otherwise the
    # reason, naming the path or fact that differs (#854). Read back from the commit object, never trusted from
    # the merge that built it: the parents must be [main, head] in that order, the merge base must be unique,
    # every path other than CHANGELOG.md must equal the three-way clean result (a path only main changed takes
    # main's version, one only the head changed keeps the head's, one both changed differently is refused), and
    # CHANGELOG.md must be the union of both sides, recomputed here. A hand edit, a wrong resolution or a
    # resolver bug fails one of these. Reads objects only.
    def verify_union(commit, main:, head:)
      parents = git("rev-list", "--parents", "-n", "1", commit).split[1..]
      return "the merge commit's parents are not #{main} then #{head}" unless parents == [main, head]

      bases = merge_bases(main, head)
      return "main and #{head} have #{bases.size} merge bases, not one" unless bases.size == 1

      base, main_tree, head_tree, tree = [bases.first, main, head, commit].map { |rev| tree_entries(rev) }
      (base.keys | main_tree.keys | head_tree.keys | tree.keys).sort.each do |path|
        next if path == ChangelogUnion::PATH

        expected = clean_merge_entry(base[path], head_tree[path], main_tree[path])
        return "#{path} changed on both sides of the merge, so it is not main's side alone" if expected == :conflict
        return "#{path} is not what a clean merge of main and #{head} gives" unless tree[path] == expected
      end

      changelog = tree[ChangelogUnion::PATH]
      # The writer keeps the mode of the entry it resolves from (resolution_mode), so both regular-file modes are the union.
      return "#{ChangelogUnion::PATH} is missing or not a regular file" unless changelog&.match?(/\A100(644|755) /)

      expected_text = ChangelogUnion.merge(show(main, ChangelogUnion::PATH), show(head, ChangelogUnion::PATH))
      return "#{ChangelogUnion::PATH} is not the union of both sides" unless show(commit, ChangelogUnion::PATH) == expected_text

      nil
    rescue Unresolvable => e
      "the changelog union cannot be recomputed: #{e.message}"
    end

    # The commit a ref names, or nil when there is no such ref.
    def rev_parse(ref)
      out, _err, status = run("git", "rev-parse", "--verify", "--quiet", "#{ref}^{commit}")
      status.success? ? out.strip : nil
    end

    # origin's refs/heads/<branch>, fetched now; its sha.
    def fetch_branch(branch)
      git("fetch", "--quiet", "origin", "+refs/heads/#{branch}:refs/remotes/origin/#{branch}")
      git("rev-parse", "origin/#{branch}")
    end

    # The tree of a commit.
    def tree_of(commit)
      git("rev-parse", "#{commit}^{tree}")
    end

    # A commit's parents, in order. [] for an unknown commit.
    def parents_of(commit)
      out, _err, status = run("git", "rev-list", "--parents", "-n", "1", commit)
      status.success? ? out.split[1..] : []
    end

    # Every common ancestor of two commits that is not an ancestor of another (git merge-base --all).
    def merge_bases(a, b)
      out, _err, status = run("git", "merge-base", "--all", a, b)
      status.success? ? out.lines.map(&:strip).reject(&:empty?) : []
    end

    # Why two heads cannot be merged at all, or nil when they share an ancestor. More than one merge base is not refused
    # here: the callers that need a unique one say so themselves.
    def unrelated_reason(main, branch)
      merge_bases(main, branch).empty? ? "main and the branch have no merge base, so they cannot be merged" : nil
    end

    # path => "MODE SHA" for every blob of a commit's tree (-r, no trees, no renames). Absent paths are absent keys.
    def tree_entries(rev)
      out, _err, status = run("git", "ls-tree", "-r", "-z", "--full-tree", rev)
      raise "git ls-tree exited #{status.exitstatus}" unless status.success?

      out.split("\0").each_with_object({}) do |record, entries|
        meta, path = record.split("\t", 2)
        mode, _type, sha = meta.to_s.split(" ")
        raise "unreadable tree entry in #{rev}" if path.nil? || sha.nil?

        entries[path] = "#{mode} #{sha}"
      end
    end

    # The paths where the merge of main into main's branch would differ from `built_from`, the commit the release
    # candidate was built from (#1332): what a merge into main would ship that the RC binary does not contain.
    # CHANGELOG.md and other versions' release metadata are not binary content, so they are exempt. [] when none.
    # Reads objects only.
    def drift(main, built_from, version)
      merged = merge_tree(main, built_from)
      changed_paths(built_from, merged[:tree]).reject do |path|
        path == ChangelogUnion::PATH || ReleaseMetadata.other_version?(path, version)
      end
    end

    # The paths that differ between two commits (no renames), byte for byte: NUL-delimited and never stripped, so a
    # "CHANGELOG.md " is not read as CHANGELOG.md and exempted (#1369 review). Bypasses `git`, which strips.
    def changed_paths(from, to)
      out, _err, status = run("git", "diff", "--no-renames", "--name-only", "-z", from, to)
      raise "git diff exited #{status.exitstatus}" unless status.success?

      out.split("\0").reject(&:empty?)
    end

    # Pushes a sha to a ref that is not main, with no force. Only the rehearsal
    # uses it, on a throwaway ref it deletes again.
    def push_ref(sha, ref)
      git("push", "--quiet", "origin", "#{sha}:#{ref}")
    end

    # Pushes a sync merge to its own sync/main-into-release-X branch. With `expected`, the push is leased to that old
    # head (--force-with-lease), so a branch someone else moved is refused. Nothing else is ever written here.
    # The lease is always explicit: an empty `expected` means the branch must still be absent. A plain push, sent when
    # the branch looked absent, would move a tip another writer created in between (review on #1577).
    def push_sync(sha, branch, expected: nil)
      raise ArgumentError, "#{branch} is not a sync branch" unless SYNC_BRANCH.match?(branch)

      git("push", "--quiet", "--force-with-lease=refs/heads/#{branch}:#{expected}", "origin", "#{sha}:refs/heads/#{branch}")
    end

    # Fetches commits by sha (and main by name) from origin, so a shallow checkout can read both parents of a sync merge.
    def fetch_objects(*refs)
      git("fetch", "--quiet", "origin", *refs)
    end

    # Whether `ancestor` is an ancestor of (or equal to) `descendant`.
    def ancestor?(ancestor, descendant)
      _out, _err, status = run("git", "merge-base", "--is-ancestor", ancestor, descendant)
      status.success?
    end

    # origin's sync branch, fetched now, or nil when origin has none.
    def fetched_branch_sha(branch)
      return nil if git("ls-remote", "origin", "refs/heads/#{branch}").empty?

      fetch_branch(branch)
    end

    # Deletes a ref on origin. A ref that is already gone is not an error; one
    # still on origin after a failed delete is, and the message says so.
    def delete_ref(ref)
      git("push", "--quiet", "origin", ":#{ref}")
    rescue RuntimeError
      raise "#{ref} may remain on origin; delete it by hand" unless git("ls-remote", "origin", ref).empty?
    end

    # origin's main, fetched now. The merge is judged against this sha.
    def main_sha
      git("fetch", "--quiet", "origin", "main")
      git("rev-parse", "origin/main")
    end

    # A plain push: git refuses it unless `sha` descends from main, so a main
    # that moved is refused, never overwritten. `expected` is checked first, for
    # a reason that names the move. With `branch:` and `head:`, origin's branch
    # must still be at head, read in the same ls-remote just before the push: a
    # union of an approved head is not pushed once the branch has moved past it
    # (#1331 review). Not atomic with the push; the narrower window is recorded
    # in the issue that tracks an atomic guard.
    def push_main(sha, expected:, branch: nil, head: nil)
      refs = ["refs/heads/main"]
      refs << "refs/heads/#{branch}" if branch
      remote = git("ls-remote", "origin", *refs).lines.to_h { |line| line.split.reverse }
      raise MainMoved, "main is at #{remote['refs/heads/main']}, not #{expected}" unless remote["refs/heads/main"] == expected
      if branch && remote["refs/heads/#{branch}"] != head
        raise BranchMoved, "#{branch} is at #{remote["refs/heads/#{branch}"] || 'nothing'}, not #{head}"
      end

      git("push", "--quiet", "origin", "#{sha}:refs/heads/main")
    end

    # The sync merge (#c): main merged INTO a release branch, a merge commit whose first parent is the release head.
    # A conflict is resolved only by a fixed rule, and only on these paths:
    #   docs/adr/*.md          both sides' lines (merge-file --union) over the unique merge base
    #   release notes, changelog files   the release branch's own version (a note belongs to its line); a file the
    #                          release deleted stays deleted
    #   CHANGELOG.md           ChangelogUnion over the release's and main's text
    # Anything else conflicts, and the commit is nil with the reason. Reads objects only; no ref moves. The approver
    # calls verify_sync, which builds the same merge from the same two heads and compares trees, never the commit.
    def sync_merge(release, main, message:)
      # No common ancestor is a reason, not an exception: merge-tree refuses unrelated histories with exit 128, so it
      # runs only once there is a base (review on #1576).
      bases = merge_bases(release, main)
      return { conflicts: [], commit: nil, reason: "release and main have #{bases.size} merge bases, not one" } if bases.empty?

      merged = merge_tree(release, main)
      conflicts = merged[:conflicts]
      return { conflicts: conflicts, commit: nil, reason: "release and main have #{bases.size} merge bases, not one" } unless bases.size == 1

      unresolved = conflicts.reject { |path| sync_rule(path) }
      unless unresolved.empty?
        return { conflicts: conflicts, commit: nil,
                 reason: "#{unresolved.join(', ')} conflict, and only docs/adr, release notes, docs/changelog and CHANGELOG.md resolve here" }
      end

      begin
        tree = conflicts.empty? ? merged[:tree] : sync_resolved_tree(merged[:tree], release, main, bases.first, conflicts)
      rescue Unresolvable => e
        # A refused resolution is a reason, as the other refusals above are: verify_sync reads it the same way (review on #1576).
        return { conflicts: conflicts, commit: nil, reason: e.message }
      end
      { conflicts: conflicts, commit: commit_tree(tree, [release, main], message), reason: nil }
    end

    # nil when `commit` is exactly the sync merge of these two heads; otherwise the reason. The approver's check.
    # It recomputes the merge and compares the parents and the tree, so a commit made any other way, or a stale one,
    # is refused: nothing is trusted from the commit itself.
    def verify_sync(commit, release:, main:)
      return "the merge's parents are not #{release} then #{main}" unless parents_of(commit) == [release, main]

      built = sync_merge(release, main, message: "verify")
      return built[:reason] unless built[:commit]
      return "the merge's tree is not the sync merge of these heads" unless tree_of(commit) == tree_of(built[:commit])

      nil
    end

    private

    # `git merge-tree --write-tree` exits 0 when clean and 1 on conflicts. With -z the first record is the tree, then one
    # conflicted path per NUL-terminated record, and a path is never C-quoted (review on #1576: a quote in a name made
    # sync_rule refuse an allowed ADR path).
    # The .gitattributes files are not read (--attr-source): a `merge=` attribute there would let git settle a conflict
    # before the path rules see it, and `merge=union` needs no driver configured (#1726). It also makes the merge the
    # same in every checkout, which the approver's recomputation relies on. A repository's own .git/info/attributes and
    # a user's global attributes file still apply; a workflow checkout has neither.
    def merge_tree(main, branch)
      out, _err, status = run("git", "--attr-source=#{EMPTY_TREE}", "merge-tree", "-z", "--write-tree", "--name-only", "--no-messages", main, branch)
      raise "git merge-tree exited #{status.exitstatus}" unless [0, 1].include?(status.exitstatus)

      records = out.split("\0", -1)
      tree = records.shift
      { tree: tree, conflicts: records.take_while { |record| !record.empty? } }
    end

    # The file mode of PATH at REV, read NUL-separated so a quoted name is the name it is; nil when REV lacks the path.
    def mode_of(rev, path)
      out, _err, status = run("git", "ls-tree", "-z", rev, "--", path)
      return nil unless status.success?

      out.split("\0").each do |record|
        meta, name = record.split("\t", 2)
        return meta.split(" ").first if name == path
      end
      nil
    end

    # The mode a resolved path is written with: the mode the resolution takes from (the release's entry, else main's), so
    # a 100755 note stays executable. A mode other than a regular file's is refused, not converted (review on #1576).
    def resolution_mode(release, main, path)
      mode = mode_of(release, path) || mode_of(main, path) || "100644"
      raise Unresolvable, "#{path} is mode #{mode}, which the resolution does not write" unless %w[100644 100755].include?(mode)

      mode
    end

    # The merge tree with each conflicted path replaced by its resolution. The
    # index is a temporary file, so the repository's own index is not touched.
    def resolved_tree(tree, main, branch, conflicts)
      Dir.mktmpdir do |dir|
        env = { "GIT_INDEX_FILE" => File.join(dir, "index") }
        git("read-tree", tree, env: env)
        conflicts.each do |path|
          resolver = RESOLVERS.fetch(path) { raise Unresolvable, "no resolution for #{path}" }
          text = resolver.call(show(main, path), show(branch, path))
          blob = git("hash-object", "-w", "--stdin", stdin: text)
          git("update-index", "--add", "--cacheinfo", "#{resolution_mode(branch, main, path)},#{blob},#{path}", env: env)
        end
        git("write-tree", env: env)
      end
    end

    # The rule for a conflicted path in a sync merge, or nil when it has none.
    def sync_rule(path)
      return :changelog if path == ChangelogUnion::PATH
      return :notes if SYNC_NOTES.match?(path)
      return :adr if SYNC_ADR.match?(path)

      nil
    end

    # The sync merge's tree with each conflicted path settled by its rule (see sync_merge). A path the release
    # deleted stays deleted (:absent). The index is a temporary file.
    def sync_resolved_tree(tree, release, main, base, conflicts)
      Dir.mktmpdir do |dir|
        env = { "GIT_INDEX_FILE" => File.join(dir, "index") }
        git("read-tree", tree, env: env)
        conflicts.each do |path|
          resolution = sync_resolution(path, release, main, base)
          if resolution == :absent
            git("update-index", "--force-remove", "--", path, env: env)
          else
            blob = git("hash-object", "-w", "--stdin", stdin: resolution)
            git("update-index", "--add", "--cacheinfo", "#{resolution_mode(release, main, path)},#{blob},#{path}", env: env)
          end
        end
        git("write-tree", env: env)
      end
    end

    # The text a conflicted path takes in a sync merge, or :absent. Raises Unresolvable for a path no rule names.
    def sync_resolution(path, release, main, base)
      case sync_rule(path)
      # Main first: the header is main's unless the frozen-history rule names the release's (ChangelogUnion.header).
      when :changelog then ChangelogUnion.merge(show(main, path), show(release, path))
      when :notes then entry_exists?(release, path) ? show(release, path) : :absent
      when :adr then union_text(show(release, path), show(base, path), show(main, path))
      else raise Unresolvable, "no sync resolution for #{path}"
      end
    end

    def entry_exists?(rev, path)
      out, _err, status = run("git", "cat-file", "-e", "#{rev}:#{path}")
      status.success? && !out.nil?
    end

    # merge-file --union over three texts: both sides' lines, base-less additions kept. A failure is refused.
    def union_text(ours, base, theirs)
      Dir.mktmpdir do |dir|
        paths = { ours: File.join(dir, "ours"), base: File.join(dir, "base"), theirs: File.join(dir, "theirs") }
        File.write(paths[:ours], ours)
        File.write(paths[:base], base)
        File.write(paths[:theirs], theirs)
        out, _err, status = run("git", "merge-file", "-p", "--union", paths[:ours], paths[:base], paths[:theirs])
        raise Unresolvable, "the ADR union did not resolve" unless status.success?

        out
      end
    end

    def commit_tree(tree, parents, message)
      args = ["commit-tree", tree]
      parents.each { |parent| args += ["-p", parent] }
      git(*args, stdin: message)
    end

    # The three-way clean result for one path: base, head, main are entries ("MODE SHA" or nil). Both sides
    # equal -> that value; only one side moved -> the side that moved; both moved differently -> :conflict.
    def clean_merge_entry(base, head, main)
      return head if head == main
      return main if head == base
      return head if main == base

      :conflict
    end

    # A file at a revision, or "" when that side does not have the file. Anything else raises: a revision that does not
    # resolve, or a git call that fails, is not an empty side (a silent "" would make a merge look clean).
    def show(rev, path)
      _out, _err, resolved = run("git", "cat-file", "-e", "#{rev}^{commit}")
      raise "git cannot resolve #{rev}" unless resolved.success?

      _out, _err, present = run("git", "cat-file", "-e", "#{rev}:#{path}")
      return "" unless present.success?

      out, _err, status = run("git", "show", "#{rev}:#{path}")
      raise "git show exited #{status.exitstatus}" unless status.success?

      out
    end

    def git(*args, env: {}, stdin: nil)
      out, _err, status = run("git", *args, env: env, stdin: stdin)
      # Only the exit code is kept: git's stderr can carry remote URLs.
      raise "git #{args.first} exited #{status.exitstatus}" unless status.success?

      out.strip
    end

    # git hands back the changelog's bytes as they are, and it is UTF-8 (the
    # section headings carry an em dash). Under a C locale Open3 would tag them
    # US-ASCII, and matching a heading would raise on the first dash.
    # Never a shell: the program is the first element of an argv array, and it is
    # passed as its own argv0 (`[program, program]`), so every argument is one
    # literal word. Nothing in `cmd` is ever parsed as shell syntax.
    def run(*cmd, env: {}, stdin: nil)
      out, err, status = Open3.capture3(env, [cmd.first, cmd.first], *cmd.drop(1), chdir: @dir || Dir.pwd, stdin_data: stdin.to_s)
      [out.force_encoding(Encoding::UTF_8), err, status]
    end
  end

  # The checks a merge needs green on its head (#793). The contexts are read from the rules of main and
  # develop when the merge is judged, so no second list exists to drift from them. A context is green when
  # its newest non-cancelled run is completed and passed, and no status on the head says otherwise; one with
  # no such run (not reported, still running, only cancelled) is not green. A run that failed and a status
  # that passed do not add up to green: any source that says no keeps it unmet. A context the rules pin to
  # an integration is met only by that integration's check run.
  module RequiredChecks
    GREEN = %w[success skipped neutral].freeze
    SHA = /\A[0-9a-f]{40}\z/
    SLUG = %r{\A[\w.-]+/[\w.-]+\z}

    # The rules or the check list could not be read, so nothing can be judged. Holds the merge.
    class Unreadable < StandardError; end

    # The real reader: `gh api ARGS`, the token from the environment. Returns [stdout, exit status].
    RUNNER = lambda do |*args|
      out, _err, status = Open3.capture3("gh", "api", *args)
      [out, status.exitstatus]
    end

    module_function

    # main is what a release lands on and develop what a back-merge lands on. Both lists are judged for
    # every merge, so a merge is never judged by fewer contexts than main's alone (fail closed).
    BRANCHES = %w[main develop].freeze

    # The required contexts of `slug` that are not green on `sha`, as names. Empty when every one is.
    def unmet(sha:, slug:, gh: RUNNER)
      raise Unreadable, "not a commit sha: #{sha.inspect}" unless SHA.match?(sha.to_s)
      raise Unreadable, "not a repository: #{slug.inspect}" unless SLUG.match?(slug.to_s)

      required = BRANCHES.flat_map { |branch| required_contexts(slug, branch, gh) }.uniq
      raise Unreadable, "no required status checks on #{BRANCHES.join(' or ')}, so the merge cannot be judged" if required.empty?

      runs = read(gh, "repos/#{slug}/commits/#{sha}/check-runs?filter=all&per_page=100",
                  "--paginate", "--jq", ".check_runs[]|{id,name,status,conclusion,app_id:.app.id}")
      statuses = read(gh, "repos/#{slug}/commits/#{sha}/statuses?per_page=100",
                      "--paginate", "--jq", ".[]|{context,state}")
      missing(required, runs, statuses).map { |req| req["context"] }
    end

    # True when an approving review of the pull request was given on `sha`. reviewDecision is per PR, so an
    # approval of an older commit still reads APPROVED after a push: only an approval of this head counts.
    def approved_on?(sha:, slug:, pr:, gh: RUNNER)
      raise Unreadable, "not a commit sha: #{sha.inspect}" unless SHA.match?(sha.to_s)
      raise Unreadable, "not a repository: #{slug.inspect}" unless SLUG.match?(slug.to_s)
      raise Unreadable, "not a pull request number: #{pr.inspect}" unless pr.to_s.match?(/\A\d+\z/)

      approvals = read(gh, "repos/#{slug}/pulls/#{pr}/reviews", "--paginate", "--jq",
                       '.[]|select(.state=="APPROVED")|{commit_id,login:.user.login}')
      approvals.any? { |approval| approval["commit_id"] == sha && approver?(slug, approval["login"], gh) }
    end

    # The permission levels that may approve for the repository. An approval from anyone else (read or triage
    # access, a login GitHub would not issue, or an answer that cannot be read) does not count, so the head is held.
    APPROVING_PERMISSIONS = %w[admin maintain write].freeze
    LOGIN = /\A[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})\z/

    # True when `login` has write access to the repository (GitHub's collaborator permission).
    def approver?(slug, login, gh)
      return false unless login.is_a?(String) && LOGIN.match?(login)

      out, code = gh.call("repos/#{slug}/collaborators/#{login}/permission", "--jq", ".permission")
      code.zero? && APPROVING_PERMISSIONS.include?(out.to_s.strip)
    end

    # The contexts a branch's rules require, each with the integration it is pinned to (nil: any app).
    def required_contexts(slug, branch, gh)
      read(gh, "repos/#{slug}/rules/branches/#{branch}", "--paginate", "--jq",
           '.[]|select(.type=="required_status_checks")|.parameters.required_status_checks[]?|{context,integration_id}')
    end

    # Each line of the reply, parsed when it is an object. A non-zero exit keeps gh's stderr out of the message.
    def read(gh, *args)
      out, code = gh.call(*args)
      raise Unreadable, "gh api exited #{code} reading #{args.first.to_s.sub(/\?.*/, '')}" unless code.zero?

      out.lines.map(&:strip).reject(&:empty?).map { |line| line.start_with?("{") ? JSON.parse(line) : line }
    rescue JSON::ParserError
      raise Unreadable, "an unreadable reply from gh api for #{args.first.to_s.sub(/\?.*/, '')}"
    end

    # The requirements (hashes with "context" and "integration_id") that are not met. A pinned one is met
    # only by a check run of its integration: a commit status has no App identity, and a same-name run from
    # another App does not count. An unpinned one is met by a run or a status of that name.
    def missing(required, runs, statuses)
      required.reject do |req|
        name = req.fetch("context")
        pin = req["integration_id"]
        own = runs.select { |r| r["name"] == name && (pin.nil? || r["app_id"] == pin) }
        verdicts = []
        # The newest run that was not cancelled decides. One still queued or running has no conclusion yet,
        # so it is not green, and an older pass cannot stand in for it.
        latest = own.reject { |r| r["conclusion"] == "cancelled" }
                    .max_by { |r| r["id"].to_i }
        verdicts << (latest["status"] == "completed" && GREEN.include?(latest["conclusion"])) if latest
        unless pin
          status = statuses.find { |s| s["context"] == name }
          verdicts << (status["state"] == "success") if status
        end
        verdicts.any? && verdicts.all?
      end
    end
  end

  # The release candidate production gets (release-rc.yml tags every push to release/* as vX.Y.Z-rcN and builds it;
  # release.yml promotes the NEWEST rc tag, never the merged head). A merge is only safe when that newest candidate
  # is built from the head that was approved (#793): otherwise production gets a build that lacks what was merged.
  module ReleaseCandidate
    VERSION = /\A\d+\.\d+\.\d+\z/

    module_function

    # The commit the newest vVERSION-rcN tag names, or nil when no candidate was ever tagged. Annotated tags are
    # peeled to their commit. Raises RequiredChecks::Unreadable when GitHub cannot say.
    def newest_commit(slug, version, gh: RequiredChecks::RUNNER)
      raise RequiredChecks::Unreadable, "not a repository: #{slug.inspect}" unless RequiredChecks::SLUG.match?(slug.to_s)
      raise RequiredChecks::Unreadable, "not a release version: #{version.inspect}" unless VERSION.match?(version.to_s)

      refs = RequiredChecks.read(gh, "repos/#{slug}/git/matching-refs/tags/v#{version}-rc", "--paginate", "--jq",
                                 ".[]|{ref,sha:.object.sha,type:.object.type}")
      pattern = %r{\Arefs/tags/v#{Regexp.escape(version)}-rc(\d+)\z}
      newest = refs.select { |r| r.is_a?(Hash) && pattern.match?(r["ref"].to_s) }
                   .max_by { |r| pattern.match(r["ref"])[1].to_i }
      return nil unless newest

      sha = newest["sha"]
      raise RequiredChecks::Unreadable, "not a commit sha: #{sha.inspect}" unless RequiredChecks::SHA.match?(sha.to_s)
      return sha if newest["type"] == "commit"

      commit = RequiredChecks.read(gh, "repos/#{slug}/git/tags/#{sha}", "--jq", ".object.sha").first
      raise RequiredChecks::Unreadable, "an unreadable tag object for #{version}" unless RequiredChecks::SHA.match?(commit.to_s)

      commit
    end

    # True when the newest candidate of `version` is built from `sha`. An older candidate at `sha` is not enough.
    def at?(slug, version, sha, gh: RequiredChecks::RUNNER)
      newest_commit(slug, version, gh: gh) == sha
    end
  end

  # The command line the workflows call. Run it from the checkout, with origin
  # reachable. Only `rehearse --push` writes to origin (besides push_main, the Sunday union), as whoever the
  # checkout's git credentials are (the release App, in the workflows).
  #
  #   release_merge.rb approved PR SHA            exit 0 when an approving review of PR is on SHA; 2 when none is (a
  #                                               review of an older commit does not approve the head); 1 when unreadable
  #   release_merge.rb unmet SHA                  exit 0 when every context main's rules require is green on SHA;
  #                                               exit 2 naming the ones that are not; 1 when they cannot be read
  #   release_merge.rb rc VERSION SHA             exit 0 when the newest vVERSION-rcN tag is built from SHA; 2 when it
  #                                               is another commit (named) or there is none; 1 when unreadable
  #   release_merge.rb drift BRANCH SHA           exit 0 when main carries nothing the candidate SHA was not built from
  #                                               (CHANGELOG.md and other versions' release metadata excepted, #1332);
  #                                               2 naming the paths; 1 when unreadable
  #   release_merge.rb union BRANCH HEAD [--check]  build the union of main and HEAD (only CHANGELOG.md may conflict),
  #                                               read it back (verify_union) and push it to main as the caller's
  #                                               credentials, expecting main where it was read; --check verifies and
  #                                               pushes nothing. Prints the commit. 0 when pushed (or verified); 2 when
  #                                               held, naming why (a moved branch, another path, a moved main); 3 when
  #                                               git merges main and HEAD cleanly (GitHub's DIRTY is stale: poll again); 1 when unreadable
  #   release_merge.rb rehearse VERSION [--push]  judge and print the Sunday merge of release/VERSION
  #                                               without moving main; --push also puts the merge
  #                                               commit on rehearsal/VERSION as the App, then deletes it
  module Cli
    HELD = 2
    # `union` only: git merges the two cleanly, so there is no union to push and GitHub's DIRTY is not explained yet.
    CLEAN = 3
    USAGE = "usage: release_merge.rb approved PR SHA | unmet SHA | rc VERSION SHA | drift BRANCH SHA | union BRANCH SHA [--check] | rehearse VERSION [--push]".freeze
    BRANCH_NAME = %r{\A(?:release|hotfix)/(\d+\.\d+\.\d+)\z}
    VERSION_NAME = /\A\d+\.\d+\.\d+\z/

    module_function

    def run(argv, repo:, out:, err:, slug: ENV["GITHUB_REPOSITORY"], gh: RequiredChecks::RUNNER)
      command, *args = argv
      case command
      when "unmet"
        sha = args.fetch(0) { return usage(err) }
        return unmet(sha, slug, gh, out, err)
      when "approved"
        pr = args.fetch(0) { return usage(err) }
        sha = args.fetch(1) { return usage(err) }
        return approved(pr, sha, slug, gh, err)
      when "rc"
        version = args.fetch(0) { return usage(err) }
        sha = args.fetch(1) { return usage(err) }
        return usage(err) unless ReleaseCandidate::VERSION.match?(version) && RequiredChecks::SHA.match?(sha)
        candidate(version, sha, slug, gh, out, err)
      when "drift"
        branch = args.fetch(0) { return usage(err) }
        sha = args.fetch(1) { return usage(err) }
        return usage(err) unless BRANCH_NAME.match?(branch) && RequiredChecks::SHA.match?(sha)
        drifted(branch, sha, repo, out, err)
      when "union"
        branch = args.fetch(0) { return usage(err) }
        sha = args.fetch(1) { return usage(err) }
        check = args.fetch(2, nil)
        return usage(err) unless %w[--check].include?(check) || check.nil?
        return usage(err) unless BRANCH_NAME.match?(branch) && RequiredChecks::SHA.match?(sha)
        union(branch, sha, check == "--check", repo, out, err)
      when "rehearse"
        version = args.fetch(0) { return usage(err) }
        return usage(err) unless VERSION_NAME.match?(version)
        rehearse(repo, version, args.include?("--push"), out, err)
      else usage(err)
      end
    rescue Unresolvable, MainMoved, RequiredChecks::Unreadable, RuntimeError => e
      err.puts "release_merge: #{e.message}"
      1
    end

    def usage(err)
      err.puts USAGE
      64
    end

    # 0 when an approving review of pull request PR is on sha; HELD (2) when none is.
    def approved(pr, sha, slug, gh, err)
      return 0 if RequiredChecks.approved_on?(sha: sha, slug: slug, pr: pr, gh: gh)

      err.puts "held: no approving review of ##{pr} is on #{sha}"
      HELD
    end

    # 0 when every required context of main is green on sha; HELD (2) naming the ones that are not,
    # one per line on stdout and in the message on stderr.
    def unmet(sha, slug, gh, out, err)
      names = RequiredChecks.unmet(sha: sha, slug: slug, gh: gh)
      return 0 if names.empty?

      names.each { |name| out.puts name }
      err.puts "held: required checks not green on #{sha}: #{names.join(', ')}"
      HELD
    end

    # 0 when the newest candidate of VERSION is built from sha; HELD (2) naming the commit it is built from otherwise.
    def candidate(version, sha, slug, gh, out, err)
      newest = ReleaseCandidate.newest_commit(slug, version, gh: gh)
      return 0 if newest == sha

      err.puts "held: the newest release candidate of #{version} is #{newest || 'none'}, not #{sha}; production would get that build"
      HELD
    end

    # 0 when main carries nothing `sha` was not built from; HELD (2) naming the paths otherwise (#1332).
    # The branch is fetched first: ship's checkout has the head it started on, and a push while it waits gives it a
    # newer `sha` that only origin has (#1369 review). `sha` itself is still what is judged, not the fetched tip.
    def drifted(branch, sha, repo, out, err)
      version = BRANCH_NAME.match(branch)[1]
      repo.fetch_branch(branch)
      paths = repo.drift(repo.main_sha, sha, version)
      return 0 if paths.empty?

      paths.each { |path| out.puts path }
      err.puts "held: #{ReleaseMerge.drift_reason(paths, branch)}"
      HELD
    end

    # The manual path's union (#717, #854, #882). The head is the one the approval and the RC were read on: a branch
    # that moved since is held, not merged. Only CHANGELOG.md may conflict; main is re-read and pinned by push_main.
    def union(branch, head, check, repo, out, err)
      main = repo.main_sha
      fetched = repo.fetch_branch(branch)
      return held(err, "#{branch} is at #{fetched}, not #{head} (approved and built), so nothing was pushed") unless fetched == head
      unrelated = repo.unrelated_reason(main, head)
      return held(err, "#{branch}: #{unrelated}; nothing was pushed") if unrelated

      # main carries a change the candidate was not built from (#1332): a union would ship it in a binary without it.
      # Judged here, before anything is pushed, so the manual path holds it too (the Sunday step judges it in gather).
      drift = repo.drift(main, head, BRANCH_NAME.match(branch)[1])
      return held(err, ReleaseMerge.drift_reason(drift, branch)) unless drift.empty?

      built = ReleaseMerge.verified_union(repo, main: main, head: head, message: union_message(branch))
      case built[:status]
      when :clean
        err.puts "clean: git merges main and #{branch} cleanly, so there is no union to push; nothing was pushed. Poll again"
        return CLEAN
      when :blocked
        return held(err, "#{branch} conflicts with main in #{built[:conflicts].join(', ')}, and only #{ALLOWED_CONFLICTS.join(', ')} can be resolved here")
      when :unverified
        return held(err, "the union of #{branch} is not main's side plus CHANGELOG.md (#854): #{built[:reason]}; nothing was pushed")
      end

      out.puts built[:commit]
      return 0 if check

      begin
        repo.push_main(built[:commit], expected: main, branch: branch, head: head)
      rescue MainMoved
        return held(err, "main moved while #{branch} was being merged; nothing was pushed. Run ship again")
      rescue BranchMoved => e
        return held(err, "#{e.message} (approved and built) at the push, so nothing was pushed. Approve the new head, then run ship again")
      end
      0
    end

    def union_message(branch)
      "Merge #{branch} into main\n\nCHANGELOG.md is the union of both sides' version sections (#712)."
    end

    def held(err, reason)
      err.puts "held: #{reason}"
      HELD
    end

    def rehearse(repo, version, push, out, err)
      branch = "release/#{version}"
      main = repo.main_sha
      head = repo.fetch_branch(branch)
      built = repo.merge_commit(main, head, message: "Rehearsal: merge #{branch} into main")
      out.puts "main #{main}"
      out.puts "#{branch} #{head}"
      if built[:reason]
        out.puts "verdict: held, #{built[:reason]}"
        return HELD
      end
      blocked = built[:conflicts] - ALLOWED_CONFLICTS
      unless blocked.empty?
        out.puts "verdict: held, #{blocked.join(', ')} conflict and only #{ALLOWED_CONFLICTS.join(', ')} can be resolved"
        return HELD
      end
      commit = built[:commit]
      unless built[:conflicts].empty?
        reason = repo.verify_union(commit, main: main, head: head)
        if reason
          out.puts "verdict: held, the union is not main's side plus CHANGELOG.md: #{reason}"
          return HELD
        end
      end
      drift = repo.drift(main, head, version)
      unless drift.empty?
        out.puts "verdict: held, #{ReleaseMerge.drift_reason(drift, branch)}"
        return HELD
      end
      out.puts(built[:conflicts].empty? ? "verdict: clean, git merges it; no union needed" : "verdict: union of both sides for #{built[:conflicts].join(', ')}, verified as main's side plus CHANGELOG.md")
      out.puts "merge commit #{commit}"
      out.puts "tree #{repo.tree_of(commit)}"
      changed = repo.changed_paths(main, commit)
      # A release branch that is months old changes most of the tree, so the list is capped.
      shown = changed.first(25)
      out.puts "changes on main (#{changed.size}): #{shown.join(', ')}#{changed.size > shown.size ? ', ...' : ''}"
      push ? rehearsal_push(repo, version, commit, out, err) : out.puts("not pushed (rehearse --push pushes it to rehearsal/#{version} and deletes it)")
      0
    end

    # The throwaway ref is deleted whether or not the push worked, and a delete
    # that fails is reported (the ref may remain). A failed push is the error
    # reported, so a cleanup failure after it is only printed.
    def rehearsal_push(repo, version, commit, out, err)
      ref = "refs/heads/rehearsal/#{version}"
      repo.delete_ref(ref)
      begin
        repo.push_ref(commit, ref)
      rescue RuntimeError => e
        begin
          repo.delete_ref(ref)
        rescue RuntimeError => cleanup
          err.puts "release_merge: #{cleanup.message}"
        end
        raise e
      end
      out.puts "pushed to #{ref} as the caller's credentials; deleting it"
      repo.delete_ref(ref)
    end
  end
end

if $PROGRAM_NAME == __FILE__
  exit ReleaseMerge::Cli.run(ARGV, repo: ReleaseMerge::Repo.new, out: $stdout, err: $stderr)
end
