# Whether a newer release carries every commit of a version that is about to be retired into it (#1879).
#
# Two things count as carried (owner decision, 2027-01-02): the replacement contains the commit itself, or it contains a
# commit with the same patch. A forward whose conflict a person resolved has another patch, so it does not count: it is
# named beside the missing commit for a person to compare, and the operator accepts the commit by its SHA. Everything
# this cannot read raises Unreadable, so nothing is retired on a guess.
#
# A commit that changes nothing but a version's own release notes has nothing to carry: those files exist on that
# version's line only, and forward-fix.sh leaves them out of a forward. They are left out of both sides of every
# comparison, by path. A subject never decides anything.
#
# Known limit: a fix that the replacement took and later reverted still counts as carried.
require "digest"
require "open3"
require "set"
require_relative "release_merge"

module ReleaseCarriage
  class Unreadable < StandardError; end

  # hint: the forward of the same pull request on the replacement, whose patch differs, or nil.
  Missing = Struct.new(:sha, :subject, :hint, keyword_init: true)
  # version_ref and by_ref name what stood for each version. branch_deleted: the version was read from its newest
  # candidate, so a commit pushed to its branch after that candidate cannot be seen.
  Result = Struct.new(:version_ref, :by_ref, :branch_deleted, :missing, keyword_init: true)
  # patch: the digest of the commit's own change, nil when it has none. For a merge, the change against its first parent.
  Commit = Struct.new(:sha, :parents, :subject, :patch, keyword_init: true) do
    def merge?
      parents.size > 1
    end
  end

  # Reads `git log -p` output into commits. A patch is compared as written, whitespace included, without what moves
  # between two lines of history: the line numbers and the blob names. A binary change keeps its blob names.
  class PatchReader
    def initialize(by)
      @by = by
      @commits = []
    end

    attr_reader :commits

    def header(line)
      finish
      sha, parents, subject = line.delete_prefix("\0").chomp.split("\0", 3)
      subject = subject.to_s.dup.force_encoding("UTF-8").scrub("?").gsub(/[[:cntrl:]]/, " ")
      @in_patch = false
      @commit = Commit.new(sha: sha, parents: parents.to_s.split, subject: subject)
    end

    def feed(line)
      return header(line) if line.start_with?("\0")

      # An empty line separates commits; a line of a file always has a prefix.
      return if line == "\n"

      if line.start_with?("diff --git ")
        @in_patch = true
        @skip = metadata?(line)
        @index = nil
      end
      # Output this does not know must not read as a commit that changes nothing.
      raise Unreadable, "git log printed something other than a patch" unless @in_patch
      return if @skip

      case line
      when /\Aindex / then @index = line
      when /\A@@/ then add("@@\n")
      when /\AGIT binary patch/ then add(@index.to_s + line)
      else add(line)
      end
    end

    def finish
      return unless @commit

      @commit.patch = @digest&.hexdigest
      @commits << @commit
      @commit = @digest = nil
    end

    private

    def add(line)
      (@digest ||= Digest::SHA256.new) << line
    end

    # The notes of any version but the replacement's own (ReleaseMetadata), as forward-fix.sh leaves them out.
    def metadata?(line)
      path = line[%r{\Adiff --git a/(.+) b/\1$}, 1]
      !path.nil? && ReleaseMerge::ReleaseMetadata.other_version?(path, @by)
    end
  end

  class Repo
    # Every setting a person's git configuration could change in a patch is given here.
    PATCH = %w[-p --no-color --no-ext-diff --no-textconv --no-renames --no-show-signature --full-index --binary
               --unified=3 --inter-hunk-context=0 --submodule=short --src-prefix=a/ --dst-prefix=b/].freeze
    FORMAT = "--format=%x00%H%x00%P%x00%s".freeze

    # `dir` is the repository; nil is the working directory.
    def initialize(dir: nil)
      @dir = dir
    end

    # Origin decides what each version is; the checkout must hold those commits. The version is its branch, or its
    # newest candidate once the branch is deleted. The replacement is its final tag once it has one (a later commit on
    # its branch is in no build), then its branch, then its newest candidate.
    def compare(version, by)
      raise Unreadable, "this checkout is shallow, so the commits cannot be compared" unless git("rev-parse", "--is-shallow-repository") == "false"

      refs = origin_refs(version, by)
      version_ref = branch(refs, version) || newest_rc(refs, version) ||
                    raise(Unreadable, "origin has no release/#{version} branch and no release candidate tag of #{version}: its commits cannot be read")
      by_ref = (refs.key?("refs/tags/v#{by}") ? "refs/tags/v#{by}" : nil) || branch(refs, by) || newest_rc(refs, by) ||
               raise(Unreadable, "origin has no tag and no release/#{by} branch for #{by}: what it carries cannot be read")
      Result.new(version_ref: short(version_ref), by_ref: short(by_ref), branch_deleted: version_ref.start_with?("refs/tags/"),
                 missing: missing(commit_of(version_ref, refs), commit_of(by_ref, refs), by))
    end

    private

    def missing(tip, by_tip, by)
      mine = commits([tip, "^#{by_tip}"], by)
      return [] if mine.empty?

      theirs = commits([by_tip, "^#{tip}"], by)
      patches = theirs.map(&:patch).compact.to_set
      # A pull request merged with a merge commit is forwarded as one commit, so a merge whose whole change is there
      # carries the commits it brought in.
      whole = mine.select { |c| c.merge? && patches.include?(c.patch) }
                  .flat_map { |c| git("rev-list", c.sha, "^#{c.parents.first}", "^#{by_tip}").split }.to_set
      mine.reject { |c| whole.include?(c.sha) || (c.merge? ? nothing_of_its_own?(c, by) : c.patch.nil? || patches.include?(c.patch)) }
          .map { |c| Missing.new(sha: c.sha, subject: c.subject, hint: forward_of(c, theirs)) }
    end

    # Whether a merge is exactly what git makes of its parents. Their commits are judged one by one; a resolution or an
    # edit made in the merge itself is in none of them. Git recomputes no merge of three or more parents.
    def nothing_of_its_own?(merge, by)
      merge.parents.size == 2 && read_log(["--no-walk", "--remerge-diff", merge.sha], by).fetch(0).patch.nil?
    end

    def commits(range, by)
      found = read_log(["--diff-merges=first-parent", *range], by)
      listed = git("rev-list", *range).split
      raise Unreadable, "git log did not answer for every commit" unless found.map(&:sha).sort == listed.sort

      found
    end

    # forward-fix.sh titles a forward "forward #N to TARGET", and a squash keeps the title.
    def forward_of(commit, theirs)
      pull = commit.subject[/\(#(\d+)\)\s*\z/, 1] || commit.subject[/\AMerge pull request #(\d+)\b/, 1]
      found = pull && theirs.find { |c| c.subject.match?(/\bforward ##{pull}\b/) }
      found && "#{found.sha} #{found.subject}"
    end

    def branch(refs, version)
      name = "refs/heads/release/#{version}"
      name if refs.key?(name)
    end

    def newest_rc(refs, version)
      refs.keys.grep(%r{\Arefs/tags/v#{Regexp.escape(version)}-rc\d+\z}).max_by { |name| name[/\d+\z/].to_i }
    end

    def short(ref)
      ref.sub(%r{\Arefs/(?:heads|tags)/}, "")
    end

    def origin_refs(*versions)
      patterns = versions.flat_map { |v| ["refs/heads/release/#{v}", "refs/tags/v#{v}", "refs/tags/v#{v}-rc*"] }
      git("ls-remote", "origin", *patterns).lines.to_h { |line| line.chomp.split("\t", 2).reverse }
    end

    def commit_of(ref, refs)
      git("rev-parse", "--verify", "--quiet", "#{refs.fetch(ref)}^{commit}")
    rescue Unreadable
      raise Unreadable, "#{short(ref)} on origin is #{refs.fetch(ref)}, which is not in this checkout: fetch and run again"
    end

    def command(*args)
      ["git", *(@dir ? ["-C", @dir] : []), *args]
    end

    # Git's own message can name a URL, so only the command and its status are shown.
    def git(*args)
      out, _err, status = Open3.capture3(*command(*args))
      raise Unreadable, "git #{args.first} exited #{status.exitstatus}" unless status.success?

      out.strip
    end

    # Read line by line: a range can hold hundreds of commits with their patches.
    def read_log(args, by)
      reader = PatchReader.new(by)
      Open3.popen2(*command("log", *PATCH, FORMAT, *args), err: File::NULL) do |stdin, stdout, wait|
        stdin.close
        stdout.binmode
        stdout.each_line { |line| reader.feed(line) }
        raise Unreadable, "git log exited #{wait.value.exitstatus}" unless wait.value.success?
      end
      reader.finish
      reader.commits
    end
  end
end
