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
#   ruby fastlane/release_approval.rb check PR_NUMBER HEAD_SHA
#     exit 0: approvable on HEAD_SHA; exit 1: refused (the reasons are on stderr), including a head that moved
#       away from HEAD_SHA during the judgement (the run for the new head judges it);
#     exit 2: the judgement could not be made (an API error, or a usage error). Nothing is approved on any exit but 0.
#
# Back-merges and forward PRs are not judged here: they are refused by this command, and a person (or the
# bash rules in back-merge-auto.yml and forward-auto.yml) judges them.
#
# Needs GH_REPO and GH_TOKEN for gh. The workflow (release-pr-approve.yml) mints the approver App's token and
# approves the PR's head SHA only when this says so.
require "json"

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
  PullRequest = Struct.new(:number, :base_ref, :merged, :approved, keyword_init: true)

  # A check run this workflow starts itself is not waited for: the judgement is what it is deciding.
  OWN_CHECKS = ["approve"].freeze
  NOT_GREEN = %w[failure cancelled timed_out action_required startup_failure stale].freeze
  DECISIVE_REVIEWS = %w[APPROVED CHANGES_REQUESTED DISMISSED].freeze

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

  def merged_fix?(commit, branch)
    commit.prs.any? { |pr| pr.base_ref == branch && pr.merged && pr.approved }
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

  # The gh-backed facts for one release PR, then the rule. Every API call is a read; the only write is the approval
  # the workflow makes, after this returns 0.
  class Cli
    DISMISSAL_MESSAGE = "Dismissed by the release-approval rule (#1521): this approval is not for the PR's current head, " \
                        "or the rule no longer approves the PR."

    def initialize(repo:, runner: nil)
      @repo = repo
      @runner = runner || ->(args) { gh(args) }
    end

    # Judges the PR on expected_sha. Refuses, without judging further, when the PR's head is not expected_sha, and
    # again when the head moved while its commits and checks were read: only the head that was judged is approved.
    def check(number, expected_sha)
      pr = api("repos/#{@repo}/pulls/#{number}")
      return refuse("the head is #{pr.dig('head', 'sha')}, not #{expected_sha}; the run for that head judges it") \
        unless pr.dig("head", "sha") == expected_sha
      return refuse("#{pr.dig('head', 'ref')} into #{pr.dig('base', 'ref')} is not a release PR into main") \
        unless release_pr?(pr)

      slug = ENV["RELEASE_APP_SLUG"]
      reasons = []
      commits = commit_set(pr, expected_sha, reasons)
      reasons += ReleaseApproval.refusals(commits: commits, branch: pr.dig("head", "ref"), release_app_slug: slug)
                                .map { |r| "#{r[:sha]&.[](0, 12) || 'the PR'}: #{r[:reason]}" }
      reason = ReleaseApproval.checks_green?(head_checks(expected_sha))
      reasons << reason if reason
      moved = api("repos/#{@repo}/pulls/#{number}").dig("head", "sha")
      reasons << "the head moved to #{moved} during the judgement" unless moved == expected_sha
      reasons.each { |reason| warn "refused: #{reason}" }
      reasons.empty?
    end

    # Dismisses the approver App's APPROVED reviews on the PR whose commit is not keep (nil dismisses every one). The
    # Dismisses the approver App's APPROVED reviews that the live head does not stand behind. The live head is read
    # here, not trusted from the caller: a run judging an older head can finish after a newer head was approved, and
    # its cleanup must not remove that approval. Approvals on the live head stay, except when the judged head IS the
    # live head and was refused (then its own approval goes too). An unreadable live head raises, so nothing is removed
    # on a guess, and a dismissal that fails raises, so the caller fails.
    def dismiss_approvals(number, approver:, judged:, refused:)
      live = api("repos/#{@repo}/pulls/#{number}").dig("head", "sha")
      raise "the live head of ##{number} could not be read" unless live.is_a?(String) && live.match?(/\A\h{40}\z/)

      keep = refused && judged == live ? nil : live
      reviews = api("repos/#{@repo}/pulls/#{number}/reviews", list: true)
      stale = reviews.select do |review|
        review.dig("user", "login") == approver && review["state"] == "APPROVED" &&
          (keep.nil? || review["commit_id"] != keep)
      end
      stale.each do |review|
        @runner.call(["api", "-X", "PUT", "-f", "message=#{DISMISSAL_MESSAGE}",
                      "repos/#{@repo}/pulls/#{number}/reviews/#{review.fetch('id')}/dismissals"])
      end
      stale.map { |review| review.fetch("id") }
    end

    private

    def refuse(reason)
      warn "refused: #{reason}"
      false
    end

    def release_pr?(pr)
      pr.dig("head", "ref").to_s.match?(%r{\A(release|hotfix)/}) && pr.dig("base", "ref") == "main"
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
      PullRequest.new(number: pr["number"], base_ref: pr.dig("base", "ref"),
                      merged: !pr["merged_at"].nil?,
                      approved: ReleaseApproval.approval_standing?(reviews))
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
  command, number, expected = ARGV
  if command == "dismiss"
    # `dismiss PR JUDGED_SHA refused|clean`: see Cli#dismiss_approvals.
    refused = ARGV[3] == "refused"
    unless number&.match?(/\A\d+\z/) && expected&.match?(/\A\h{40}\z/) && %w[refused clean].include?(ARGV[3])
      warn "usage: release_approval.rb dismiss PR_NUMBER JUDGED_SHA refused|clean"
      exit 2
    end
    begin
      dismissed = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO"))
                                      .dismiss_approvals(number, approver: ENV.fetch("APPROVER_LOGIN"),
                                                         judged: expected, refused: refused)
    rescue StandardError => e
      # The class only: a message can carry a URL or a response body.
      warn "could not dismiss the approvals on ##{number}: #{e.class}"
      exit 2
    end
    puts "dismissed #{dismissed.size} approval(s) on ##{number}"
    exit 0
  end
  unless command == "check" && number && expected&.match?(/\A\h{40}\z/)
    warn "usage: release_approval.rb check PR_NUMBER HEAD_SHA"
    exit 2
  end
  begin
    ok = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).check(number, expected)
  rescue StandardError => e
    # The class only: a message can carry a URL or a response body.
    warn "could not judge ##{number}: #{e.class}"
    exit 2
  end
  puts(ok ? "approvable" : "not approvable: a person judges the refused commits")
  exit(ok ? 0 : 1)
end
