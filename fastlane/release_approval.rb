# The approval rule for a release PR into main (#1521, ADR 0030). A release PR may
# be approved by the approver App only when every commit on it is one of two things:
#
#   - a fix that was merged into the release branch through an approved PR (the
#     commit is that PR's squash or merge commit, and the PR's base is the branch);
#   - a bot commit of the release train: authored by the release App or
#     github-actions, touching only release notes and the changelog, and nothing else.
#
# And the head must be green: every check on it has finished and passed, and at least one ran.
#
# Anything else refuses the approval, naming the commit, so a person judges it.
# Pure: the facts come from GitHub (see the CLI below), so the rule is table-tested
# without credentials (fastlane/test/release_approval_test.rb).
#
#   ruby fastlane/release_approval.rb check PR_NUMBER HEAD_SHA BASE_REF BASE_SHA
#     exit 0: approvable on HEAD_SHA; exit 1: refused (the reasons are on stderr), and a head that moved during the
#       judgement is named beside a policy reason;
#     exit 2: the judgement could not be made (an API error, or a usage error). Nothing is approved on any exit but 0.
#     exit 3: not judged (the back-merge workflow owns the PR); exit 5: stale target, the base, or the head with no policy
#       reason against the judged commit, moved before or during the judgement, so nothing is refused (the caller
#       dismisses clean, not as a refusal; the run for the new head judges it).
#     exit 6: pending, GitHub had still not computed whether the PR merges cleanly on the final read of the same target,
#       and nothing else refused it: nothing is approved or refused (the caller dismisses nothing for it; a rerun of the
#       PR's checks judges it again).
#
# Back-merges into develop and forward PRs are judged by their own rules, on the same pinned head.
#
# Needs GH_REPO and GH_TOKEN for gh. The workflow (release-pr-approve.yml) mints the approver App's token and
# approves the PR's head SHA only when this says so.
require "json"
# Set is autoloaded only from Ruby 3.2; the Gemfile allows 3.1, where to_set is a NoMethodError (a crash, not a verdict).
require "set"

module ReleaseApproval
  # Commit authors the train makes. The release App's bot login is <slug>[bot].
  BOT_AUTHORS = ["github-actions[bot]"].freeze
  BOT_APP_SUFFIX = "[bot]".freeze

  # Paths a bot commit may touch, for the version of its branch and nothing else:
  # a notes edit for another line would change that line's store text.
  def notes_paths(version)
    v = Regexp.escape(version)
    [
      %r{\Afastlane/release-notes/v#{v}/[^/]+\.txt\z},
      %r{\Adocs/changelog/#{v}\.md\z},
      %r{\ACHANGELOG\.md\z},
    ]
  end
  module_function :notes_paths

  # files: every path the commit touches, including the source of a rename (both paths, so a move out of the
  # allowed set is seen).
  # complete: false when GitHub's commit file listing reached its cap (COMMIT_FILES_CAP), so the list cannot be known
  # to be whole. Such a commit is refused whatever it changes: a file past the cap is never seen.
  Commit = Struct.new(:sha, :author, :files, :prs, :complete, keyword_init: true)
  COMMIT_FILES_CAP = 3000
  # app_forward is a lambda that answers the App's forward exception for this PR, or nil. It is called only when the PR is
  # merged into the branch being judged and is not approved on its own, and its read may fail (see merged_fix?).
  PullRequest = Struct.new(:number, :base_ref, :merged, :approved, :app_forward, keyword_init: true)

  # A check run this workflow starts itself is not waited for: the judgement is what it is deciding.
  OWN_CHECKS = ["approve"].freeze
  NOT_GREEN = %w[failure cancelled timed_out action_required startup_failure stale].freeze
  DECISIVE_REVIEWS = %w[APPROVED CHANGES_REQUESTED DISMISSED].freeze
  # The compare endpoint lists at most this many files. A change that reaches it cannot be known to be whole, so it is
  # refused rather than judged on its first 300 files.
  COMPARE_FILE_CAP = 300
  INCOMPLETE_LISTING = "the change lists #{COMPARE_FILE_CAP} files or more, so it cannot be judged whole".freeze
  # GitHub has not computed whether the PR merges cleanly. Never a policy refusal on its own: the back-merge and forward
  # rules return it only when nothing else refuses the PR, and the CLI resolves it with its final read of the same
  # target, or withholds the approval without refusing (Cli#check, review on #1558, round 23).
  PENDING_MERGEABILITY = "mergeability is not known yet".freeze
  # The notes paths of each version, as forward-fix.sh's notes_version reads them (the capture is the version).
  NOTES_VERSION = [
    %r{\Afastlane/release-notes/v([^/]+)/},
    # A top-level changelog only: forward-fix.sh resets docs/changelog/*.md, and a nested file (docs/changelog/archive/...)
    # is not another version's notes, so it stays in the expected patch.
    %r{\Adocs/changelog/([^/]+)\.md\z},
  ].freeze

  module_function

  # commits: [Commit] in PR order. branch: "release/X.Y.Z". release_app_slug: the release
  # App's slug (its login is slug + "[bot]"), or nil.
  # Returns [] when the PR may be approved, else a list of {sha:, reason:} refusals.
  def refusals(commits:, branch:, release_app_slug: nil)
    return [{ sha: nil, reason: "the PR has no commits" }] if commits.empty?

    commits.filter_map do |commit|
      reason = refusal_for(commit, branch: branch, release_app_slug: release_app_slug)
      { sha: commit.sha, reason: reason } if reason
    end
  end

  def approvable?(commits:, branch:, release_app_slug: nil)
    refusals(commits: commits, branch: branch, release_app_slug: release_app_slug).empty?
  end

  def refusal_for(commit, branch:, release_app_slug:)
    return "the file list of this commit is incomplete (GitHub lists at most #{COMMIT_FILES_CAP} files); a person judges it" if commit.complete == false
    # A bot notes commit qualifies on its own files, so it is accepted before the App's forward exception is read: that read
    # (the forward's original, compare and diff) cannot turn a commit the notes rule accepts into a failed judgement (review
    # on #1558, round 11). The commit's associated PRs and their reviews are still read when its facts are gathered
    # (commit_facts), so a failed read there fails the judgement closed (round 12). A bot commit that changes anything else
    # still needs an approved PR below, and a failed read for it still fails closed.
    return nil if bot?(commit.author, release_app_slug) && bot_refusal(commit, branch).nil?
    # An approved fix merged into the branch is judged as a fix, even when the release App made the merge commit (a
    # forward the approver accepted and the release App merged): the bot rule below is for commits with no approved PR.
    return nil if merged_fix?(commit, branch)
    return bot_refusal(commit, branch) if bot?(commit.author, release_app_slug)

    if commit.prs.empty?
      "no merged PR into #{branch} for this commit"
    elsif commit.prs.none? { |pr| pr.base_ref == branch && pr.merged }
      "the PR for this commit did not merge into #{branch}"
    else
      "the fix PR into #{branch} has no approval"
    end
  end

  def bot?(author, release_app_slug)
    return true if BOT_AUTHORS.include?(author)

    !release_app_slug.nil? && author == "#{release_app_slug}#{BOT_APP_SUFFIX}"
  end

  # A bot commit is approvable only when it changes notes and nothing else.
  def bot_refusal(commit, branch)
    return "bot commit changes no files" if commit.files.empty?

    version = branch[/\d+\.\d+\.\d+/].to_s
    allowed = notes_paths(version)
    other = commit.files.reject { |path| allowed.any? { |re| re.match?(path) } }
    return nil if other.empty?

    "bot commit changes #{other.first}, which is not release notes"
  end

  # Whether an associated PR is an approved fix into the branch. Each associated PR is answered on its own: an App forward
  # reads its original, compare and diff, and such a read can fail. A failed read never decides the commit by itself. Every
  # merged PR into the branch is tried, in order, and the first that qualifies ends it, so the verdict does not depend on
  # which association the API listed first (review on #1558, round 10). The read's error is raised only when nothing
  # qualifies, so the judgement fails closed rather than refusing on a read it could not make.
  def merged_fix?(commit, branch)
    unreadable = nil
    commit.prs.each do |pr|
      next unless pr.base_ref == branch && pr.merged
      return true if pr.approved

      next unless pr.app_forward

      begin
        return true if pr.app_forward.call
      rescue StandardError => e
        unreadable ||= e
      end
    end
    raise unreadable if unreadable

    false
  end

  # Whether a PR has an approval standing: the last decisive review of each reviewer decides for that reviewer.
  # Comments do not decide, so an approval survives a later comment. An approval followed by a request for changes
  # (or a dismissal) does not stand. reviews must be in the order GitHub lists them (oldest first).
  def approval_standing?(reviews)
    last = {}
    reviews.each do |review|
      state = review["state"].to_s
      next unless DECISIVE_REVIEWS.include?(state)

      last[review.dig("user", "login").to_s] = state
    end
    last.values.include?("APPROVED")
  end

  # The approvals that stand on a PR, judged as scripts/release/forward-approve.sh judges an original fix: the last
  # decisive review of each reviewer decides, the PR's author does not count, and an approval on the owner's behalf
  # is the owner's (a User) or CodeRabbit's (its Bot). Returns [trusted, other]: the approvals that count, and those
  # of anyone else, which hold a forward for a person.
  def standing_approvals(reviews, owner:, author:)
    last = {}
    reviews.each do |review|
      state = review["state"].to_s
      next unless DECISIVE_REVIEWS.include?(state)

      last[[review.dig("user", "login").to_s, review.dig("user", "type").to_s]] = state
    end
    approved = last.select { |(login, _), state| state == "APPROVED" && login != author.to_s }.keys
    trusted = approved.count { |login, type| trusted_approver?(login, type, owner) }
    [trusted, approved.size - trusted]
  end

  def trusted_approver?(login, type, owner)
    (login == owner && type == "User") || (login == "coderabbitai[bot]" && type == "Bot")
  end

  # The version a release-notes or changelog path belongs to, or nil (forward-fix.sh's notes_version).
  def notes_version(path)
    NOTES_VERSION.each do |re|
      match = re.match(path)
      return match[1] if match
    end
    nil
  end

  # The patch as forward-fix.sh lands it on target. A release branch keeps only the notes of its own version, so the
  # diffs of other versions' notes are dropped from the original before a forward is compared with it. develop keeps
  # every note. A change the forward did not make is still a difference: only the producer's own rule is removed.
  def drop_other_notes(patch, target)
    return patch.to_s unless target.to_s.start_with?("release/")

    want = target.to_s.delete_prefix("release/")
    patch.to_s.split(/(?=^diff --git )/).reject do |block|
      block_paths(block).any? { |path| (version = notes_version(path)) && version != want }
    end.join
  end

  # A rename or copy that moves notes of one version into another, or into code (or the reverse), on a release line. The
  # producer resets only the other version's side, and the patch text does not carry the destination's content for a
  # pure rename, so the forward cannot be compared line for line. Refused, not guessed. A rename whose sides are all
  # other versions' notes is dropped whole, as drop_other_notes does.
  def cross_version_rename?(patch, target)
    return false unless target.to_s.start_with?("release/")

    want = target.to_s.delete_prefix("release/")
    patch.to_s.split(/(?=^diff --git )/).any? do |block|
      next false unless block.lines.any? { |line| line.start_with?("rename from ", "copy from ") }

      paths = block_paths(block)
      others = paths.map { |path| (version = notes_version(path)) && version != want }
      others.any? && !others.all?
    end
  end

  # A binary change is named by its "Binary files" or "GIT binary patch" line, which carries no content identity on a
  # comparison against another base. Two different images would then read the same, so a binary change is never
  # judged the same as another.
  def binary_change?(patch)
    patch.to_s.each_line.any? { |line| line.start_with?("Binary files ", "GIT binary patch") }
  end

  # Every check run on the head is complete and passing (success, neutral or skipped), and at least one ran. The
  # approval workflow's own run is not counted.
  def checks_green?(checks)
    runs = checks.reject { |c| OWN_CHECKS.include?(c[:name]) }
    return "no checks have run on the head" if runs.empty?

    waiting = runs.find { |c| c[:status].to_s != "completed" }
    return "check #{waiting[:name]} has not finished" if waiting

    red = runs.find { |c| NOT_GREEN.include?(c[:conclusion].to_s) }
    red ? "check #{red[:name]} is #{red[:conclusion]}" : nil
  end

  # --- Back-merges and forward PRs into develop (and release/*) -----------------------------------
  #
  # Both are judged on what the merge would introduce: the comparison of the PR's base commit with the judged head
  # (its files, and its diff for a forward), both read by SHA. Neither trusts a title, a body or a commit message, and
  # neither reads the PR's live file listing, which a push can move between two reads.

  BACK_MERGE_HEAD = %r{\Aback-merge/v(\d+\.\d+\.\d+)\z}
  FORWARD_HEAD = %r{\Aforward/pr-(\d+)-to-(.+)\z}

  # The release App's bot login, or nil when the repository has no slug configured (then nothing is the App's).
  # A person opened it unless GitHub types the account a Bot, or its login is a bot's.
  def bot_author?(login, type)
    login = login.to_s
    type.to_s == "Bot" || login.end_with?(BOT_APP_SUFFIX) || BOT_AUTHORS.include?(login)
  end

  # Whether name is a branch name git accepts (git check-ref-format --branch), so a CLI argument any git branch can be
  # passes validation and the policy below names the wrong target, rather than the CLI stopping first (review on #1558,
  # round 12: `qa+next`). Validation only: forward_target? is still what decides which targets a forward may have.
  def git_branch_name?(name)
    name = name.to_s
    return false if name.empty? || name.start_with?("-", "/") || name.end_with?("/", ".")
    return false if name.include?("..") || name.include?("//") || name.include?("@{")
    return false if name.match?(/[\x00-\x20\x7f~^:?*\[\\]/)

    name.split("/").none? { |part| part.start_with?(".") || part.end_with?(".lock") }
  end

  # The base a forward may target: develop, or a release branch (X.Y.Z). A hotfix branch is never one.
  def forward_target?(base)
    base.to_s == "develop" || base.to_s.match?(%r{\Arelease/\d+\.\d+\.\d+\z})
  end

  # A `diff --git` header's two paths, as bytes (a rename names both). Git C-quotes a path that holds a quote, a
  # backslash, a control character or any non-ASCII byte (core.quotepath): "a/docs/caf\303\251.md". Unquoted, the bytes
  # are the path itself. A header whose unquoted name contains " b/" is split at the first one: that can only make a
  # file look missing, which refuses a forward, never approves one.
  GIT_HEADER = %r{\Adiff --git (?<a>"(?:[^"\\]|\\.)*"|a/.+?) (?<b>"(?:[^"\\]|\\.)*"|b/.+)\z}
  GIT_ESCAPES = { "a" => "\a", "b" => "\b", "t" => "\t", "n" => "\n", "v" => "\v", "f" => "\f", "r" => "\r",
                  '"' => '"', "\\" => "\\" }.freeze

  # A header whose two sides are the same unquoted path (every change that is not a rename). The split below cannot read
  # such a path when its name contains " b/", so the equal sides are matched whole.
  SAME_PATH_HEADER = %r{\Adiff --git a/(?<p>.+) b/\k<p>\z}

  def header_paths(line)
    text = line.b.delete_suffix("\n")
    if (same = text.match(SAME_PATH_HEADER))
      return [same[:p], same[:p]]
    end

    match = text.match(GIT_HEADER) or return []
    [side_path(match[:a], "a/"), side_path(match[:b], "b/")]
  end

  # The two paths one diff block names, as bytes. The explicit names win: a rename or copy names both sides, and a text
  # change has ---/+++ lines (before its first hunk) that name each side. Only a block with neither (a mode change, an
  # empty file or a binary change) is read from its `diff --git` line. A new or deleted file names its one path twice.
  def block_paths(block)
    lines = block.b.lines.map { |line| line.delete_suffix("\n") }
    old = lines.filter_map { |line| line[/\A(?:rename|copy) from (.+)\z/, 1] }.first
    new = lines.filter_map { |line| line[/\A(?:rename|copy) to (.+)\z/, 1] }.first
    return [unquote_git(old), unquote_git(new)] if old && new

    head = lines.take_while { |line| !line.start_with?("@@") }
    minus = head.find { |line| line.start_with?("--- ") }&.delete_prefix("--- ")&.delete_suffix("\t")
    plus = head.find { |line| line.start_with?("+++ ") }&.delete_prefix("+++ ")&.delete_suffix("\t")
    before = minus && minus != "/dev/null" ? side_path(minus, "a/") : nil
    after = plus && plus != "/dev/null" ? side_path(plus, "b/") : nil
    return [before || after, after || before] if before || after

    header_paths(lines.first.to_s)
  end

  # One side without its a/ or b/ prefix. A quoted side is unquoted first: the prefix is inside the quotes.
  def side_path(token, prefix)
    unquote_git(token).delete_prefix(prefix)
  end

  def unquote_git(token)
    return token unless token.start_with?('"')

    token[1...-1].gsub(/\\([0-7]{3}|.)/) do
      code = Regexp.last_match(1)
      code.match?(/\A[0-7]{3}\z/) ? code.to_i(8).chr : GIT_ESCAPES.fetch(code, code)
    end
  end

  # The paths a diff names, as bytes. Read as bytes, so a path compares with a file name from the API by its bytes.
  def diff_paths(patch)
    patch.to_s.b.split(/(?=^diff --git )/).select { |block| block.start_with?("diff --git ") }.flat_map { |block| block_paths(block) }.to_set
  end

  def app_author?(author, release_app_slug)
    !release_app_slug.nil? && !release_app_slug.empty? && author == "#{release_app_slug}#{BOT_APP_SUFFIX}"
  end

  # Whether the forward commit's recorded committer is the release App. Its workflows commit as
  # "<id>+<slug>[bot]@users.noreply.github.com" (release-forward.yml), the address forward-approve.sh compares with, and
  # GitHub resolves it to the App's Bot account. Both must agree: the email names that account's id. committer is
  # { login:, type:, id:, email: } as the compare listing reads it, or nil when the judged commit was not listed.
  # This is the identity the commit records, as in the Bash rule, not proof that the App made it: whoever can push to the
  # forward branch can record it. What bounds such a commit is the rest of the rule (one commit, the merged original's
  # exact patch, its standing approval, green checks). Requiring a verified signature is an owner decision (#1624; the
  # forwards are unsigned today).
  def app_committed?(committer, release_app_slug)
    return false unless committer && app_author?(committer[:login], release_app_slug) && committer[:type] == "Bot"
    return false unless committer[:id].is_a?(Integer)

    committer[:email] == "#{committer[:id]}+#{release_app_slug}#{BOT_APP_SUFFIX}@users.noreply.github.com"
  end

  # A back-merge into develop (back-merge/vX.Y.Z), opened by the release App. Approvable when it touches only the
  # release notes of its own version and nothing else, is not a draft, merges cleanly, and its checks are green.
  # Returns the reasons it is refused; [] means approvable.
  def back_merge_refusals(pr:, checks:, release_app_slug: nil)
    policy = back_merge_policy(pr, release_app_slug: release_app_slug)
    return policy if policy.any?

    reason = checks_green?(checks)
    return [reason] if reason

    # Last: a pending mergeability is the verdict only when nothing else refuses the PR (PENDING_MERGEABILITY).
    pr[:mergeable].nil? ? [PENDING_MERGEABILITY] : []
  end

  # The back-merge checks that need only the PR object, no comparison: the judge runs them before it reads the
  # comparison, so a failed read cannot turn one of these refusals into an unjudged run (review on #1558, round 29).
  def back_merge_shape(pr, release_app_slug: nil)
    head = pr[:head_ref].to_s
    return ["not a back-merge branch (#{head})"] unless head.match?(BACK_MERGE_HEAD)
    return ["not into develop (#{pr[:base_ref]})"] unless pr[:base_ref] == "develop"
    return ["not opened by the release App"] unless app_author?(pr[:author], release_app_slug)
    return ["the PR is a draft"] if pr[:draft]
    return ["the PR conflicts with develop"] if pr[:mergeable] == false

    []
  end

  # Every back-merge check but the checks and the pending mergeability: its shape, then its pinned file listing against
  # the allow-list. The judge returns these before it reads the head's checks, which cannot change them; a back-merge
  # that passes them still needs readable, green checks (review on #1558, round 29).
  def back_merge_policy(pr, release_app_slug: nil)
    shape = back_merge_shape(pr, release_app_slug: release_app_slug)
    return shape if shape.any?
    return ["the back-merge changes no files"] if pr[:files].empty?
    return [INCOMPLETE_LISTING] if pr[:incomplete]

    version = pr[:head_ref].to_s[BACK_MERGE_HEAD, 1]
    allowed = notes_paths(version)
    other = pr[:files].reject { |path| allowed.any? { |re| re.match?(path) } }
    other.empty? ? [] : ["the back-merge changes #{other.first}, which is not release notes for #{version}"]
  end

  # Forward PRs: head forward/pr-N-to-TARGET, into develop or release/X.Y.Z, opened by the release App. Approvable when
  # it is not empty, is a clean cherry-pick of the original #N (the same change), the original merged into a release
  # or hotfix branch, the PR is not a draft, and its checks are green.
  # An empty forward is never approved: the caller comments on it instead (EMPTY_FORWARD).
  EMPTY_FORWARD = "empty forward: close"

  # The checks that need only the PR's own facts, in order. forward_judgement runs them before it reads the original, the
  # checks or the diff, so an ineligible PR is refused without those reads (review on #1558, round 9). The same list leads
  # forward_refusals, so the verdict does not depend on which caller asked.
  def forward_eligibility(pr, release_app_slug: nil)
    shape = forward_shape(pr, release_app_slug: release_app_slug)
    return shape if shape.any?
    return [EMPTY_FORWARD] if pr[:files].empty?
    # The Bash rule (forward-approve.sh) holds a forward that is not exactly one commit beyond its target, and so does this
    # one: a second commit that changes nothing has the same files and diff as a one-commit forward. The tree match does not
    # replace the count (review on #1558, round 9). An unknown count is refused, not guessed.
    unless pr[:commit_count] == 1
      count = pr[:commit_count] ? "#{pr[:commit_count]} commits" : "an unknown number of commits"
      return ["the forward is #{count} ahead of #{pr[:base_ref]}, not one: a person judges it"]
    end
    # The Bash rule holds a forward commit that is a merge (forward-approve.sh reads its parents), and so does this one: a merge
    # one commit ahead passes the count, because its second parent is already reachable from the base (review on #1558,
    # round 14). forward-fix.sh makes single-parent commits (a cherry-pick, an empty commit). A commit missing from the listing is refused, not guessed.
    unless pr[:parent_count] == 1
      parents = pr[:parent_count] ? "has #{pr[:parent_count]} parents" : "has an unknown number of parents"
      return ["the forward commit #{parents}, not one: a person judges it"]
    end
    # The Bash rule holds a forward commit whose recorded committer is not the release App (forward-approve.sh compares its
    # committer email with the App's), and so does this one: an App-opened forward that a person committed is the person's
    # change, whatever it matches (review on #1558, round 12). An unknown committer is refused, not guessed. The recorded
    # committer is not verified provenance (app_committed?, #1624).
    return ["the forward commit was not committed by the release App: a person judges it"] unless app_committed?(pr[:committer], release_app_slug)
    return [INCOMPLETE_LISTING] if pr[:incomplete]

    []
  end

  # The forward checks that need only the PR object, no comparison, in forward_eligibility's order. The judge runs them
  # before it reads the comparison, so a failed read cannot turn one of these refusals into an unjudged run (review on
  # #1558, round 29). The target checks come before the empty return: a PR on the wrong base is refused as such, empty
  # or not (review on #1558, round 10). The empty return stays before the original and diff reads (forward_judgement).
  def forward_shape(pr, release_app_slug: nil)
    match = FORWARD_HEAD.match(pr[:head_ref].to_s)
    return ["not a forward branch (#{pr[:head_ref]})"] unless match
    return ["not opened by the release App"] unless app_author?(pr[:author], release_app_slug)
    return ["the PR is a draft"] if pr[:draft]
    return ["the forward targets #{pr[:base_ref]}, which is neither develop nor a release branch"] unless forward_target?(pr[:base_ref])
    return ["the forward does not target its branch (#{pr[:base_ref]})"] unless match[2] == pr[:base_ref].tr("/", "-")

    []
  end

  def forward_refusals(pr:, original:, forward_patch:, original_patch:, checks:, release_app_slug: nil)
    early = forward_eligibility(pr, release_app_slug: release_app_slug)
    return early if early.any?

    # The order forward_judgement reads in: each confirmed refusal comes before the next read, so the verdict does not
    # depend on which caller asked. The conflict, then the original, then the forward's checks, and the forward's diff
    # last (review on #1558, rounds 28 and 29).
    conflict = forward_conflict(pr)
    return conflict if conflict.any?

    match = FORWARD_HEAD.match(pr[:head_ref].to_s)
    refused = original_refusals(original, match[1])
    return refused if refused.any?

    reason = checks_green?(checks)
    return [reason] if reason

    shown = diff_paths(forward_patch)
    missing = pr[:files].reject { |path| shown.include?(path.b) }
    return ["the diff does not show #{missing.first}, so it cannot be judged whole"] unless missing.empty?
    # The original is compared as it lands on this target: the other versions' notes are not part of the forward.
    return ["the original renames release notes across versions, which the forward's patch cannot be compared with: a person judges it"] \
      if cross_version_rename?(original_patch, pr[:base_ref])
    original_change = drop_other_notes(original_patch, pr[:base_ref])
    return ["the forward is not the same change as ##{match[1]}"] unless same_change?(forward_patch, original_change)

    # Last: a pending mergeability is the verdict only when nothing else refuses the PR (PENDING_MERGEABILITY).
    pr[:mergeable].nil? ? [PENDING_MERGEABILITY] : []
  end

  # A confirmed conflict with the target, from the PR's own facts. forward_judgement returns it before the original and
  # the diff are read (review on #1558, round 28); the same list decides here.
  def forward_conflict(pr)
    pr[:mergeable] == false ? ["the forward conflicts with #{pr[:base_ref]}"] : []
  end

  # The original's own checks, from its metadata and reviews alone. original_judgement runs them before it reads the
  # original's diff, so a failed diff read cannot turn a refusal into an unjudged run (review on #1558, round 27); the
  # same list decides here, so the two cannot drift.
  def original_refusals(original, number)
    metadata = original_metadata_refusals(original, number)
    return metadata if metadata.any?
    # A fix that merged without an owner or CodeRabbit approval is held for a person by forward-approve.sh; the App's
    # approval of its forward is no better than that hold.
    return ["original ##{number} has no standing approval from the owner or CodeRabbit"] if original[:trusted].to_i.zero?
    return ["original ##{number} has a standing approval from someone other than the owner or CodeRabbit"] if original[:other].to_i.positive?

    []
  end

  # The original's checks that need only its PR object: merged into a release or hotfix branch, opened by a person.
  # original_judgement runs them before it reads the original's reviews, which cannot change them (review on #1558,
  # round 29); an original that passes them still needs readable reviews.
  def original_metadata_refusals(original, number)
    return ["original ##{number} is not merged into a release or hotfix branch"] unless original_merged_fix?(original)
    return ["original ##{number} was opened by a bot, not a person"] if original[:bot]

    []
  end

  def original_merged_fix?(original)
    return false unless original && original[:merged]

    base = original[:base_ref].to_s
    base.start_with?("release/", "hotfix/")
  end

  # The forward's original number, from its branch name, or nil.
  def original_number(head_ref)
    FORWARD_HEAD.match(head_ref.to_s)&.[](1)&.to_i
  end

  # Whether a merged PR the release rule reads is the release App's forward, as release-forward.yml tells one: a
  # forward/pr-N-to-* head in this repository, opened by the App. The name alone is not enough: a person may merge an
  # ordinary fix from a branch with that name, and that fix keeps the ordinary approval rule (review on #1558, round 16).
  # A fork's head is never the App's forward. With no slug configured the App cannot be told apart, so a same-repository
  # forward-named PR keeps the strict rule: that is the closed side.
  def app_forward_pr?(head_ref:, head_repo:, author:, repo:, release_app_slug:)
    return false unless original_number(head_ref) && head_repo.to_s == repo.to_s
    return true if release_app_slug.to_s.empty?

    app_author?(author, release_app_slug)
  end

  # The change a unified diff makes, per file, as an ORDERED list of its significant lines: an added or removed
  # line, a "\ No newline" marker that follows one, a file's mode (its mode lines, or the mode an index line names), rename or copy header,
  # or a binary marker. Context, hunk headers and the blob hashes of index lines (which differ on another base) are not
  # part of the change. A file with no text hunk
  # still appears under its path (a mode change of a binary file, say), so such a change is compared too.
  # The similarity score of a rename or copy is not a file operation: a clean cherry-pick moves it (93% on one base, 94%
  # on another) without changing what the commit does. The rename and copy paths themselves are still compared.
  FILE_OPERATION = /\A(old mode|new mode|new file mode|deleted file mode|rename from|rename to|copy from|copy to|Binary files |GIT binary patch)/
  # The mode an index line names when the file keeps it: the same hunk edits a regular file (100644), an executable
  # (100755) or a symlink (120000) alike, so the file's kind is part of the change. Only the blob ids are dropped (review on
  # #1558, round 27). A new, deleted or mode-changed file names no mode here; its mode lines above already carry it.
  INDEX_MODE = /\Aindex \h+\.\.\h+ (\d{6})\z/

  def changed_lines(patch)
    changes = {}
    patch.to_s.b.split(/(?=^diff --git )/).each do |block|
      next unless block.start_with?("diff --git ")

      # The new side's path, decoded like every other header read (a quoted header names the same file as a bare one).
      path = block_paths(block).last || block.lines.first.to_s.chomp
      changes[path] ||= []
      in_hunk = false
      edited = false
      block.lines.drop(1).each do |raw|
        line = raw.delete_suffix("\n")
        if line.start_with?("@@")
          in_hunk = true
          edited = false
        elsif in_hunk
          # A "\ No newline" marker belongs to the line before it. After an added or removed line it is part of that edit;
          # after a context line it only says the unchanged end of the file lacks a newline on that base, which a clean
          # cherry-pick onto a base that has one does not carry (review on #1558, round 28).
          if line.start_with?("\\")
            changes[path] << line if edited
          else
            edited = line.start_with?("+", "-")
            changes[path] << line if edited
          end
        elsif FILE_OPERATION.match?(line)
          changes[path] << line
        elsif (mode = INDEX_MODE.match(line))
          changes[path] << "mode #{mode[1]}"
        end
      end
    end
    changes
  end

  # Two patches make the same change when they change the same files, with the same significant lines in the same
  # order, and the same file operations. Context may differ (the cherry-pick lands on another base). An empty patch
  # never matches: it changes nothing.
  def same_change?(patch_a, patch_b)
    a = changed_lines(patch_a)
    b = changed_lines(patch_b)
    !a.empty? && a.values.any?(&:any?) && a == b && !binary_change?(patch_a) && !binary_change?(patch_b)
  end

  # Raised when the empty-forward comment cannot be posted: the run fails, the forward stays unapproved, and a rerun
  # posts the comment (it is looked for by its marker).
  class CommentFailed < StandardError; end

  # The gh-backed facts for one PR, then the rule. Every API call is a read; the only write is the approval the
  # workflow makes after this returns 0, and the one comment on an empty forward.
  class Cli
    DISMISSAL_MESSAGE = "Dismissed by the release-approval rule (#1521): this approval is not for the PR's current head, " \
                        "or the rule no longer approves the PR."
    MARKER_EMPTY_FORWARD = "<!-- release-approval:empty-forward -->"
    BACK_MERGE_SCRIPT = File.expand_path("../scripts/release/back-merge.sh", __dir__).freeze

    def initialize(repo:, runner: nil)
      @repo = repo
      @runner = runner || ->(args) { gh(args) }
    end

    # Judges the PR on expected_sha. Returns :stale, without judging, when the PR's head is not expected_sha, and again when
    # the head moved while its commits and checks were read and nothing refused the judged commit: only the head that was
    # judged is approved, and a head move alone is not a refusal of it.
    # Returns true (approvable), false (refused, with the reasons on stderr), :stale (the head or the base is not the judged
    # one: nothing is refused), :pending (GitHub has still not computed its mergeability on the final read: nothing is
    # approved or refused), or :not_mine (the back-merge workflow owns it: nothing is judged, refused or dismissed).
    # expected_base and expected_base_sha are what the CLI always passes (the base the listing read). The commit is what is
    # bound: a base branch keeps its name while its commit moves. A caller without them judges the head alone.
    def check(number, expected_sha, expected_base: nil, expected_base_sha: nil)
      pr = api("repos/#{@repo}/pulls/#{number}")
      # A head that is not the listed one was never judged here: :stale, not a refusal, so the cleanup is clean and an
      # approval on a head that comes back is kept (review on #1558, round 11). The run for the live head judges it.
      unless pr.dig("head", "sha") == expected_sha
        warn "stale target: the head is #{pr.dig('head', 'sha')}, not #{expected_sha}; the run for that head judges it"
        return :stale
      end
      # The base is part of what is judged: a PR retargeted after the listing is a different PR (review on #1558). Nothing was
      # judged on that base, so it is :stale, not a refusal: a refusal cleans up the approval on the listed base, which this
      # run never judged (review on #1558, round 9). A base move brings no run for the PR's head, so no base diagnostic
      # promises one: the workflow summary says how to have it judged (review on #1558, round 22).
      if expected_base_sha && pr.dig("base", "sha") != expected_base_sha
        warn "stale target: the base is #{pr.dig('base', 'ref')} at #{pr.dig('base', 'sha')}, not #{expected_base} at #{expected_base_sha}; nothing was judged on it"
        return :stale
      end
      # The branch NAME is part of the target too: the same commit on another branch is another PR for this rule (review on #1558).
      if expected_base && pr.dig("base", "ref") != expected_base
        warn "stale target: the base branch is #{pr.dig('base', 'ref')}, not #{expected_base}; nothing was judged on it"
        return :stale
      end
      return :not_mine if owned_by_back_merge?(pr, expected_sha)

      slug = ENV["RELEASE_APP_SLUG"]
      reasons = case pr.dig("head", "ref")
                when ReleaseApproval::BACK_MERGE_HEAD then back_merge_reasons(number, pr, slug, expected_sha)
                when ReleaseApproval::FORWARD_HEAD then forward_judgement(number, pr, slug, expected_sha)
                else release_reasons(number, pr, slug, expected_sha)
                end
      after = api("repos/#{@repo}/pulls/#{number}")
      moved = after.dig("head", "sha")
      # A base that moved during the judgement is :stale whatever the verdict was: the judged target is no longer the live one,
      # and a refusal of it would clean up an approval the live base may still stand behind (review on #1558, round 9).
      if expected_base_sha && after.dig("base", "sha") != expected_base_sha
        warn "stale target: the base moved to #{after.dig('base', 'ref')} during the judgement; nothing was judged on it"
        return :stale
      end
      if expected_base && after.dig("base", "ref") != expected_base
        warn "stale target: the base branch changed to #{after.dig('base', 'ref')} during the judgement; nothing was judged on it"
        return :stale
      end
      # A pending mergeability is no policy reason (PENDING_MERGEABILITY): nothing else refused the judged commit.
      pending = reasons == [ReleaseApproval::PENDING_MERGEABILITY]
      # A head that moved with no policy reason against the judged commit is :stale too: a refusal would dismiss the approval
      # on that commit if the head came back to it before the cleanup (review on #1558, round 11). A policy refusal of the
      # judged commit stays a refusal, with the move named beside it.
      if moved != expected_sha && (reasons.empty? || pending)
        warn "stale target: the head moved to #{moved} during the judgement; the run for that head judges it"
        return :stale
      end
      # The final read is of the same head and base: its mergeability decides a pending one. A confirmed conflict is a
      # refusal; one still pending withholds the approval without refusing, so nothing is dismissed for it (review on
      # #1558, round 23).
      # The mergeability read last is of the base on the final read. A caller that passed no expected base has no guard
      # above, so the final base is compared with the one judged on the first read: a pending result is resolved only
      # on the judged head, base commit and base branch (review on #1558, round 24).
      if pending && (after.dig("base", "sha") != pr.dig("base", "sha") || after.dig("base", "ref") != pr.dig("base", "ref"))
        warn "stale target: the base moved to #{after.dig('base', 'ref')} at #{after.dig('base', 'sha')} during the judgement; its mergeability was not read on the judged base"
        return :stale
      end
      if pending
        case after["mergeable"]
        when true then reasons = []
        when false then reasons = ["the PR conflicts with #{after.dig('base', 'ref')}"]
        else
          warn "pending: GitHub has not computed whether the PR merges cleanly into #{after.dig('base', 'ref')}; nothing was approved or refused"
          return :pending
        end
      end
      reasons << "the head moved to #{moved} during the judgement" unless moved == expected_sha
      # The empty-forward notice is posted only now, after the final read: a head that moved during the judgement is not the
      # commit the notice would name, and that commit gets its own judgement.
      comment_empty_forward(number, expected_sha) if reasons.include?(ReleaseApproval::EMPTY_FORWARD) && moved == expected_sha
      reasons.each { |reason| warn "refused: #{reason}" }
      reasons.empty?
    end

    # The base an approval was judged against: its commit AND its branch name (BASE_MARKER, written by the approve step).
    # The name is kept because a PR retargeted to another branch that points at the same commit is another target. An
    # approval written before the marker carried a name has no target, so it matches nothing and is judged again.
    BASE_MARKER = /<!-- release-approval: base=(\h{40}) ref=(\S+) -->/.freeze

    def approval_target(review)
      match = review["body"].to_s.match(BASE_MARKER)
      match && [match[1], match[2]]
    end

    # Dismisses the approver App's APPROVED reviews that do not stand behind the PR as it is now. One rule for every
    # caller: an approval is current only when its commit is the live head AND its recorded base is the live base commit.
    # A run refusing the judged target itself also dismisses the approval on that target. The reviews are listed first,
    # and the live target is read again before EACH dismissal, so an approval a successor made while this run works is
    # kept. A PR the back-merge workflow owns on that live read is left alone. An unreadable target raises, and a dismissal
    # that fails raises, so the caller fails.
    def dismiss_approvals(number, approver:, judged_head:, judged_base:, judged_ref:, refused:)
      reviews = api("repos/#{@repo}/pulls/#{number}/reviews", list: true)
      approvals = reviews.select { |review| review.dig("user", "login") == approver && review["state"] == "APPROVED" }
      dismissed = []
      approvals.each do |review|
        live = api("repos/#{@repo}/pulls/#{number}")
        live_head, live_base, live_ref = live_target_of(number, live)
        # The back-merge workflow owns the live PR: nothing here dismisses its approvals. Ownership is read on this same live
        # read, not taken from the run's earlier `owned` answer, which a retarget away and back can make stale (review on
        # #1558, round 11).
        next if owned_by_back_merge?(live, live_head)
        # Without RELEASE_APP_SLUG ownership cannot be read, so an untouched tagged back-merge may still be the back-merge
        # workflow's: its approval (on the live head, with no base marker) is kept, never dismissed (review on #1558, round 14).
        next if review["commit_id"] == live_head && approval_target(review).nil? && ownership_unknown?(live, live_head)

        # A refusal dismisses the approval on the judged target only when that target is still the live one, branch name
        # included: a refusal for another branch at the same commit must not dismiss a review that stands for this one.
        own_refusal = refused && judged_head == live_head && judged_base == live_base && judged_ref == live_ref
        next if !own_refusal && review["commit_id"] == live_head && approval_target(review) == [live_base, live_ref]

        @runner.call(["api", "-X", "PUT", "-f", "message=#{DISMISSAL_MESSAGE}",
                      "repos/#{@repo}/pulls/#{number}/reviews/#{review.fetch('id')}/dismissals"])
        dismissed << review.fetch("id")
      end
      dismissed
    end

    # The approval's last gate, read immediately before it is submitted (the workflow's approve step). :current when the
    # PR still has the judged head, and the judged base COMMIT and branch NAME (a name can stay while its commit moves,
    # and a commit can stay while its name moves to another branch). :base_moved dismisses the approvals that do not match
    # the live target, and the caller withholds its own approval. The judged run did not refuse anything here, so the
    # dismissal is not a refusal: an approval that matches a base the PR has returned to is kept. :head_moved changes
    # nothing here; the caller dismisses what the new head does not stand behind.
    # A PR that is closed or a draft now is :not_open: nothing is approved, whatever its SHAs say (the caller skips it). An
    # open draft gets the clean dismissal first, whatever moved: the approvals its live head and base do not stand behind
    # go (an older head's, or one judged against an older base), and one that matches the live target stays. A draft is
    # not judged, so no judgement would withdraw them while it stays a draft (review on #1558, rounds 28 and 29; #1636).
    # A closed PR is left alone.
    def target_state(number, judged_head:, judged_base:, judged_ref:, approver:)
      pr = api("repos/#{@repo}/pulls/#{number}")
      unless pr["state"] == "open" && pr["draft"] != true
        if pr["state"] == "open"
          dismiss_approvals(number, approver: approver, judged_head: judged_head, judged_base: judged_base, judged_ref: judged_ref,
                            refused: false)
        end
        return :not_open
      end

      live_head, live_base, live_ref = live_target_of(number, pr)
      if live_base != judged_base || live_ref != judged_ref
        dismiss_approvals(number, approver: approver, judged_head: judged_head, judged_base: judged_base, judged_ref: judged_ref,
                          refused: false)
        return :base_moved
      end
      live_head == judged_head ? :current : :head_moved
    end

    # The PR's head commit, base commit and base branch name as GitHub has them now. Never trusted from a caller or an
    # earlier read: pr is a PR object read just now.
    def live_target_of(number, pr)
      head = pr.dig("head", "sha")
      base = pr.dig("base", "sha")
      ref = pr.dig("base", "ref")
      raise "the live head of ##{number} could not be read" unless head.is_a?(String) && head.match?(/\A\h{40}\z/)
      raise "the live base of ##{number} could not be read" unless base.is_a?(String) && base.match?(/\A\h{40}\z/)
      raise "the live base branch of ##{number} could not be read" unless ref.is_a?(String) && !ref.empty?

      [head, base, ref]
    end

    # The PR's ownership on sha, read from GitHub: see owned_by_back_merge?.
    def owned_pr?(number, sha)
      owned_by_back_merge?(api("repos/#{@repo}/pulls/#{number}"), sha)
    end

    # True when scripts/release/back-merge.sh decide would merge this PR: an untouched back-merge into develop whose head
    # is its release tag's commit, opened by the release App. That workflow owns the merge, so this judge neither judges
    # nor dismisses the PR. Both read one predicate (decide), so they cannot disagree about which PRs are theirs. The
    # tag's commit comes from the API because this job's checkout has no tags.
    def owned_by_back_merge?(pr, sha)
      head = pr.dig("head", "ref").to_s
      slug = ENV["RELEASE_APP_SLUG"].to_s
      return false unless pr.dig("head", "sha") == sha && pr.dig("base", "ref") == "develop" && !slug.empty?
      return false unless head.match?(ReleaseApproval::BACK_MERGE_HEAD)

      tagged = tag_commit(head.delete_prefix("back-merge/"))
      return false unless tagged

      verdict = IO.popen({ "BASE_REF" => "develop", "HEAD_REF" => head, "SAME_REPO" => (pr.dig("head", "repo", "full_name") == @repo).to_s,
                           "AUTHOR" => pr.dig("user", "login").to_s, "APP_LOGIN" => "#{slug}[bot]", "HEAD_SHA" => sha,
                           "TESTED_SHA" => sha, "TAGGED_SHA" => tagged }, [BACK_MERGE_SCRIPT, "decide"],
                         err: %i[child out], &:read)
      raise "back-merge.sh decide exited #{$?&.exitstatus}" unless $?&.success?

      verdict.lines.last.to_s.strip == "merge"
    end

    # True when RELEASE_APP_SLUG is empty and the PR is a back-merge into develop whose head is sha and is its release tag's
    # commit: the shape back-merge-auto.yml merges, whose author (the release App) cannot be checked without the slug. The
    # cleanup keeps that workflow's approval on such a PR rather than guess (review on #1558, round 14).
    def ownership_unknown?(pr, sha)
      return false unless ENV["RELEASE_APP_SLUG"].to_s.empty?

      head = pr.dig("head", "ref").to_s
      return false unless pr.dig("head", "sha") == sha && pr.dig("base", "ref") == "develop"
      return false unless head.match?(ReleaseApproval::BACK_MERGE_HEAD)

      tag_commit(head.delete_prefix("back-merge/")) == sha
    end

    # How many tag objects tag_commit follows before it gives up: git objects cannot form a cycle, so only a broken answer
    # reaches it, and that fails the judgement rather than read as "no tag".
    TAG_PEEL_LIMIT = 10

    # The commit a tag names, or nil when the tag does not exist or names no commit. matching-refs is a prefix match, so
    # the exact ref is picked. An annotated tag is followed through every tag object it points at until a commit, as
    # back-merge.sh's `^{commit}` does: one level only would give the inner tag's SHA, so the two workflows would disagree
    # on who owns the PR (review on #1558, round 24). A tag on a tree or blob names no commit, as `^{commit}` fails.
    def tag_commit(tag)
      ref = api("repos/#{@repo}/git/matching-refs/tags/#{tag}").find { |candidate| candidate["ref"] == "refs/tags/#{tag}" }
      return nil unless ref

      # The answer of the last allowed lookup is read too: a commit reached on the tenth lookup is the tag's commit, and
      # only a tag that would need an eleventh fails (review on #1558, round 25).
      object = ref.fetch("object")
      lookups = 0
      loop do
        case object["type"]
        when "commit" then return object.fetch("sha")
        when "tag"
          raise "the tag #{tag} is nested more than #{TAG_PEEL_LIMIT} levels deep" if lookups == TAG_PEEL_LIMIT

          lookups += 1
          object = api("repos/#{@repo}/git/tags/#{object.fetch('sha')}").fetch("object")
        else return nil
        end
      end
    end

    private

    def release_pr?(pr)
      pr.dig("head", "ref").to_s.match?(%r{\A(release|hotfix)/}) && pr.dig("base", "ref") == "main"
    end

    def release_reasons(number, pr, slug, sha)
      return ["#{pr.dig('head', 'ref')} into #{pr.dig('base', 'ref')} is not a release PR into main"] unless release_pr?(pr)

      reasons = []
      commits = commit_set(pr, sha, reasons)
      reasons += ReleaseApproval.refusals(commits: commits, branch: pr.dig("head", "ref"), release_app_slug: slug)
                                .map { |r| "#{r[:sha]&.[](0, 12) || 'the PR'}: #{r[:reason]}" }
      # One rule for every judged shape: a refusal already confirmed is returned before the next read, which cannot change
      # it, and with no refusal established every read stays mandatory. A failed read after a confirmed refusal exits 2,
      # whose clean cleanup keeps an approval on the live target, where the refusal withdraws it (review on #1558, rounds
      # 28 and 29). Here: the commits before the head's checks.
      return reasons if reasons.any?

      reason = ReleaseApproval.checks_green?(head_checks(sha))
      reason ? [reason] : []
    end

    # The same rule as release_reasons: the shape on the PR object before the comparison is read, the allow-list on the
    # pinned comparison before the head's checks are read (review on #1558, round 29).
    def back_merge_reasons(number, pr, slug, sha)
      shape = ReleaseApproval.back_merge_shape(pr_own_facts(number, pr), release_app_slug: slug)
      return shape if shape.any?

      facts = pr_facts(number, pr, sha)
      policy = ReleaseApproval.back_merge_policy(facts, release_app_slug: slug)
      return policy if policy.any?

      ReleaseApproval.back_merge_refusals(pr: facts, checks: head_checks(sha), release_app_slug: slug)
    end

    # The forward rule on the head sha, with no side effect (forward_reasons adds the empty-forward comment).
    def forward_judgement(number, pr, slug, sha)
      # The shape on the PR object first, before the comparison is read (review on #1558, round 29).
      shape = ReleaseApproval.forward_shape(pr_own_facts(number, pr), release_app_slug: slug)
      return shape if shape.any?

      facts = pr_facts(number, pr, sha)
      # The checks that need only the PR's own facts decide first, before the original, the checks or the diff are read: an
      # ineligible PR (a person's, a draft) is refused without those reads, and an empty forward (a cherry-pick that needs a
      # person's conflict resolution) is named without them, so a failed read cannot stop the comment that says so (review on
      # #1558, round 9).
      early = ReleaseApproval.forward_eligibility(facts, release_app_slug: slug)
      return early if early.any?

      # A refusal already confirmed is returned before the next read: a conflict on the PR read above before the original
      # is read, and a refused original before the forward's checks and diff. A failed read after a confirmed refusal used
      # to exit 2, whose clean cleanup keeps an approval on the live target, where the refusal withdraws it. With no refusal
      # established every read stays mandatory (review on #1558, round 28).
      conflict = ReleaseApproval.forward_conflict(facts)
      return conflict if conflict.any?

      original_number = ReleaseApproval.original_number(facts[:head_ref])
      original, original_patch = original_number ? original_judgement(original_number) : [nil, ""]
      refused = original_number ? ReleaseApproval.original_refusals(original, original_number) : []
      return refused if refused.any?

      # The forward's checks before its diff: a red or unfinished check is a confirmed refusal, so a diff that cannot be
      # read does not turn it into an unjudged run. With green checks the diff stays mandatory (review on #1558, round 29).
      checks = head_checks(sha)
      reason = ReleaseApproval.checks_green?(checks)
      return [reason] if reason

      ReleaseApproval.forward_refusals(
        pr: facts, original: original, checks: checks, release_app_slug: slug,
        forward_patch: raw(compare_path(facts[:base_sha], sha)), original_patch: original_patch
      )
    end

    def owner
      @repo.split("/", 2).first
    end

    def compare_path(base_sha, sha)
      "repos/#{@repo}/compare/#{base_sha}...#{sha}"
    end

    # The facts a rule judges, on the head sha being judged. The change is the comparison of the PR's base commit with
    # that sha, so its files and its diff come from the same pinned commits, never from the PR's live file listing or
    # from a head that moved since (H1 -> H2 -> H1). The compare endpoint lists at most COMPARE_FILE_CAP files, so a
    # listing that reaches it is marked incomplete and refused. A rename lists its old path too. mergeable is nil until
    # GitHub has computed it.
    def pr_facts(number, pr, sha)
      own = pr_own_facts(number, pr)
      base_sha = own[:base_sha]

      compare = api(compare_path(base_sha, sha))
      entries = Array(compare["files"])
      files = entries.flat_map { |f| [f["filename"], f["previous_filename"]].compact }
      # The commits beyond the base commit: the count the forward rule needs (exactly one). The compare reports it whole, where
      # its commit list is capped; a missing count is nil and is refused.
      commit_count = compare["total_commits"]
      # The committer of the judged commit itself (the forward rule needs the release App's): the listed commit with this sha.
      listed = Array(compare["commits"]).find { |c| c["sha"] == sha }
      committer = listed && { login: listed.dig("committer", "login"), type: listed.dig("committer", "type"),
                              id: listed.dig("committer", "id"), email: listed.dig("commit", "committer", "email") }
      # Its parents, from the same listed commit (the forward rule needs exactly one); nil when it is not listed.
      parent_count = listed && listed["parents"].is_a?(Array) ? listed["parents"].size : nil
      own.merge(files: files, incomplete: entries.size >= ReleaseApproval::COMPARE_FILE_CAP,
                commit_count: commit_count.is_a?(Integer) ? commit_count : nil, committer: committer, parent_count: parent_count)
    end

    # The facts the PR object itself gives, with no further read: what back_merge_shape and forward_shape judge before
    # the comparison is read (review on #1558, round 29).
    def pr_own_facts(number, pr)
      base_sha = pr.dig("base", "sha").to_s
      raise "the base commit of ##{number} could not be read" unless base_sha.match?(/\A\h{40}\z/)

      { number: number, head_ref: pr.dig("head", "ref"), base_ref: pr.dig("base", "ref"), base_sha: base_sha,
        author: pr.dig("user", "login").to_s, draft: pr["draft"] == true, mergeable: pr["mergeable"], merged: !pr["merged_at"].nil? }
    end

    # The original fix, judged from its merge commit: the change is its merge against the merge's first parent, both
    # pinned by SHA (the merge commit of a merged PR does not move). Its reviews give the standing approval the forward
    # rule needs. An unmerged original has no change, so it is refused by the rule, not here. Its metadata and reviews are
    # judged first (original_refusals): the merge's parent and diff are read only for an original that qualifies, so a
    # refused original is refused even when its diff cannot be read, and a failed read of a qualifying one still fails the
    # run (review on #1558, round 27).
    def original_judgement(number)
      pr = api("repos/#{@repo}/pulls/#{number}")
      merge = pr["merge_commit_sha"].to_s
      merged = !pr["merged_at"].nil?
      bot = ReleaseApproval.bot_author?(pr.dig("user", "login"), pr.dig("user", "type"))
      original = { number: number, base_ref: pr.dig("base", "ref"), merged: merged, bot: bot }
      # Its metadata before its reviews: an original that did not merge into a release or hotfix branch, or that a bot
      # opened, is refused whatever its reviews say, so a failed review read cannot turn that refusal into an unjudged
      # run. An original that passes still needs readable reviews (review on #1558, round 29).
      return [original, ""] if ReleaseApproval.original_metadata_refusals(original, number).any?

      reviews = api("repos/#{@repo}/pulls/#{number}/reviews", list: true)
      trusted, other = ReleaseApproval.standing_approvals(reviews, owner: owner, author: pr.dig("user", "login"))
      original = original.merge(trusted: trusted, other: other)
      return [original, ""] if ReleaseApproval.original_refusals(original, number).any?

      patch = ""
      if merge.match?(/\A\h{40}\z/)
        parent = api("repos/#{@repo}/commits/#{merge}").dig("parents", 0, "sha").to_s
        raise "the parent of the merge of ##{number} could not be read" unless parent.match?(/\A\h{40}\z/)

        patch = raw(compare_path(parent, merge))
      end
      [original, patch]
    end

    # Every page of the check runs on the head: the endpoint returns 30 by default.
    def head_checks(sha)
      pages = api("repos/#{@repo}/commits/#{sha}/check-runs?per_page=100", list: true)
      pages.flat_map { |page| page.fetch("check_runs", []) }.map do |run|
        { name: run["name"], status: run["status"], conclusion: run["conclusion"] }
      end
    end

    # The commits of the head being judged, read from immutable SHAs only: the range from the base commit this read
    # saw to expected_sha. The PR's commit listing and branch names are live views that a force-push can move
    # between two reads, so a commit from another head could join this set (H1 -> H2 -> H1). A range that the API
    # truncates (it lists at most 250 commits) is refused as incomplete, not judged on its first 250.
    def commit_set(pr, expected_sha, reasons)
      base_sha = pr.dig("base", "sha").to_s
      if base_sha.empty?
        reasons << "the base commit is not known"
        return []
      end

      range = api("repos/#{@repo}/compare/#{base_sha}...#{expected_sha}")
      listed = Array(range["commits"])
      total = range["total_commits"]
      unless total.is_a?(Integer) && listed.size == total
        reasons << "the commit set is incomplete: #{listed.size} of #{total.inspect} commits listed"
        return []
      end

      listed.map { |c| commit_facts(c) }
    end

    # One comment per empty forward, however often the workflow runs: the marker is what it looks for. A failed post
    # is raised, not ignored: the run fails and says so.
    # The notice names the commit it is about, and one notice is kept per commit: a later head is judged, and noticed, on its own.
    def comment_empty_forward(number, sha)
      comments = api("repos/#{@repo}/issues/#{number}/comments", list: true)
      return if comments.any? { |c| c["body"].to_s.include?(MARKER_EMPTY_FORWARD) && c["body"].to_s.include?(sha) }

      body = "#{MARKER_EMPTY_FORWARD}\nEmpty forward at commit #{sha}: the judged commit has no changes against the target branch. " \
             "If the cherry-pick conflicted instead, the conflict instructions on this PR say how to resolve it. It is not approved. " \
             "Close it only after confirming the fix is already on the target branch; it was not closed automatically."
      @runner.call(["api", "-X", "POST", "repos/#{@repo}/issues/#{number}/comments", "-f", "body=#{body}"])
    rescue StandardError
      raise CommentFailed, "the empty-forward comment on ##{number} could not be posted; nothing was approved, and a rerun posts it"
    end

    def raw(path)
      @runner.call(["api", "-H", "Accept: application/vnd.github.diff", path]).b
    end

    def commit_facts(raw)
      sha = raw.fetch("sha")
      author = raw.dig("author", "login").to_s
      # Every page of the file listing, followed to its end. The commit object itself carries only its first 300
      # files, so a bot commit read from it could hide a code file on a later page.
      entries = api("repos/#{@repo}/commits/#{sha}/files?per_page=100", list: true)
      # A rename lists its new path as filename and its old path as previous_filename: both count.
      files = entries.flat_map { |f| [f["filename"], f["previous_filename"]].compact }
      prs = api("repos/#{@repo}/commits/#{sha}/pulls", list: true).map { |p| pull_request_facts(p) }
      Commit.new(sha: sha, author: author, files: files, prs: prs, complete: entries.size < COMMIT_FILES_CAP)
    end

    def pull_request_facts(pr)
      reviews = api("repos/#{@repo}/pulls/#{pr.fetch('number')}/reviews", list: true)
      trusted, other = ReleaseApproval.standing_approvals(reviews, owner: owner, author: pr.dig("user", "login"))
      # A fix (an ordinary PR) counts any standing approval, bots included: the rule the base branch has always applied,
      # restored at the owner's decision (the narrowing to people was reverted). A forward keeps the strict rule (owner or
      # CodeRabbit, and no other approver). A forward's original is judged on its own, in original_judgement and
      # forward_refusals. A forward is the App's own (app_forward_pr?), not any PR whose branch has a forward's name.
      forward = ReleaseApproval.app_forward_pr?(head_ref: pr.dig("head", "ref"), head_repo: pr.dig("head", "repo", "full_name"),
                                                author: pr.dig("user", "login"), repo: @repo,
                                                release_app_slug: ENV["RELEASE_APP_SLUG"])
      approved = forward ? (trusted.positive? && other.zero?) : ReleaseApproval.approval_standing?(reviews)
      # The App's exception is read lazily (merged_fix?): an associated PR that never needs it is never read for it.
      PullRequest.new(number: pr["number"], base_ref: pr.dig("base", "ref"),
                      merged: !pr["merged_at"].nil?,
                      approved: approved,
                      app_forward: -> { app_forward_approved?(pr, reviews) })
    end

    # The narrow exception for a forward's own approval (#1558 round 3). A forward into release/* is approved by the
    # approver App, not by the owner or CodeRabbit, and the release rule must count that approval, or the release PR's
    # forward commits are refused and a person must judge a change the rules already passed. Nothing else is trusted:
    #   - the PR is the release App's forward/pr-N-to-release-X into release/X, and N's original stands as the
    #     owner's or CodeRabbit's fix (judged again below);
    #   - the approver's own last decisive review, by its exact login as a Bot, is an APPROVED one on the PR's head
    #     (a dismissal or a changes request after it voids it, and another bot's approval never counts);
    #   - the forward is judged again now against that head, with the forward rule: the review text is never the evidence.
    # APPROVER_LOGIN is the approver token's own identity (the workflow's app-slug), so no other bot is named.
    def app_forward_approved?(pr, reviews)
      approver = ENV["APPROVER_LOGIN"].to_s
      slug = ENV["RELEASE_APP_SLUG"]
      return false if approver.empty? || slug.to_s.empty?
      return false unless pr.dig("base", "ref").to_s.start_with?("release/")
      return false unless ReleaseApproval.app_forward_pr?(head_ref: pr.dig("head", "ref"), head_repo: pr.dig("head", "repo", "full_name"),
                                                          author: pr.dig("user", "login"), repo: @repo, release_app_slug: slug)

      head = pr.dig("head", "sha").to_s
      last = reviews.select { |r| r.dig("user", "login") == approver && ReleaseApproval::DECISIVE_REVIEWS.include?(r["state"]) }.last
      return false unless last && last["state"] == "APPROVED" && last["commit_id"] == head && last.dig("user", "type") == "Bot"

      # A merged forward was mergeable when it merged; GitHub may no longer report that, so it is not re-read.
      forward_judgement(pr.fetch("number"), pr.merge("mergeable" => true), slug, head).empty?
    end

    # Lists are paginated and slurped into one array of pages, then flattened; a
    # single object is fetched as it is. Parsing whole pages never splices text.
    # The gh call, read whole. A nonzero exit raises, so a reply that is not a complete answer is never used as one.
    # IO.popen sets $? when its block returns; the English alias $CHILD_STATUS is nil without the English library.
    def gh(args)
      out = IO.popen(["gh", *args], err: [:child, :out], &:read)
      raise "gh exited #{$?&.exitstatus}" unless $?&.success?

      out
    end

    def api(path, list: false)
      if list
        JSON.parse(@runner.call(["api", "--paginate", "--slurp", path])).flatten(1)
      else
        JSON.parse(@runner.call(["api", path]))
      end
    end
  end
end

if __FILE__ == $PROGRAM_NAME
  SHA_PATTERN = /\A\h{40}\z/
  command, number, expected = ARGV
  if command == "dismiss"
    # `dismiss PR JUDGED_HEAD JUDGED_BASE_SHA JUDGED_BASE_REF refused|clean`: see Cli#dismiss_approvals.
    judged_base = ARGV[3].to_s
    judged_ref = ARGV[4].to_s
    mode = ARGV[5]
    unless number&.match?(/\A\d+\z/) && expected&.match?(SHA_PATTERN) && judged_base.match?(SHA_PATTERN) &&
           ReleaseApproval.git_branch_name?(judged_ref) && %w[refused clean].include?(mode)
      warn "usage: release_approval.rb dismiss PR_NUMBER JUDGED_HEAD JUDGED_BASE_SHA JUDGED_BASE_REF refused|clean"
      exit 2
    end
    begin
      dismissed = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO"))
                                      .dismiss_approvals(number, approver: ENV.fetch("APPROVER_LOGIN"), judged_head: expected,
                                                         judged_base: judged_base, judged_ref: judged_ref,
                                                         refused: mode == "refused")
    rescue StandardError => e
      # The class only: a message can carry a URL or a response body.
      warn "could not dismiss the approvals on ##{number}: #{e.class}"
      exit 2
    end
    puts "dismissed #{dismissed.size} approval(s) on ##{number}"
    exit 0
  end
  if command == "owned"
    # `owned PR HEAD_SHA`: exit 0 when the back-merge workflow owns the PR (the judge and the cleanup both leave it alone),
    # 1 when it does not, 2 when that cannot be read. Read-only.
    unless number&.match?(/\A\d+\z/) && expected&.match?(SHA_PATTERN)
      warn "usage: release_approval.rb owned PR_NUMBER HEAD_SHA"
      exit 2
    end
    begin
      owned = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).owned_pr?(number, expected)
    rescue StandardError => e
      warn "could not read ##{number}: #{e.class}"
      exit 2
    end
    puts(owned ? "owned by the back-merge workflow" : "not owned by the back-merge workflow")
    exit(owned ? 0 : 1)
  end
  if command == "still"
    # `still PR HEAD BASE_REF BASE_SHA`: the approve step's last read, right before the approval. Exit 0 when the PR still
    # has that head and that base commit; 1 when only the head moved (the caller dismisses what the new head does not stand
    # behind); 3 when the base commit moved (the approvals that do not match the live target were dismissed first, and the
    # caller withholds its own approval); 4 when the PR is closed or a draft now (nothing is approved, whatever its SHAs
    # say; a draft whose base commit moved has the approvals that do not match the live target dismissed first); 2 when it
    # cannot be read or dismissed.
    base_ref = ARGV[3].to_s
    base_sha = ARGV[4].to_s
    unless number&.match?(/\A\d+\z/) && expected&.match?(SHA_PATTERN) && ReleaseApproval.git_branch_name?(base_ref) && base_sha.match?(SHA_PATTERN)
      warn "usage: release_approval.rb still PR_NUMBER HEAD_SHA BASE_REF BASE_SHA"
      exit 2
    end
    begin
      state = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).target_state(number, judged_head: expected, judged_base: base_sha, judged_ref: base_ref,
                                                                              approver: ENV.fetch("APPROVER_LOGIN"))
    rescue StandardError => e
      warn "could not read ##{number}: #{e.class}"
      exit 2
    end
    puts state
    exit({ current: 0, head_moved: 1, base_moved: 3, not_open: 4 }.fetch(state))
  end
  unless command == "check" && number && expected&.match?(SHA_PATTERN) && ReleaseApproval.git_branch_name?(ARGV[3]) && ARGV[4].to_s.match?(SHA_PATTERN)
    warn "usage: release_approval.rb check PR_NUMBER HEAD_SHA BASE_REF BASE_SHA | owned PR_NUMBER HEAD_SHA | still ... | dismiss ..."
    exit 2
  end
  begin
    ok = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).check(number, expected, expected_base: ARGV[3], expected_base_sha: ARGV[4])
  rescue ReleaseApproval::CommentFailed => e
    warn e.message
    exit 2
  rescue StandardError => e
    # The class only: a message can carry a URL or a response body.
    warn "could not judge ##{number}: #{e.class}"
    exit 2
  end
  if ok == :not_mine
    puts "not judged: the back-merge workflow owns this PR (scripts/release/back-merge.sh decide)"
    exit 3
  end
  if ok == :stale
    # The reason (a head or a base that moved) is on stderr.
    puts "stale target: the head or the base moved; nothing was judged on the live target, and nothing is refused"
    exit 5
  end
  if ok == :pending
    # Not a refusal: the caller dismisses nothing for it, and the judgement is made again on a rerun of the PR's checks.
    puts "pending: GitHub has not computed whether the PR merges cleanly; nothing was approved or refused"
    exit 6
  end
  puts(ok ? "approvable" : "not approvable: a person judges the refused commits")
  exit(ok ? 0 : 1)
end
