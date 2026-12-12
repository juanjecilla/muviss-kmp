# The approval rule for a release PR into main (#1521, ADR 0030). A release PR may
# be approved by the approver App only when every commit on it is one of two things:
#
#   - a fix that was merged into the release branch through an approved PR (the
#     commit is that PR's squash or merge commit, and the PR's base is the branch);
#   - a bot commit of the release train: authored by the release App or
#     github-actions, touching only release notes and the changelog, and nothing else.
#
# Anything else refuses the approval, naming the commit, so a person judges it.
# Pure: the commit facts come from GitHub (see the CLI below), so the rule is
# table-tested without credentials (fastlane/test/release_approval_test.rb).
#
#   ruby fastlane/release_approval.rb check PR_NUMBER   approve (exit 0) or print the refusals (exit 1)
#
# Needs GH_REPO and GH_TOKEN for gh. The workflow (release-pr-approve.yml) mints the
# approver App's token and approves the PR's head SHA only when this says so.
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

  Commit = Struct.new(:sha, :author, :files, :prs, keyword_init: true)
  PullRequest = Struct.new(:number, :base_ref, :merged, :approved, keyword_init: true)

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
    return bot_refusal(commit, branch) if bot?(commit.author, release_app_slug)
    return nil if merged_fix?(commit, branch)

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

  # The gh-backed facts for one PR, then the rule. Prints each refusal to stderr.
  class Cli
    def initialize(repo:, runner: nil)
      @repo = repo
      @runner = runner || ->(args) { IO.popen(["gh", *args], err: [:child, :out], &:read) }
    end

    def check(number)
      pr = api("repos/#{@repo}/pulls/#{number}")
      branch = pr.fetch("head").fetch("ref")
      commits = api("repos/#{@repo}/pulls/#{number}/commits", list: true).map { |c| commit_facts(c) }
      refusals = ReleaseApproval.refusals(commits: commits, branch: branch, release_app_slug: ENV["RELEASE_APP_SLUG"])
      refusals.each { |r| warn "refused: #{r[:sha]&.[](0, 12) || 'the PR'}: #{r[:reason]}" }
      refusals.empty?
    end

    private

    def commit_facts(raw)
      sha = raw.fetch("sha")
      author = raw.dig("author", "login").to_s
      detail = api("repos/#{@repo}/commits/#{sha}")
      files = Array(detail["files"]).map { |f| f["filename"] }
      prs = api("repos/#{@repo}/commits/#{sha}/pulls", list: true).map { |p| pull_request_facts(p) }
      Commit.new(sha: sha, author: author, files: files, prs: prs)
    end

    def pull_request_facts(pr)
      reviews = api("repos/#{@repo}/pulls/#{pr.fetch('number')}/reviews", list: true)
      PullRequest.new(number: pr["number"], base_ref: pr.dig("base", "ref"),
                      merged: !pr["merged_at"].nil?,
                      approved: reviews.any? { |r| r["state"] == "APPROVED" })
    end

    # Lists are paginated and slurped into one array of pages, then flattened; a
    # single object is fetched as it is. Parsing whole pages never splices text.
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
  command, number = ARGV
  abort "usage: release_approval.rb check PR_NUMBER" unless command == "check" && number
  ok = ReleaseApproval::Cli.new(repo: ENV.fetch("GH_REPO")).check(number)
  puts(ok ? "approvable" : "not approvable: a person judges the refused commits")
  exit(ok ? 0 : 1)
end
