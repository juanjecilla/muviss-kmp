# The approval rule for a release PR into main (#1521, ADR 0030). A release PR may
# be approved by the approver App only when every commit on it is one of three things:
#
#   - a fix that was merged into the release branch through an approved PR (the
#     commit is that PR's squash or merge commit, and the PR's base is the branch);
#   - a commit a release branch was cut from develop with: it is on develop, as the merge of an approved PR into develop
#     (#1990). Never on a hotfix branch, which is cut from main;
#   - a bot commit of the release train: authored by the release App or
#     github-actions, touching only release notes and the changelog, and nothing else.
#
# And the head must be green: every check on it has finished and passed, at least one ran, and every commit status on it is
# success.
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
#     exit 6: pending, GitHub had still not computed whether the PR merges cleanly on the final read of the same target
#       (or had not merged a back-merge with the current develop, #1625),
#       and nothing else refused it: nothing is approved or refused (the caller dismisses nothing for it; a rerun of the
#       PR's checks judges it again).
#     exit 7: a draft, and nothing the PR object shows refuses it: a lifecycle state, not a verdict, so nothing was judged,
#       approved or refused (the caller dismisses clean, keeping an approval the live target stands behind; a rerun of the
#       PR's checks once it is ready judges it). A draft that the PR object also refuses (a conflict, a wrong target)
#       exits 1 (review on #1558, round 32).
#     exit 8: a forward refused only for its change, by this script's patch comparison (a binary change, other lines around an
#       edit), or only because a check or a commit status has not finished. The original's approval stands and nothing on the
#       head is red, so the caller's cleanup keeps forward-auto.yml's tree-verified approval, and no other (dismiss ... refused-keep-verified, #1626).
#   ruby fastlane/release_approval.rb red HEAD_SHA
#     exit 0: no check or commit status on HEAD_SHA is red; exit 1: one is, named on stdout; exit 2: it could not be read.
#     forward-auto.yml asks it, so it never approves a head this script's cleanup would dismiss for (#1971).
#
# Back-merges into develop and forward PRs are judged by their own rules, on the same pinned head.
#
# Needs GH_REPO and GH_TOKEN for gh. The workflow (release-pr-approve.yml) mints the approver App's token and
# approves the PR's head SHA only when this says so.
require "json"
require "open3"
# Set is autoloaded only from Ruby 3.2; the Gemfile allows 3.1, where to_set is a NoMethodError (a crash, not a verdict).
require "set"
require_relative "release_merge"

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
      # The hashes release-notes.sh keeps of what it wrote, in the same commit as the notes (#1991).
      %r{\Afastlane/release-notes/v#{v}/\.generated\z},
      %r{\Adocs/changelog/#{v}\.md\z},
      %r{\ACHANGELOG\.md\z},
    ]
  end
  module_function :notes_paths

  # files: every path the commit touches, including the source of a rename (both paths, so a move out of the
  # allowed set is seen).
  # complete: false when GitHub's commit file listing reached its cap (COMMIT_FILES_CAP), so the list cannot be known
  # to be whole. Such a commit is refused whatever it changes: a file past the cap is never seen.
  # on_develop is a lambda that answers whether this commit is on develop, or nil (then it is not). It is called only for a
  # commit that is the merge of a PR into develop, and its read may fail (develop_merge?).
  # app_pushed is a lambda that answers whether the release App pushed this commit to the branch (app_pushed?), or nil (then
  # it did not). It is called only for a bot commit that changes notes alone, and its read may fail.
  Commit = Struct.new(:sha, :author, :files, :prs, :complete, :on_develop, :app_pushed, keyword_init: true)
  COMMIT_FILES_CAP = 3000
  # app_forward is a lambda that answers the App's forward exception for this PR, or nil. It is called only when the PR is
  # merged into the branch being judged (or made a commit of develop, develop_merge?) and is not approved on its own, and its read may fail (see merged_fix?).
  # merge_sha is the commit GitHub merged the PR as.
  PullRequest = Struct.new(:number, :base_ref, :merged, :approved, :app_forward, :merge_sha, keyword_init: true)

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
  # A draft is a lifecycle state, never a policy refusal on its own: each shape names it last, only when nothing else on the
  # PR object refuses the PR, and Cli#check turns it into :draft (exit 7), whose cleanup is the clean one (review on #1558,
  # round 32).
  DRAFT = "the PR is a draft".freeze
  # A refusal that leaves forward-auto.yml's tree-verified approval standing (owner decision, #1626): the patch comparison
  # refused the change, which the tree rule (forward-approve.sh) can disagree with, or a check has not finished. It reads as
  # any other reason; its class tells Cli#check that nothing else was refused.
  class KeepsVerified < String; end
  # The notes paths of each version, as forward-fix.sh's notes_version reads them (the capture is the version).
  NOTES_VERSION = [
    %r{\Afastlane/release-notes/v([^/]+)/},
    # A top-level changelog only: forward-fix.sh resets docs/changelog/*.md, and a nested file (docs/changelog/archive/...)
    # is not another version's notes, so it stays in the expected patch.
    %r{\Adocs/changelog/([^/]+)\.md\z},
  ].freeze

  module_function

  # --- The read order: one rule for every judge (review on #1558, rounds 28, 29 and 30) ------------------------------
  #
  # A failed read exits 2, and the workflow's cleanup for it is clean: an approval that matches the live target is kept.
  # A refusal exits 1, and its cleanup withdraws that approval. So a refusal that the data already read decides is
  # returned BEFORE the next read that can fail: that read cannot change it, and its failure must not turn the refusal
  # into an unjudged run. When nothing refuses yet, every read stays mandatory, and its failure still fails the run.
  #
  # Each judge is a list of stages run by first_refusal: a stage may read, then judges only what has been read by then,
  # and the first stage that refuses ends the judgement. The order of the stages is the order of the reads:
  #
  #   release PR (Cli#release_reasons)    the PR object (a release PR into main)
  #                                       -> the commit range (complete)
  #                                       -> each commit, judged on its own (judge_all: a refused commit is reported even
  #                                          when another commit cannot be read): its files (the listing is complete), for a
  #                                          bot commit of notes alone who pushed it (#1587), its
  #                                          associated PRs (association_refusal), for the merge of a PR into develop whether it
  #                                          is on develop (read once for the range, #1990), the reviews of those merged into the
  #                                          branch (an approval, or the App's forward exception, which judges that
  #                                          forward in this same order), then the other PRs' reviews (still read for a
  #                                          commit nothing refused, round 12)
  #                                       -> the head's checks -> its commit statuses
  #   back-merge (Cli#back_merge_reasons) the PR object (back_merge_shape, the conflict included)
  #                                       -> the pinned comparison (back_merge_policy) -> the head's checks -> its commit statuses
  #                                       -> a pending mergeability, then, after the final read of the PR and only when nothing
  #                                          refused it, the merge's own file list (Cli#merge_result)
  #   sync (Cli#sync_reasons)             the PR object (sync_shape, the conflict included)
  #                                       -> the recomputation from git (sync_verdict) -> the head's checks -> its commit statuses
  #                                       -> a pending mergeability, last
  #   forward (Cli#forward_judgement)     the PR object (forward_shape, the conflict included)
  #                                       -> the pinned comparison (forward_eligibility)
  #                                       -> who pushed the head (app_pushed?, #1624)
  #                                       -> the original's PR object (original_metadata_refusals)
  #                                       -> its reviews (original_refusals) -> the forward's checks (a red one) -> its commit statuses
  #                                          (a red one) -> an unfinished check or status
  #                                       -> the original's merge and patch (original_change_refusals)
  #                                       -> the forward's diff (forward_change_refusals)
  #                                       -> the file the original renames out of another version's notes, on both trees
  #                                          (destination_refusals; read only for such an original)
  #                                       -> a pending mergeability, last
  #
  # A draft is checked last on the PR object, after its branch, author, target and a confirmed conflict, and stops the
  # judgement there: nothing past the PR object is read for it. A draft that nothing else refuses is :draft (exit 7), no
  # refusal; one the PR object refuses too is refused for that reason (review on #1558, round 32).
  #
  # Cli#check makes two more reads that stay mandatory whatever the judge decided: before it, the back-merge ownership read,
  # which makes the PR :not_mine (never judged, never refused); after it, the final read of the PR, which turns any verdict
  # into :stale when the base moved. The empty-forward notice is posted after that read, only when it reports the PR open and
  # not a draft (a closed or draft PR gets none, the refusal is unchanged), and a failed post exits 2:
  # an empty forward is never approvable, so no approval of the App matches its head and base, and the clean cleanup has
  # nothing of it to keep. The pure rules (refusals, back_merge_refusals, sync_refusals, forward_refusals) run the same stages on facts
  # already in hand.

  # Runs the stages in order and returns the first refusal; [] when none refuses. A stage is a lambda returning a list of
  # reasons. A stage after a refusing one is never called, so its reads are never made.
  def first_refusal(*stages)
    stages.each do |stage|
      refused = stage.call
      return refused if refused.any?
    end
    []
  end

  # Judges every item on its own: the block returns [sha, reason or nil] and may raise when a read fails. The refusals
  # established are returned even when another item could not be read, since one refused commit refuses the PR whatever
  # that read would say; the first read error is raised only when nothing was refused (review on #1558, round 30).
  def judge_all(items)
    refused = []
    unreadable = nil
    items.each do |item|
      sha, reason = yield(item)
      refused << { sha: sha, reason: reason } if reason
    rescue StandardError => e
      unreadable ||= e
    end
    raise unreadable if refused.empty? && unreadable

    refused
  end

  # commits: [Commit] in PR order. branch: "release/X.Y.Z". release_app_slug: the release
  # App's slug (its login is slug + "[bot]"), or nil.
  # Returns [] when the PR may be approved, else a list of {sha:, reason:} refusals. A commit whose App forward cannot be
  # read does not hide another commit's refusal (judge_all).
  def refusals(commits:, branch:, release_app_slug: nil)
    return [{ sha: nil, reason: "the PR has no commits" }] if commits.empty?

    judge_all(commits) { |commit| [commit.sha, refusal_for(commit, branch: branch, release_app_slug: release_app_slug)] }
  end

  def approvable?(commits:, branch:, release_app_slug: nil)
    refusals(commits: commits, branch: branch, release_app_slug: release_app_slug).empty?
  end

  def refusal_for(commit, branch:, release_app_slug:)
    listing = listing_refusal(commit)
    return listing if listing
    # A bot notes commit qualifies on its own files, so it is accepted before the App's forward exception is read: that read
    # (the forward's original, compare and diff) cannot turn a commit the notes rule accepts into a failed judgement (review
    # on #1558, round 11). Cli#commit_judgement applies the same rule before it reads the commit's associated PRs and their
    # reviews, so a failed read there cannot fail such a commit either (#1623). A bot commit that changes anything else
    # still needs an approved PR below, and a failed read for it still fails closed.
    return nil if notes_commit?(commit, branch, release_app_slug)

    association = association_refusal(commit, branch: branch, release_app_slug: release_app_slug)
    return association if association
    # An approved fix merged into the branch is judged as a fix, even when the release App made the merge commit (a
    # forward the approver accepted and the release App merged): the bot rule below is for commits with no approved PR.
    return nil if merged_fix?(commit, branch)
    return bot_refusal(commit, branch) if bot?(commit.author, release_app_slug)

    "the fix PR into #{commit.prs.any? { |pr| pr.base_ref == branch && pr.merged } ? branch : 'develop'} has no approval"
  end

  # A commit's first stage: its file listing. An incomplete one refuses the commit before its PRs are read.
  def listing_refusal(commit)
    return nil unless commit.complete == false

    "the file list of this commit is incomplete (GitHub lists at most #{COMMIT_FILES_CAP} files); a person judges it"
  end

  # A bot commit that changes the release notes of its branch and nothing else: approvable on its files alone.
  def notes_commit?(commit, branch, release_app_slug)
    bot?(commit.author, release_app_slug) && bot_refusal(commit, branch).nil?
  end

  # A commit's second stage: its associated PRs, by their base and merge state alone. A commit with no PR merged into the
  # branch is refused before any review is read, since no review can make it a merged fix (review on #1558, round 30).
  # nil when one did merge into the branch (its reviews decide), or for a notes-only bot commit.
  def association_refusal(commit, branch:, release_app_slug:)
    return nil if notes_commit?(commit, branch, release_app_slug)
    return nil if commit.prs.any? { |pr| pr.base_ref == branch && pr.merged }
    if commit.prs.any? { |pr| develop_merge?(pr, commit.sha, branch) }
      return commit.on_develop&.call ? nil : "the PR for this commit merged into develop, but the commit is not on develop"
    end
    return bot_refusal(commit, branch) if bot?(commit.author, release_app_slug)

    commit.prs.empty? ? "no merged PR into #{branch} for this commit" : "the PR for this commit did not merge into #{branch}"
  end

  # Whether pr is the PR into develop that made this commit (its squash or merge commit), for a release branch (owner
  # decision of 2026-12-26, #1990). A release branch is cut from develop, so it carries the commits develop had by then. Each
  # was reviewed there, and counts like a fix merged into the branch when it is on develop (Commit#on_develop) and its PR
  # was approved. Another commit of the same PR does not: only the merge is what develop took. A hotfix branch is cut from
  # main, so develop's commits are not its own.
  def develop_merge?(pr, sha, branch)
    branch.start_with?("release/") && pr.base_ref == "develop" && pr.merged && !sha.nil? && pr.merge_sha == sha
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
    return "bot commit changes #{other.first}, which is not release notes" if other.any?

    # A commit names its author itself, so the login proves nothing alone: GitHub's record of the push does (#1587).
    commit.app_pushed&.call ? nil : "the release App did not push this bot commit to #{branch}"
  end

  # Whether the release App pushed sha to branch, from the branch's activity, oldest first (GitHub's own record of who pushed,
  # which no commit can set; owner decision of 2026-12-26, #1587 and #1624). The first event that brought the sha decides, so a
  # person who restores a merged branch later does not void it, and a commit a person pushed first is never the App's.
  # The record names only the tip of each push. A bot commit below the tip is therefore refused, whoever pushed it: the train
  # pushes its commits one at a time. A person's commit below a tip the App pushed gains nothing from that tip either.
  def app_pushed?(events, sha, branch, release_app_slug)
    first = events.find { |event| event["after"] == sha && event["ref"] == "refs/heads/#{branch}" }
    !first.nil? && %w[push force_push branch_creation].include?(first["activity_type"]) &&
      first.dig("actor", "type") == "Bot" && app_author?(first.dig("actor", "login"), release_app_slug)
  end

  # Whether an associated PR is an approved fix into the branch, or into develop before the branch took it.
  # Each associated PR is answered on its own: an App forward
  # reads its original, compare and diff, and such a read can fail. A failed read never decides the commit by itself. Every
  # such PR is tried, in order, and the first that qualifies ends it, so the verdict does not depend on
  # which association the API listed first (review on #1558, round 10). The read's error is raised only when nothing
  # qualifies, so the judgement fails closed rather than refusing on a read it could not make.
  def merged_fix?(commit, branch)
    unreadable = nil
    commit.prs.each do |pr|
      from_develop = develop_merge?(pr, commit.sha, branch)
      next unless from_develop || (pr.base_ref == branch && pr.merged)

      begin
        next if from_develop && !commit.on_develop&.call
        return true if pr.approved || pr.app_forward&.call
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

  # A rename or copy that moves notes of this version, or code, into another version's notes on a release line. The
  # producer resets only the other version's side, so what is left of it (a deletion) is not what the patch shows, and the
  # forward cannot be compared line for line. Refused, not guessed. A rename whose sides are all other versions' notes is
  # dropped whole, as drop_other_notes does; the other direction is compared by content (kept_destinations, #1593).
  def cross_version_rename?(patch, target)
    renames_across(patch, target).any? { |_from, _to, from_other, to_other| to_other && !from_other }
  end

  # The destinations, as bytes, of the original's renames and copies from another version's notes into this version's, or
  # into code. The producer keeps the destination and puts the source back, so the forward has the destination as a file of
  # its own, where the original has a rename whose text may carry none of its content. Those are judged by their tree entry
  # (destination_refusals, #1593), and everything else line for line.
  def kept_destinations(patch, target)
    renames_across(patch, target).filter_map { |_from, to, from_other, to_other| to if from_other && !to_other }
  end

  # [from, to, from is another version's note, to is one] for each rename or copy, on a release line; develop keeps every note.
  def renames_across(patch, target)
    return [] unless target.to_s.start_with?("release/")

    want = target.to_s.delete_prefix("release/")
    other = ->(path) { !(version = notes_version(path)).nil? && version != want.b }
    patch.to_s.b.split(/(?=^diff --git )/).filter_map do |block|
      next unless block.lines.any? { |line| line.start_with?("rename from ", "copy from ") }

      from, to = block_paths(block)
      [from, to, other.call(from), other.call(to)]
    end
  end

  # patch without the blocks that change only these paths. A block that names another path too (the forward renamed the
  # source instead of keeping it) stays, so it is still a difference.
  def drop_files(patch, paths)
    return patch.to_s if paths.empty?

    patch.to_s.b.split(/(?=^diff --git )/).reject { |block| block_paths(block).uniq.then { |named| named.size == 1 && paths.include?(named.first) } }.join
  end

  # A binary change is named by its "Binary files" or "GIT binary patch" line, which carries no content identity on a
  # comparison against another base. Two different images would then read the same, so a binary change is never
  # judged the same as another.
  def binary_change?(patch)
    patch.to_s.each_line.any? { |line| line.start_with?("Binary files ", "GIT binary patch") }
  end

  # Every check run on the head is complete and passing (success, neutral or skipped), and at least one ran. The
  # approval workflow's own run is not counted. A red one is named first: an unfinished check must not hide it.
  def checks_green?(checks)
    red_check(checks) || unfinished_check(checks)
  end

  def red_check(checks)
    red = judged_checks(checks).find { |c| c[:status].to_s == "completed" && NOT_GREEN.include?(c[:conclusion].to_s) && !c[:never_started] }
    red && "check #{red[:name]} is #{red[:conclusion]}"
  end

  # Neither green nor red. A job GitHub cancelled before it got a runner ran nothing, so it says nothing about the head: it
  # still holds the approval, as a check that has not finished does (Cli#never_started?).
  def unfinished_check(checks)
    runs = judged_checks(checks)
    return "no checks have run on the head" if runs.empty?

    waiting = runs.find { |c| c[:status].to_s != "completed" }
    return "check #{waiting[:name]} has not finished" if waiting

    never = runs.find { |c| c[:never_started] }
    never && "check #{never[:name]} was cancelled before it got a runner"
  end

  def judged_checks(checks)
    checks.reject { |c| OWN_CHECKS.include?(c[:name]) }
  end

  # The commit statuses on the head, the other way GitHub reports a result (#1586): each context must be success. A head with
  # no contexts passes, since most have none; the combined state is not read, because GitHub calls that head "pending".
  # Statuses never stand in for the check runs, of which at least one must have run (checks_green?).
  def status_refusals(statuses)
    [red_status(statuses) || unfinished_status(statuses)].compact
  end

  # Any state but success and pending, one this rule does not know included.
  def red_status(statuses)
    red = statuses.find { |status| !%w[success pending].include?(status[:state].to_s) }
    red && "commit status #{red[:context]} is #{red[:state].to_s.empty? ? 'unknown' : red[:state]}"
  end

  def unfinished_status(statuses)
    waiting = statuses.find { |status| status[:state].to_s == "pending" }
    waiting && "commit status #{waiting[:context]} is pending"
  end

  # The forward judge's last stage on the checks: nothing on the head is red by now, but something has not finished.
  def unfinished_refusals(checks, statuses)
    [unfinished_check(checks) || unfinished_status(statuses)].compact.map { |reason| KeepsVerified.new(reason) }
  end

  # --- Back-merges and forward PRs into develop (and release/*) -----------------------------------
  #
  # Both are judged on what the merge would introduce: the comparison of the PR's base commit with the judged head
  # (its files, and its diff for a forward), both read by SHA. Neither trusts a title, a body or a commit message, and
  # neither reads the PR's live file listing, which a push can move between two reads.

  BACK_MERGE_HEAD = %r{\Aback-merge/v(\d+\.\d+\.\d+)\z}
  SYNC_HEAD = %r{\Async/main-into-release-(\d+\.\d+\.\d+)\z}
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
  # forward branch can record it. That the App made it is read apart, from who pushed the head (app_pushed?, #1624); the
  # forwards are unsigned, so there is no signature to require.
  def app_committed?(committer, release_app_slug)
    return false unless committer && app_author?(committer[:login], release_app_slug) && committer[:type] == "Bot"
    return false unless committer[:id].is_a?(Integer)

    committer[:email] == "#{committer[:id]}+#{release_app_slug}#{BOT_APP_SUFFIX}@users.noreply.github.com"
  end

  # A back-merge into develop (back-merge/vX.Y.Z), opened by the release App. Approvable when it touches only the
  # release notes of its own version and nothing else, is not a draft, merges cleanly, and its checks are green.
  # Returns the reasons it is refused; [] means approvable.
  def back_merge_refusals(pr:, checks:, statuses: [], release_app_slug: nil)
    # Cli#back_merge_reasons's stages, in the same order (the read order above).
    first_refusal(
      -> { back_merge_policy(pr, release_app_slug: release_app_slug) },
      -> { green_refusals(checks) },
      -> { status_refusals(statuses) },
      -> { pending_refusals(pr) }
    )
  end

  # The back-merge checks that need only the PR object, no comparison: the judge runs them before it reads the
  # comparison, so a failed read cannot turn one of these refusals into an unjudged run (review on #1558, round 29).
  def back_merge_shape(pr, release_app_slug: nil)
    head = pr[:head_ref].to_s
    return ["not a back-merge branch (#{head})"] unless head.match?(BACK_MERGE_HEAD)
    return ["not into develop (#{pr[:base_ref]})"] unless pr[:base_ref] == "develop"
    return ["not opened by the release App"] unless app_author?(pr[:author], release_app_slug)
    return ["the PR conflicts with develop"] if pr[:mergeable] == false

    # Last: a draft is the verdict only when nothing above refuses the PR (DRAFT).
    pr[:draft] ? [DRAFT] : []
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
    other = not_notes(pr[:files], version)
    other ? ["the back-merge changes #{other}, which is not release notes for #{version}"] : []
  end

  # The same allow-list on what the merge itself changes in develop (Cli#merge_result, #1625). The listing above is what the
  # head changed since the merge base, so it cannot show a file that develop has renamed since: git applies the edit to the
  # new path. The merge can change fewer files than the head did, or none; that refuses nothing.
  # Back-merges only: a forward has no path allow-list, and git following a rename on its target is still the same fix.
  def merge_result_refusals(files, incomplete, version)
    return [INCOMPLETE_LISTING] if incomplete

    other = not_notes(files, version)
    other ? ["merged into develop, the back-merge changes #{other}, which is not release notes for #{version}"] : []
  end

  # The first of files a back-merge of version may not change, or nil.
  def not_notes(files, version)
    allowed = notes_paths(version)
    files.find { |path| allowed.none? { |re| re.match?(path) } }
  end

  # Sync PRs (#c): head sync/main-into-release-X, into release/X, opened by the nightly check through the release App.
  # Approvable only when it is not a draft, its checks are green, and the merge recomputes exactly from its two
  # parents: the first is the release head the PR is based on (a release that has moved since is refused, and the
  # nightly opens a new PR), the second is an ancestor of main. `verify` is the recomputation (ReleaseMerge's
  # verify_sync, through the Cli); it returns nil when the merge is the one the parents give, else the reason.
  #
  # The stages in the read order ("The read order"): the PR object (sync_shape, a conflict included), the recomputation,
  # the head's checks, and a pending mergeability last. A pending mergeability is no refusal (PENDING_MERGEABILITY), and
  # Cli#check approves it once its final read says the PR merges cleanly, so it is never returned before the
  # recomputation and the checks have both had their say.
  def sync_refusals(pr:, sha:, base_sha:, checks:, statuses: [], release_app_slug: nil, verify:)
    first_refusal(
      -> { sync_shape(pr, release_app_slug: release_app_slug) },
      -> { verdict_refusals(verify.call(sha, base_sha)) },
      -> { green_refusals(checks) },
      -> { status_refusals(statuses) },
      -> { pending_refusals(pr) }
    )
  end

  # What the PR object alone decides for a sync PR: its branch, its base, its author, a draft and a known conflict.
  def sync_shape(pr, release_app_slug: nil)
    match = SYNC_HEAD.match(pr[:head_ref].to_s)
    return ["not a sync branch (#{pr[:head_ref]})"] unless match
    return ["not into release/#{match[1]} (#{pr[:base_ref]})"] unless pr[:base_ref] == "release/#{match[1]}"
    return ["not opened by the release App"] unless app_author?(pr[:author], release_app_slug)
    return ["the PR conflicts with its base"] if pr[:mergeable] == false

    # Last, as in the back-merge and forward shapes: a draft is the verdict only when nothing above refuses the PR (DRAFT),
    # and Cli#check turns it into :draft (exit 7), no refusal (review on #1558, round 32).
    pr[:draft] ? [DRAFT] : []
  end

  def verdict_refusals(reason)
    reason ? [reason] : []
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
    return ["the forward targets #{pr[:base_ref]}, which is neither develop nor a release branch"] unless forward_target?(pr[:base_ref])
    return ["the forward does not target its branch (#{pr[:base_ref]})"] unless match[2] == pr[:base_ref].tr("/", "-")

    # A confirmed conflict is on the PR object too, so it is refused before the comparison is read; an empty forward that
    # conflicts is refused as a conflict, with no notice (review on #1558, round 30).
    conflict = forward_conflict(pr)
    return conflict if conflict.any?

    # Last: a draft is the verdict only when nothing above refuses the PR (DRAFT).
    pr[:draft] ? [DRAFT] : []
  end

  # forward_judgement's stages on facts already in hand, in the same order (the read order above), so the verdict does not
  # depend on which caller asked.
  def forward_refusals(pr:, original:, forward_patch:, original_patch:, checks:, statuses: [], release_app_slug: nil, entries: {})
    number = original_number(pr[:head_ref])
    first_refusal(
      -> { forward_eligibility(pr, release_app_slug: release_app_slug) },
      -> { original_refusals(original, number) },
      -> { [red_check(checks)].compact },
      -> { [red_status(statuses)].compact },
      -> { unfinished_refusals(checks, statuses) },
      -> { original_change_refusals(original_patch, pr[:base_ref], number) },
      -> { forward_change_refusals(pr, forward_patch, original_patch) },
      -> { destination_refusals(kept_destinations(original_patch, pr[:base_ref]), entries) },
      -> { pending_refusals(pr) }
    )
  end

  def green_refusals(checks)
    reason = checks_green?(checks)
    reason ? [reason] : []
  end

  # Last: a pending mergeability is the verdict only when nothing else refuses the PR (PENDING_MERGEABILITY).
  def pending_refusals(pr)
    pr[:mergeable].nil? ? [PENDING_MERGEABILITY] : []
  end

  # What the original's patch decides alone, before the forward's diff is read (review on #1558, round 30). The original
  # is compared as it lands on the target: the other versions' notes are not part of the forward. A rename into another
  # version's notes cannot be compared; a binary change, or a change with no significant line, is never the same change
  # (same_change?). A rename out of them can be all the original does: its destination is then the whole change (#1593).
  def original_change_refusals(original_patch, target, number)
    return ["the original renames release notes across versions, which the forward's patch cannot be compared with: a person judges it"] \
      if cross_version_rename?(original_patch, target)

    change = drop_other_notes(original_patch, target)
    return [] if change.empty? && kept_destinations(original_patch, target).any?
    return ["the forward is not the same change as ##{number}"] if binary_change?(change) || changed_lines(change).values.none?(&:any?)

    []
  end

  # The forward's diff: it shows every file the pinned comparison lists, and makes the original's change.
  def forward_change_refusals(pr, forward_patch, original_patch)
    shown = diff_paths(forward_patch)
    missing = pr[:files].reject { |path| shown.include?(path.b) }
    return ["the diff does not show #{missing.first}, so it cannot be judged whole"] unless missing.empty?

    cut = cut_file(forward_patch, pr[:line_counts])
    return ["the diff does not show every changed line of #{cut}, so it cannot be judged whole"] if cut

    original_change = drop_other_notes(original_patch, pr[:base_ref])
    number = original_number(pr[:head_ref])
    # The destination of a rename out of another version's notes is judged by its content (destination_refusals, #1593).
    destinations = kept_destinations(original_patch, pr[:base_ref])
    forward_patch = drop_files(forward_patch, destinations)
    return [] if destinations.any? && forward_patch.empty? && original_change.empty?
    return ["the forward is not the same change as ##{number}"] unless same_edits?(forward_patch, original_change)
    return [] if same_change?(forward_patch, original_change)

    ["the forward makes the edits of ##{number}, but the unchanged lines around them differ, so their place is not confirmed: a person judges it"]
  end

  # The first file whose hunks do not add and remove as many lines as GitHub's file list says it changes, or nil: a diff cut
  # inside a file still names it, and would read as a shorter change (#1595). line_counts is { path => [added, removed] }
  # from the same pinned comparison. A listing without the numbers proves nothing, so its first file is named too. Only the
  # forward's diff is checked: an original's diff that was cut differs from a forward's whole one.
  def cut_file(patch, line_counts)
    shown = changed_lines(patch).transform_values { |lines| [lines.count { |l| l.start_with?("+") }, lines.count { |l| l.start_with?("-") }] }
    listed = line_counts.to_h.transform_keys(&:b)
    (shown.keys | listed.keys).find { |path| listed[path].nil? || listed[path] != shown[path] }
  end

  # Whether each destination of kept_destinations has, on the forward, the tree entry (mode, type and blob) it has on the
  # original's merge (#1593). entries is { path => [the original's entry, the forward's] }; a missing entry matches nothing.
  def destination_refusals(destinations, entries)
    other = destinations.find do |path|
      of_original, of_forward = entries[path]
      of_original.nil? || of_original != of_forward
    end
    other ? ["the forward's #{other.dup.force_encoding('UTF-8').scrub} is not the file the original renames to that path"] : []
  end

  # A confirmed conflict with the target, from the PR's own facts: the last of forward_shape, so it is refused before the
  # comparison, the original and the diff are read (review on #1558, rounds 28 and 30).
  def forward_conflict(pr)
    pr[:mergeable] == false ? ["the forward conflicts with #{pr[:base_ref]}"] : []
  end

  # The original's own checks, from its metadata and reviews alone. forward_judgement runs them before it reads the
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
  # forward_judgement runs them before it reads the original's reviews, which cannot change them (review on #1558,
  # round 29); an original that passes them still needs readable reviews.
  def original_metadata_refusals(original, number)
    return ["original ##{number} is not merged into a release or hotfix branch"] unless original_merged_fix?(original)
    return ["original ##{number} was opened by a bot, not a person"] if original[:bot]
    # A deleted account reads as no user: it could be a bot, or the approver of its own fix (#1590).
    return ["the author of original ##{number} is not known"] if original.key?(:author) && original[:author].to_s.empty?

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

  # Each file's hunks, as their edited AND unchanged lines. The @@ line is dropped (its numbers and heading move with the
  # base), and so is a "\ No newline" marker after an unchanged line, as in changed_lines.
  def hunks(patch)
    patch.to_s.b.split(/(?=^diff --git )/).select { |block| block.start_with?("diff --git ") }.to_h do |block|
      found = []
      block.lines.drop(1).each do |raw|
        line = raw.delete_suffix("\n")
        if line.start_with?("@@")
          found << []
        elsif found.any?
          found.last << line unless line.start_with?("\\") && !found.last.last.to_s.start_with?("+", "-")
        end
      end
      [block_paths(block).last || block.lines.first.to_s.chomp, found]
    end
  end

  # Two patches make the same change when they make the same edits in the same place. The place is the unchanged lines
  # around each hunk, line numbers ignored (owner decision on #1608): without them, a setting that a file repeats could be
  # changed in the wrong section and read the same. Two sections whose surrounding lines are identical too still read the
  # same; only the tree rule (forward-approve.sh) tells those apart.
  def same_change?(patch_a, patch_b)
    same_edits?(patch_a, patch_b) && hunks(patch_a) == hunks(patch_b)
  end

  # The same files, with the same significant lines in the same order, and the same file operations. An empty patch never
  # matches: it changes nothing.
  def same_edits?(patch_a, patch_b)
    a = changed_lines(patch_a)
    b = changed_lines(patch_b)
    !a.empty? && a.values.any?(&:any?) && a == b && !binary_change?(patch_a) && !binary_change?(patch_b)
  end

  # Raised when the empty-forward comment cannot be posted: the run fails, the forward stays unapproved, and a rerun
  # posts the comment (it is looked for by its marker).
  class CommentFailed < StandardError; end

  # A gh call that exited nonzero. transient names a failure a later read can recover from (a secondary rate limit, a 5xx
  # answer), else nil. The message carries the exit status only: gh's own text can hold a URL or a response body.
  class GhFailed < StandardError
    attr_reader :transient

    def initialize(status, stderr = "")
      @transient = case stderr
                   when /secondary rate limit/i, /\(HTTP 429\)/ then "a rate limit"
                   when /\(HTTP 5\d\d\)/ then "a server error"
                   end
      super("gh exited #{status.inspect}")
    end
  end

  # A read that kept failing on a transient error until its retries or the step's time for them ran out (#1584). The
  # message is fixed text, so it can be shown where other errors show their class only.
  class RetriesExhausted < StandardError
    def initialize(kind)
      super("GitHub kept answering a read with #{kind} and the retries ran out; nothing was approved. Rerun this job later")
    end
  end

  # The gh-backed facts for one PR, then the rule. Every API call is a read; the only write is the approval the
  # workflow makes after this returns 0, and the one comment on an empty forward.
  class Cli
    DISMISSAL_MESSAGE = "Dismissed by the release-approval rule (#1521): this approval is not for the PR's current head, " \
                        "or the rule no longer approves the PR."
    MARKER_EMPTY_FORWARD = "<!-- release-approval:empty-forward -->"
    FORWARD_SCRIPT = File.expand_path("../scripts/release/forward-approve.sh", __dir__).freeze
    BACK_MERGE_SCRIPT = File.expand_path("../scripts/release/back-merge.sh", __dir__).freeze

    # Seconds waited before each retry of a read that failed on a transient error (#1584), and before each new read of a
    # mergeability GitHub is still computing (#1542).
    READ_RETRY_DELAYS = [5, 20, 60].freeze
    MERGEABILITY_DELAYS = [5, 10, 20].freeze
    DISMISSAL_PASSES = 3
    # How long one process may still start a wait when the caller gives no deadline.
    DEFAULT_RETRY_SECONDS = 120

    # APPROVAL_RETRY_DEADLINE (epoch seconds) is one deadline for every process of the workflow's step: a PR takes several, and
    # a budget for each could outlast the job, which would then be killed before its cleanup and summary. No wait that would
    # end after it is started. sleeper is for the tests.
    def initialize(repo:, runner: nil, sleeper: nil, deadline: nil)
      @repo = repo
      @runner = runner || ->(args) { gh(args) }
      @sleeper = sleeper || ->(seconds) { sleep(seconds) }
      @deadline = deadline || Integer(ENV["APPROVAL_RETRY_DEADLINE"].to_s, 10, exception: false) || (Time.now.to_i + DEFAULT_RETRY_SECONDS)
    end

    # Judges the PR on expected_sha. Returns :stale, without judging, when the PR's head is not expected_sha, and again when
    # the head moved while its commits and checks were read and nothing refused the judged commit: only the head that was
    # judged is approved, and a head move alone is not a refusal of it.
    # Returns true (approvable), false (refused, with the reasons on stderr), :refused_keep_verified (a forward refused for its change
    # or an unfinished check alone, #1626), :stale (the head or the base is not the judged
    # one: nothing is refused), :pending (GitHub has still not computed its mergeability on the final read: nothing is
    # approved or refused), :draft (a draft that nothing on the PR object refuses: nothing is judged, approved or refused),
    # or :not_mine (the back-merge workflow owns it: nothing is judged, refused or dismissed).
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
                when ReleaseApproval::SYNC_HEAD then sync_reasons(number, pr, slug, expected_sha)
                when ReleaseApproval::FORWARD_HEAD then forward_judgement(number, pr, slug, expected_sha)
                else release_reasons(number, pr, slug, expected_sha)
                end
      # A pending mergeability is no policy reason (PENDING_MERGEABILITY): nothing else refused the judged commit.
      pending = reasons == [ReleaseApproval::PENDING_MERGEABILITY]
      after = api("repos/#{@repo}/pulls/#{number}")
      # A back-merge that nothing refused is judged on its merge too (below), which GitHub makes with the mergeability.
      back_merge = pr.dig("head", "ref").to_s[ReleaseApproval::BACK_MERGE_HEAD, 1]
      after = await_mergeability(number, pr, after) if pending || (back_merge && reasons.empty?)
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
      # A draft that nothing else refused is no policy reason either (DRAFT): a PR made a draft during the judgement and
      # ready again before the cleanup keeps the approval its live target stands behind (review on #1558, round 32).
      draft = reasons == [ReleaseApproval::DRAFT]
      # A head that moved with no policy reason against the judged commit is :stale too: a refusal would dismiss the approval
      # on that commit if the head came back to it before the cleanup (review on #1558, round 11). A policy refusal of the
      # judged commit stays a refusal, with the move named beside it.
      if moved != expected_sha && (reasons.empty? || pending || draft)
        warn "stale target: the head moved to #{moved} during the judgement; the run for that head judges it"
        return :stale
      end
      if draft
        warn "draft: the PR was a draft when it was read; nothing was judged, approved or refused"
        return :draft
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
      # Every way to an approval passes here, the pending mergeability resolved above included. A merge that cannot be judged
      # yet withholds the approval and refuses nothing, as a pending mergeability does.
      if back_merge && reasons.empty?
        reasons = merge_result(after, expected_sha, back_merge)
        unless reasons
          warn "pending: GitHub has not merged the PR with the current #{after.dig('base', 'ref')} yet, so what the merge changes is not known; nothing was approved or refused"
          return :pending
        end
      end
      reasons << "the head moved to #{moved} during the judgement" unless moved == expected_sha
      # The empty-forward notice is posted only now, after the final read: a head that moved during the judgement is not the
      # commit the notice would name, and that commit gets its own judgement. A PR the final read reports closed or a draft
      # gets no notice either: the workflow's last gate runs only after this returns, so it cannot hold a post made here
      # (review on #1558, round 31). The verdict is unchanged; only the notice is withheld.
      if reasons.include?(ReleaseApproval::EMPTY_FORWARD) && moved == expected_sha
        if after["state"] == "open" && after["draft"] != true
          comment_empty_forward(number, expected_sha)
        else
          warn "no empty-forward notice: the PR is #{after['state'] == 'open' ? 'a draft' : after['state']} on the final read"
        end
      end
      reasons.each { |reason| warn "refused: #{reason}" }
      return true if reasons.empty?

      reasons.all?(ReleaseApproval::KeepsVerified) ? :refused_keep_verified : false
    end

    # Reads the PR again, a bounded number of times, while GitHub has not computed its mergeability (#1542): nothing starts a run
    # when it has. The last read is the final read, so check's guards (a moved head, base or branch) judge that one. A PR
    # that moved, closed or became a draft is not waited for.
    def await_mergeability(number, judged, latest)
      target = ->(pr) { [pr.dig("head", "sha"), pr.dig("base", "sha"), pr.dig("base", "ref"), pr["state"], pr["draft"] == true] }
      MERGEABILITY_DELAYS.each do |delay|
        break unless latest["mergeable"].nil? && target.call(latest) == target.call(judged) && wait(delay)

        latest = api("repos/#{@repo}/pulls/#{number}")
      end
      latest
    end

    # What merging the PR changes in its base branch, judged by the back-merge's allow-list (#1625): the refusals, or nil when
    # GitHub's test merge (merge_commit_sha) is missing or is not the merge of sha into the branch as it is now. The branch is
    # read, not the PR's base.sha: GitHub updates that one only when the PR changes, so it is often behind the branch, and the
    # test merge is made on the branch.
    def merge_result(pr, sha, version)
      merge = pr["merge_commit_sha"].to_s
      return nil unless merge.match?(/\A\h{40}\z/)

      tip = api("repos/#{@repo}/git/ref/heads/#{pr.dig('base', 'ref')}").dig("object", "sha")
      return nil unless api("repos/#{@repo}/commits/#{merge}").fetch("parents").map { |parent| parent["sha"] } == [tip, sha]

      entries = Array(api(compare_path(tip, merge)).fetch("files"))
      ReleaseApproval.merge_result_refusals(changed_files(entries), entries.size >= ReleaseApproval::COMPARE_FILE_CAP, version)
    end

    # The base an approval was judged against: its commit AND its branch name (BASE_MARKER, written by the approve step).
    # The name is kept because a PR retargeted to another branch that points at the same commit is another target. An
    # approval written before the marker carried a name has no target, so it matches nothing and is judged again.
    BASE_MARKER = /<!-- release-approval: base=(\h{40}) ref=(\S+) -->/.freeze

    # The second marker forward-auto.yml writes after BASE_MARKER: it approved the forward because recomputing the original's
    # change gives the forward's tree (forward-approve.sh decide), a rule this judge's patch comparison does not repeat.
    TREE_VERIFIED_MARKER = "<!-- release-approval:tree-verified -->".freeze

    # Whether an approval is forward-auto.yml's own on a forward (owner decision on #1626). On any other head the marker
    # means nothing.
    def tree_verified_forward?(pr, review)
      pr.dig("head", "ref").to_s.match?(ReleaseApproval::FORWARD_HEAD) && review["body"].to_s.include?(TREE_VERIFIED_MARKER)
    end

    def approval_target(review)
      match = review["body"].to_s.match(BASE_MARKER)
      match && [match[1], match[2]]
    end

    # Dismisses the approver App's APPROVED reviews that do not stand behind the PR as it is now. One rule for every
    # caller: an approval is current only when its commit is the live head AND its recorded base is the live base commit.
    # A run refusing the judged target itself also dismisses the approval on that target, except forward-auto.yml's
    # tree-verified one when the refusal leaves it standing (keep_verified, KeepsVerified, #1626; not said means it does not). The reviews are listed first,
    # and the live target is read again before EACH dismissal, so an approval a successor made while this run works is
    # kept. A PR the back-merge workflow owns on that live read is left alone. An unreadable target raises, and a dismissal
    # that fails raises, so the caller fails.
    #
    # A push can land between the read of the live head and the decision to keep an approval of it, so the head is read again
    # after each pass, and one that moved gets another pass (#1597). The passes are bounded: a head that never settles raises,
    # and the job fails. A push after that last read is not seen here: the run for the new head removes the approval.
    def dismiss_approvals(number, **judged)
      dismissed = []
      DISMISSAL_PASSES.times do
        heads = []
        dismissed |= dismissal_pass(number, heads, **judged)
        return dismissed if heads.empty?

        live = api("repos/#{@repo}/pulls/#{number}")
        return dismissed if live["state"] == "closed" || heads.uniq == [live.dig("head", "sha")]
      end
      raise "the head of ##{number} moved during each of #{DISMISSAL_PASSES} dismissal passes"
    end

    # One pass over the approver's approvals. heads collects the live heads they were compared with.
    def dismissal_pass(number, heads, approver:, judged_head:, judged_base:, judged_ref:, refused:, keep_verified: false)
      reviews = api("repos/#{@repo}/pulls/#{number}/reviews", list: true)
      approvals = reviews.select { |review| review.dig("user", "login") == approver && review["state"] == "APPROVED" }
      dismissed = []
      approvals.each do |review|
        live = api("repos/#{@repo}/pulls/#{number}")
        # A PR that closed (a forward that merged) since the listing is left alone, as target_state leaves it: nothing is
        # dismissed on it, and its target is not validated (review on #1558, round 30). An open draft is cleaned up.
        return dismissed if live["state"] == "closed"

        live_head, live_base, live_ref = live_target_of(number, live)
        heads << live_head
        # The back-merge workflow owns the live PR: nothing here dismisses its approvals. Ownership is read on this same live
        # read, not taken from the run's earlier `owned` answer, which a retarget away and back can make stale (review on
        # #1558, round 11).
        next if owned_by_back_merge?(live, live_head)
        # Without RELEASE_APP_SLUG ownership cannot be read, so an untouched tagged back-merge may still be the back-merge
        # workflow's: its approval (on the live head, with no base marker) is kept, never dismissed (review on #1558, round 14).
        next if review["commit_id"] == live_head && approval_target(review).nil? && ownership_unknown?(live, live_head)

        # A refusal dismisses the approval on the judged target only when that target is still the live one, branch name
        # included: a refusal for another branch at the same commit must not dismiss a review that stands for this one. A PR
        # that is a draft on this read keeps the approval its live target stands behind, as target_state's clean dismissal
        # keeps it (review on #1558, round 30). A draft alone is no refusal (it exits 7, round 32); this covers a PR refused
        # for another reason that is a draft when the cleanup reads it.
        own_refusal = refused && live["draft"] != true && judged_head == live_head && judged_base == live_base && judged_ref == live_ref
        # forward-auto.yml's tree-verified approval of a forward outlives this judge's refusal of that same target when only
        # the change was refused or a check has not finished (KeepsVerified), so the two workflows do not undo each other. An
        # original whose approval was withdrawn, a red check, any other refusal, a push and a retarget still dismiss it (owner decision of 2026-12-25, #1626).
        current = review["commit_id"] == live_head && approval_target(review) == [live_base, live_ref]
        next if current && (!own_refusal || (keep_verified && tree_verified_forward?(live, review)))

        dismissed << review.fetch("id") if dismiss_review(number, review.fetch("id"))
      end
      dismissed
    end

    # Dismisses one review. True when this call dismissed it, false when it was dismissed already: runs for different heads are
    # not serialised, so two can dismiss one stale approval at once and GitHub refuses the second (#1585). Only a review that
    # reads DISMISSED after the failure is a no-op; every other failure, a failed re-read included, still raises.
    def dismiss_review(number, id)
      @runner.call(["api", "-X", "PUT", "-f", "message=#{DISMISSAL_MESSAGE}",
                    "repos/#{@repo}/pulls/#{number}/reviews/#{id}/dismissals"])
      true
    rescue StandardError
      raise unless api("repos/#{@repo}/pulls/#{number}/reviews/#{id}")["state"] == "DISMISSED"

      false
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

    # The first red check or commit status on sha, or nil: what the cleanup dismisses a tree-verified approval for.
    def red_on(sha)
      ReleaseApproval.red_check(head_checks(sha)) || ReleaseApproval.red_status(head_statuses(sha))
    end

    # Whether the release App pushed sha to branch (ReleaseApproval.app_pushed?). A branch's activity is read once per process:
    # the commits judged were all pushed before it.
    def app_pushed?(sha, branch, slug)
      @activity ||= {}
      events = @activity[branch] ||= api("repos/#{@repo}/activity?ref=refs/heads/#{branch}&direction=asc&per_page=100", list: true)
      ReleaseApproval.app_pushed?(events, sha, branch, slug)
    end

    private

    def release_pr?(pr)
      pr.dig("head", "ref").to_s.match?(%r{\A(release|hotfix)/}) && pr.dig("base", "ref") == "main"
    end

    def release_reasons(number, pr, slug, sha)
      return ["#{pr.dig('head', 'ref')} into #{pr.dig('base', 'ref')} is not a release PR into main"] unless release_pr?(pr)

      branch = pr.dig("head", "ref")
      listed = nil
      # The stages in the read order (ReleaseApproval, "The read order").
      ReleaseApproval.first_refusal(
        lambda {
          listed, reason = commit_range(pr, sha)
          reason ? [reason] : []
        },
        lambda {
          next ["the PR: the PR has no commits"] if listed.empty?

          ReleaseApproval.judge_all(listed) { |raw| commit_judgement(raw, branch, slug, sha) }
                         .map { |r| "#{r[:sha][0, 12]}: #{r[:reason]}" }
        },
        -> { ReleaseApproval.green_refusals(head_checks(sha)) },
        -> { ReleaseApproval.status_refusals(head_statuses(sha)) }
      )
    end

    # The stages in the read order (ReleaseApproval, "The read order"): the shape on the PR object, the allow-list on the
    # pinned comparison, then the head's checks.
    def back_merge_reasons(number, pr, slug, sha)
      facts = nil
      ReleaseApproval.first_refusal(
        -> { ReleaseApproval.back_merge_shape(pr_own_facts(number, pr), release_app_slug: slug) },
        lambda {
          facts = pr_facts(number, pr, sha)
          ReleaseApproval.back_merge_policy(facts, release_app_slug: slug)
        },
        -> { ReleaseApproval.green_refusals(head_checks(sha)) },
        -> { ReleaseApproval.status_refusals(head_statuses(sha)) },
        -> { ReleaseApproval.pending_refusals(facts) }
      )
    end

    # The sync rule judges the PR's own facts (its shape) and recomputes the merge from git, so no comparison is read for
    # it. pr_facts also takes the head sha: the two-argument call raised on every sync PR, which only a test through the
    # Cli shows.
    # The stages in the read order (ReleaseApproval, "The read order"), as sync_refusals runs them: the head's checks are
    # read only once the recomputation accepted the merge.
    def sync_reasons(number, pr, slug, sha)
      own = nil
      ReleaseApproval.first_refusal(
        lambda {
          own = pr_own_facts(number, pr)
          ReleaseApproval.sync_shape(own, release_app_slug: slug)
        },
        -> { ReleaseApproval.verdict_refusals(sync_verdict(sha, pr.dig("base", "sha"))) },
        -> { ReleaseApproval.green_refusals(head_checks(sha)) },
        -> { ReleaseApproval.status_refusals(head_statuses(sha)) },
        -> { ReleaseApproval.pending_refusals(own) }
      )
    end

    # The recomputation, read from origin: the merge's parents must be the PR's base and a commit on main, and the
    # merge must be the one verify_sync builds from them. Nothing in the merge commit itself is trusted.
    def sync_verdict(commit, base)
      git = ReleaseMerge::Repo.new
      git.fetch_objects(commit, base, "+refs/heads/main:refs/remotes/origin/main")
      parents = git.parents_of(commit)
      return "the merge has #{parents.size} parents, not two" unless parents.size == 2
      return "the first parent is not the release head this PR is based on" unless parents[0] == base
      return "the second parent is not on main" unless git.ancestor?(parents[1], "origin/main")

      git.verify_sync(commit, release: base, main: parents[1])
    end


    # The forward rule on the head sha, with no side effect (check posts the empty-forward notice). The stages in the read
    # order (ReleaseApproval, "The read order"): each refusal the facts read so far decide comes before the next read. An
    # empty forward is named on the comparison, before the original, the checks or a diff is read, so a failed read
    # cannot stop the notice (review on #1558, round 9).
    # merged: the PR is a forward already merged into a release branch, judged again for its release PR. When the patch rule
    # refuses its change, the tree rule decides (tree_refusals, #1608): forward-auto.yml merges forwards the patch
    # rule cannot confirm (a binary change, other lines around the edit).
    def forward_judgement(number, pr, slug, sha, merged: false)
      facts = original = original_patch = checks = statuses = nil
      original_number = ReleaseApproval.original_number(pr.dig("head", "ref"))
      ReleaseApproval.first_refusal(
        -> { ReleaseApproval.forward_shape(pr_own_facts(number, pr), release_app_slug: slug) },
        lambda {
          facts = pr_facts(number, pr, sha)
          ReleaseApproval.forward_eligibility(facts, release_app_slug: slug)
        },
        lambda {
          branch = pr.dig("head", "ref")
          app_pushed?(sha, branch, slug) ? [] : ["the release App did not push the forward's head to #{branch}: a person judges it"]
        },
        lambda {
          original = original_metadata(original_number)
          ReleaseApproval.original_metadata_refusals(original, original_number)
        },
        lambda {
          original = original_reviews(original)
          ReleaseApproval.original_refusals(original, original_number)
        },
        # A red check is a refusal of its own, and an unfinished one is not (KeepsVerified), so the statuses are read before an
        # unfinished check decides: a red status beside it must be seen.
        lambda {
          checks = head_checks(sha)
          [ReleaseApproval.red_check(checks)].compact
        },
        lambda {
          statuses = head_statuses(sha)
          [ReleaseApproval.red_status(statuses)].compact
        },
        -> { ReleaseApproval.unfinished_refusals(checks, statuses) },
        lambda {
          refused = ReleaseApproval.first_refusal(
            lambda {
              original_patch = original_patch_of(original)
              ReleaseApproval.original_change_refusals(original_patch, facts[:base_ref], original_number)
            },
            -> { ReleaseApproval.forward_change_refusals(facts, raw(compare_path(facts[:base_sha], sha)), original_patch) },
            lambda {
              destinations = ReleaseApproval.kept_destinations(original_patch, facts[:base_ref])
              entries = destinations.to_h { |path| [path, [tree_entry(original[:merge], path), tree_entry(sha, path)]] }
              ReleaseApproval.destination_refusals(destinations, entries)
            }
          )
          next tree_refusals(original, facts[:base_ref], sha) if merged && refused.any?

          # Every stage before this one passed: the original's approval stands, and the checks and statuses are green.
          refused.map { |reason| ReleaseApproval::KeepsVerified.new(reason) }
        },
        -> { ReleaseApproval.pending_refusals(facts) }
      )
    end

    # The tree rule on a merged forward, from git objects pinned by SHA: the original's change applied to the forward commit's
    # parent gives the forward's tree. forward-approve.sh owns that rule (the one forward-auto.yml approves by), so it is
    # asked, not copied; the approval's text is never the evidence. An answer it could not reach raises.
    def tree_refusals(original, target, sha)
      out, status = Open3.capture2({ "HEAD_SHA" => sha, "MERGE_SHA" => original[:merge], "TARGET" => target, "FORWARD_FETCH" => "1" },
                                   FORWARD_SCRIPT, "verify", err: File::NULL)
      raise "forward-approve.sh verify exited #{status.exitstatus}" unless status.success?

      verdict = out.lines.last.to_s.strip
      verdict == "same" ? [] : ["the forward of ##{original[:number]} is not its change on the target: #{verdict}"]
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
      files = changed_files(entries)
      # The commits beyond the base commit: the count the forward rule needs (exactly one). The compare reports it whole, where
      # its commit list is capped; a missing count is nil and is refused.
      commit_count = compare["total_commits"]
      # The committer of the judged commit itself (the forward rule needs the release App's): the listed commit with this sha.
      listed = Array(compare["commits"]).find { |c| c["sha"] == sha }
      committer = listed && { login: listed.dig("committer", "login"), type: listed.dig("committer", "type"),
                              id: listed.dig("committer", "id"), email: listed.dig("commit", "committer", "email") }
      # Its parents, from the same listed commit (the forward rule needs exactly one); nil when it is not listed.
      parent_count = listed && listed["parents"].is_a?(Array) ? listed["parents"].size : nil
      # The lines each file adds and removes, which the forward's diff must account for (cut_file, #1595).
      line_counts = entries.to_h { |f| [f["filename"], [f["additions"], f["deletions"]]] }
      own.merge(files: files, line_counts: line_counts, incomplete: entries.size >= ReleaseApproval::COMPARE_FILE_CAP,
                commit_count: commit_count.is_a?(Integer) ? commit_count : nil, committer: committer, parent_count: parent_count)
    end

    # Every path a file listing names, both sides of a rename.
    def changed_files(entries)
      entries.flat_map { |f| [f["filename"], f["previous_filename"]].compact }
    end

    # The facts the PR object itself gives, with no further read: what back_merge_shape and forward_shape judge before
    # the comparison is read (review on #1558, round 29). A base commit that is not a SHA raises here, before any shape is
    # judged: Cli#check has already compared it with the listed base, so only a caller that passed none can meet one.
    def pr_own_facts(number, pr)
      base_sha = pr.dig("base", "sha").to_s
      raise "the base commit of ##{number} could not be read" unless base_sha.match?(/\A\h{40}\z/)

      { number: number, head_ref: pr.dig("head", "ref"), base_ref: pr.dig("base", "ref"), base_sha: base_sha,
        author: pr.dig("user", "login").to_s, draft: pr["draft"] == true, mergeable: pr["mergeable"], merged: !pr["merged_at"].nil? }
    end

    # The original fix, judged from its merge commit: the change is its merge against the merge's first parent, both
    # pinned by SHA (the merge commit of a merged PR does not move). Its reviews give the standing approval the forward
    # rule needs. An unmerged original has no change, so it is refused by the rule, not here. Three reads, each a stage of
    # forward_judgement (the read order): its PR object (original_metadata), its reviews (original_reviews), and, only
    # after the forward's checks, its merge's parent and patch (original_patch_of). So a refused original, or a forward
    # with a red check, is refused even when a later read fails, and a failed read of a qualifying one still fails the run
    # (review on #1558, rounds 27, 29 and 30).
    def original_metadata(number)
      pr = api("repos/#{@repo}/pulls/#{number}")
      bot = ReleaseApproval.bot_author?(pr.dig("user", "login"), pr.dig("user", "type"))
      { number: number, base_ref: pr.dig("base", "ref"), merged: !pr["merged_at"].nil?, bot: bot,
        author: pr.dig("user", "login"), merge: pr["merge_commit_sha"].to_s }
    end

    def original_reviews(original)
      reviews = api("repos/#{@repo}/pulls/#{original[:number]}/reviews", list: true)
      trusted, other = ReleaseApproval.standing_approvals(reviews, owner: owner, author: original[:author])
      original.merge(trusted: trusted, other: other)
    end

    def original_patch_of(original)
      merge = original[:merge]
      return "" unless merge.match?(/\A\h{40}\z/)

      parent = api("repos/#{@repo}/commits/#{merge}").dig("parents", 0, "sha").to_s
      raise "the parent of the merge of ##{original[:number]} could not be read" unless parent.match?(/\A\h{40}\z/)

      raw(compare_path(parent, merge))
    end

    # The [mode, type, object] git has for path (bytes) in commit's tree, or nil when it has none. One tree is read per
    # directory, not one recursive listing, which GitHub cuts on a large repository; a cut one raises, never reads as absent.
    def tree_entry(commit, path)
      tree = commit
      *directories, name = path.b.split("/")
      directories.each do |directory|
        found = tree_child(tree, directory)
        return nil unless found && found["type"] == "tree"

        tree = found.fetch("sha")
      end
      found = tree_child(tree, name)
      found && [found.fetch("mode"), found.fetch("type"), found.fetch("sha")]
    end

    def tree_child(tree, name)
      listing = api("repos/#{@repo}/git/trees/#{tree}")
      raise "the tree #{tree} was not listed whole" unless listing["truncated"] == false

      listing.fetch("tree").find { |entry| entry["path"].b == name }
    end

    # Every page of the check runs on the head: the endpoint returns 30 by default.
    def head_checks(sha)
      pages = api("repos/#{@repo}/commits/#{sha}/check-runs?per_page=100", list: true)
      runs = pages.flat_map { |page| page.fetch("check_runs", []) }
      checks = runs.map { |run| { name: run["name"], status: run["status"], conclusion: run["conclusion"] } }
      # A cancelled job's own record is read only when no other check is red: it could not change that verdict.
      return checks if ReleaseApproval.red_check(checks.reject { |check| check[:conclusion] == "cancelled" })

      checks.zip(runs).map { |check, run| check[:conclusion] == "cancelled" ? check.merge(never_started: never_started?(run)) : check }
    end

    # Whether a cancelled check run is a GitHub Actions job that never got a runner. The check run does not say; its job does
    # (one id for both): runner_id 0 and no steps. A job cancelled on its runner has both, and is red. So is a cancelled check of
    # another app, and a job whose record does not say: only what is known to have run nothing is not red.
    def never_started?(run)
      return false unless run.dig("app", "slug") == "github-actions" && run["id"].is_a?(Integer)

      job = api("repos/#{@repo}/actions/jobs/#{run['id']}")
      job["runner_id"] == 0 && job["steps"] == []
    end


    # Every page of the latest commit status of each context on the head. A page without the list raises, so an answer of another
    # shape is unjudged, never read as "no statuses".
    def head_statuses(sha)
      pages = api("repos/#{@repo}/commits/#{sha}/status?per_page=100", list: true)
      pages.flat_map { |page| page.fetch("statuses") }.map { |status| { context: status["context"], state: status["state"] } }
    end

    # The commits of the head being judged, read from immutable SHAs only: the range from the base commit this read
    # saw to expected_sha. The PR's commit listing and branch names are live views that a force-push can move
    # between two reads, so a commit from another head could join this set (H1 -> H2 -> H1). A range that the API
    # truncates (it lists at most 250 commits) is refused as incomplete, not judged on its first 250.
    # Returns [listed commits, nil], or [[], the refusal].
    def commit_range(pr, expected_sha)
      base_sha = pr.dig("base", "sha").to_s
      return [[], "the base commit is not known"] if base_sha.empty?

      range = api("repos/#{@repo}/compare/#{base_sha}...#{expected_sha}")
      listed = Array(range["commits"])
      total = range["total_commits"]
      return [[], "the commit set is incomplete: #{listed.size} of #{total.inspect} commits listed"] unless total.is_a?(Integer) && listed.size == total

      [listed, nil]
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
      read(["api", "-H", "Accept: application/vnd.github.diff", path]).b
    end

    # One commit of a release PR, judged in its stages (the read order): its files, its associated PRs, the reviews of those
    # merged into the branch. Returns [sha, refusal or nil]; a read that fails raises, and judge_all keeps another commit's
    # refusal over it.
    # head is the judged head, which what is not on develop is read against.
    def commit_judgement(raw, branch, slug, head)
      sha = raw.fetch("sha")
      commit = Commit.new(sha: sha, author: raw.dig("author", "login").to_s, prs: [], on_develop: -> { on_develop?(sha, head) },
                          app_pushed: -> { app_pushed?(sha, branch, slug) })
      # The commit object, every page of it followed to its end: each page carries its own part of the file list, so a bot
      # commit read from one page could hide a code file on a later one. A page without the list raises (unjudged).
      pages = api("repos/#{@repo}/commits/#{sha}?per_page=100", list: true)
      entries = pages.flat_map { |page| page.fetch("files") }
      # A rename lists its new path as filename and its old path as previous_filename: both count.
      commit.files = entries.flat_map { |f| [f["filename"], f["previous_filename"]].compact }
      commit.complete = entries.size < COMMIT_FILES_CAP
      listing = ReleaseApproval.listing_refusal(commit)
      return [sha, listing] if listing
      # A bot commit that changes only the release notes qualifies on its files alone, so its associated PRs and their reviews
      # are never read: a failed read there cannot fail a judgement the notes rule already settles (#1623).
      return [sha, nil] if ReleaseApproval.notes_commit?(commit, branch, slug)

      pulls = api("repos/#{@repo}/commits/#{sha}/pulls", list: true)
      commit.prs = pulls.map { |p| pull_request_shell(p) }
      association = ReleaseApproval.association_refusal(commit, branch: branch, release_app_slug: slug)
      return [sha, association] if association

      # The PRs that can make this commit a fix: those merged into the branch, and the one into develop that made the commit.
      counts = lambda do |p|
        (p.dig("base", "ref") == branch && !p["merged_at"].nil?) || ReleaseApproval.develop_merge?(pull_request_shell(p), sha, branch)
      end
      commit.prs = pulls.map { |p| counts.call(p) ? pull_request_facts(p) : pull_request_shell(p) }
      reason = ReleaseApproval.refusal_for(commit, branch: branch, release_app_slug: slug)
      # A commit nothing refused still has every associated PR's reviews read, so a failed read fails it closed (review on
      # #1558, round 12). They are read last: no other PR's review can change the verdict of this one.
      pulls.reject(&counts).each { |p| api("repos/#{@repo}/pulls/#{p.fetch('number')}/reviews", list: true) } unless reason
      [sha, reason]
    end

    # An associated PR by its base and merge state alone, before (or without) its reviews: never approved.
    def pull_request_shell(pr)
      PullRequest.new(number: pr["number"], base_ref: pr.dig("base", "ref"), merged: !pr["merged_at"].nil?, approved: false,
                      app_forward: nil, merge_sha: pr["merge_commit_sha"])
    end

    # Whether sha, a commit of the range that ends at head, is on develop (#1990). One comparison answers for the whole range:
    # the commits head has and develop's tip does not, both named by SHA. A commit of the range that is not among them is an
    # ancestor of that tip. A listing that is not whole cannot say so and raises. A failure is kept as well, so one broken read
    # is not made again for each of a hundred commits.
    def on_develop?(sha, head)
      @not_on_develop ||= {}
      missing = @not_on_develop[head] ||= begin
        tip = api("repos/#{@repo}/git/ref/heads/develop").dig("object", "sha").to_s
        raise "the tip of develop could not be read" unless tip.match?(/\A\h{40}\z/)

        beyond = api("repos/#{@repo}/compare/#{tip}...#{head}")
        listed = beyond.fetch("commits").map { |commit| commit.fetch("sha") }
        raise "the comparison with develop lists #{listed.size} of #{beyond['total_commits'].inspect} commits" unless listed.size == beyond["total_commits"]

        listed.to_set
      rescue StandardError => e
        e
      end
      raise missing if missing.is_a?(StandardError)

      !missing.include?(sha)
    end

    def pull_request_facts(pr)
      reviews = api("repos/#{@repo}/pulls/#{pr.fetch('number')}/reviews", list: true)
      trusted, other = ReleaseApproval.standing_approvals(reviews, owner: owner, author: pr.dig("user", "login"))
      # A fix (an ordinary PR) counts any standing approval, bots included: the rule the base branch has always applied,
      # restored at the owner's decision (the narrowing to people was reverted). A forward keeps the strict rule (owner or
      # CodeRabbit, and no other approver). A forward's original is judged on its own, in forward_judgement and
      # forward_refusals. A forward is the App's own (app_forward_pr?), not any PR whose branch has a forward's name.
      forward = ReleaseApproval.app_forward_pr?(head_ref: pr.dig("head", "ref"), head_repo: pr.dig("head", "repo", "full_name"),
                                                author: pr.dig("user", "login"), repo: @repo,
                                                release_app_slug: ENV["RELEASE_APP_SLUG"])
      approved = forward ? (trusted.positive? && other.zero?) : ReleaseApproval.approval_standing?(reviews)
      # The App's exception is read lazily (merged_fix?): an associated PR that never needs it is never read for it.
      PullRequest.new(number: pr["number"], base_ref: pr.dig("base", "ref"),
                      merged: !pr["merged_at"].nil?,
                      approved: approved, merge_sha: pr["merge_commit_sha"],
                      app_forward: -> { app_forward_approved?(pr, reviews) })
    end

    # The narrow exception for a forward's own approval (#1558 round 3). A forward into release/* or develop is approved by the
    # approver App, not by the owner or CodeRabbit, and the release rule must count that approval, or the release PR's
    # forward commits are refused and a person must judge a change the rules already passed. Nothing else is trusted:
    #   - the PR is the release App's forward/pr-N-to-release-X into release/X (or -to-develop into develop, #1990), and N's
    #     original stands as the owner's or CodeRabbit's fix (judged again below);
    #   - the approver's own last decisive review, by its exact login as a Bot, is an APPROVED one on the PR's head
    #     (a dismissal or a changes request after it voids it, and another bot's approval never counts);
    #   - the forward is judged again now against that head, with the forward rule: the review text is never the evidence.
    # APPROVER_LOGIN is the approver token's own identity (the workflow's app-slug), so no other bot is named.
    def app_forward_approved?(pr, reviews)
      approver = ENV["APPROVER_LOGIN"].to_s
      slug = ENV["RELEASE_APP_SLUG"]
      return false if approver.empty? || slug.to_s.empty?
      return false unless ReleaseApproval.forward_target?(pr.dig("base", "ref"))
      return false unless ReleaseApproval.app_forward_pr?(head_ref: pr.dig("head", "ref"), head_repo: pr.dig("head", "repo", "full_name"),
                                                          author: pr.dig("user", "login"), repo: @repo, release_app_slug: slug)

      head = pr.dig("head", "sha").to_s
      last = reviews.select { |r| r.dig("user", "login") == approver && ReleaseApproval::DECISIVE_REVIEWS.include?(r["state"]) }.last
      return false unless last && last["state"] == "APPROVED" && last["commit_id"] == head && last.dig("user", "type") == "Bot"

      # A merged forward was mergeable when it merged; GitHub may no longer report that, so it is not re-read.
      forward_judgement(pr.fetch("number"), pr.merge("mergeable" => true), slug, head, merged: true).empty?
    end

    # Lists are paginated and slurped into one array of pages, then flattened; a
    # single object is fetched as it is. Parsing whole pages never splices text.
    # The gh call, read whole. A nonzero exit raises, so a reply that is not a complete answer is never used as one.
    # stderr is read apart from the answer, to tell a transient failure (GhFailed); it is never shown.
    def gh(args)
      out, err, status = Open3.capture3("gh", *args)
      raise GhFailed.new(status.exitstatus, err.scrub) unless status.success?

      out
    end

    # A read, tried again on a transient failure only (#1584). Every read goes through here (api, raw) and no write does: a
    # repeated write can act twice. Any other failure, and one that outlasts the retries, raises: the run fails closed.
    def read(args)
      attempt = 0
      begin
        @runner.call(args)
      rescue GhFailed => e
        raise unless e.transient

        delay = READ_RETRY_DELAYS[attempt]
        raise RetriesExhausted, e.transient unless delay && wait(delay)

        attempt += 1
        retry
      end
    end

    # Waits, unless the wait would end after the step's deadline: then false, at once.
    def wait(seconds)
      return false if Time.now.to_i + seconds > @deadline

      @sleeper.call(seconds)
      true
    end

    def api(path, list: false)
      if list
        JSON.parse(read(["api", "--paginate", "--slurp", path])).flatten(1)
      else
        JSON.parse(read(["api", path]))
      end
    end
  end
end

if __FILE__ == $PROGRAM_NAME
  SHA_PATTERN = /\A\h{40}\z/
  # The class only: a message can carry a URL or a response body. Exhausted retries have a fixed text, which also goes to the
  # job summary (to_summary: false for check, whose stderr the workflow puts there itself).
  report_failure = lambda do |what, error, to_summary: true|
    exhausted = error.is_a?(ReleaseApproval::RetriesExhausted)
    text = "#{what}: #{exhausted ? error.message : error.class}"
    warn text
    summary = ENV["GITHUB_STEP_SUMMARY"].to_s
    File.open(summary, "a") { |file| file.puts "- #{text}" } if exhausted && to_summary && !summary.empty?
  end
  command, number, expected = ARGV
  if command == "dismiss"
    # `dismiss PR JUDGED_HEAD JUDGED_BASE_SHA JUDGED_BASE_REF refused|refused-keep-verified|clean`: see Cli#dismiss_approvals.
    judged_base = ARGV[3].to_s
    judged_ref = ARGV[4].to_s
    mode = ARGV[5]
    unless number&.match?(/\A\d+\z/) && expected&.match?(SHA_PATTERN) && judged_base.match?(SHA_PATTERN) &&
           ReleaseApproval.git_branch_name?(judged_ref) && %w[refused refused-keep-verified clean].include?(mode)
      warn "usage: release_approval.rb dismiss PR_NUMBER JUDGED_HEAD JUDGED_BASE_SHA JUDGED_BASE_REF refused|refused-keep-verified|clean"
      exit 2
    end
    begin
      dismissed = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO"))
                                      .dismiss_approvals(number, approver: ENV.fetch("APPROVER_LOGIN"), judged_head: expected,
                                                         judged_base: judged_base, judged_ref: judged_ref,
                                                         refused: mode != "clean", keep_verified: mode == "refused-keep-verified")
    rescue StandardError => e
      report_failure.call("could not dismiss the approvals on ##{number}", e)
      exit 2
    end
    puts "dismissed #{dismissed.size} approval(s) on ##{number}"
    exit 0
  end
  if command == "pushed"
    # `pushed BRANCH SHA`: whether the release App (RELEASE_APP_SLUG) pushed SHA to BRANCH, for forward-auto.yml (#1624).
    # exit 0: it did; 1: it did not; 2: it could not be read.
    unless ReleaseApproval.git_branch_name?(number.to_s) && expected&.match?(SHA_PATTERN)
      warn "usage: release_approval.rb pushed BRANCH SHA"
      exit 2
    end
    begin
      by_app = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).app_pushed?(expected, number, ENV["RELEASE_APP_SLUG"])
    rescue StandardError => e
      report_failure.call("could not read who pushed #{expected}", e)
      exit 2
    end
    exit(by_app ? 0 : 1)
  end
  if command == "red"
    unless number&.match?(SHA_PATTERN)
      warn "usage: release_approval.rb red HEAD_SHA"
      exit 2
    end
    begin
      red = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).red_on(number)
    rescue StandardError => e
      report_failure.call("could not read the checks of #{number[0, 12]}", e)
      exit 2
    end
    puts red if red
    exit(red ? 1 : 0)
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
      report_failure.call("could not read ##{number}", e)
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
      report_failure.call("could not read ##{number}", e)
      exit 2
    end
    puts state
    exit({ current: 0, head_moved: 1, base_moved: 3, not_open: 4 }.fetch(state))
  end
  unless command == "check" && number && expected&.match?(SHA_PATTERN) && ReleaseApproval.git_branch_name?(ARGV[3]) && ARGV[4].to_s.match?(SHA_PATTERN)
    warn "usage: release_approval.rb check PR_NUMBER HEAD_SHA BASE_REF BASE_SHA | owned PR_NUMBER HEAD_SHA | red HEAD_SHA | still ... | dismiss ..."
    exit 2
  end
  begin
    ok = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).check(number, expected, expected_base: ARGV[3], expected_base_sha: ARGV[4])
  rescue ReleaseApproval::CommentFailed => e
    warn e.message
    exit 2
  rescue StandardError => e
    report_failure.call("could not judge ##{number}", e, to_summary: false)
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
  if ok == :draft
    # Not a refusal: the caller dismisses clean (an approval the live target stands behind is kept), and a rerun of the PR's
    # checks once it is ready judges it.
    puts "draft: the PR was a draft when it was read; nothing was judged, approved or refused"
    exit 7
  end
  if ok == :pending
    # Not a refusal: the caller dismisses nothing for it, and the judgement is made again on a rerun of the PR's checks.
    puts "pending: GitHub has not computed the PR's merge; nothing was approved or refused"
    exit 6
  end
  if ok == :refused_keep_verified
    puts "not approvable: only the forward's change or an unfinished check is refused (see stderr)"
    exit 8
  end
  # Only true approves: a result this list does not know must never read as one.
  puts(ok == true ? "approvable" : "not approvable: a person judges the refused commits")
  exit(ok == true ? 0 : 1)
end
