# A production run replaced before it started, made visible (#885).
#
# Both production workflows share the `play-promote` concurrency group: the Sunday step (release-promote.yml)
# and the daily ramp (play-rollout-ramp.yml). Its members set `queue: max` (#1619), so a newer run no longer replaces
# one that waits. A waiting run is still cancelled without running a job when a person cancels it, when the queue is
# full (100), or when a run whose workflow has no `queue: max` (an older branch) joins the group.
# Nothing else says so. This module finds those runs and posts one comment per run on every open release
# issue, so a person sees the step did not happen and decides whether to re-run it. It never dispatches.
#
# Each production run calls this at its start. It only reads runs and writes comments on release issues; a
# failure to read or write is a warning and exits 0, so it never holds a release.
#
#   ruby fastlane/replaced_runs.rb     (GITHUB_REPOSITORY, GITHUB_RUN_ID, GH_TOKEN from the workflow)
require "json"
require "open3"
require "time"

module ReplacedRuns
  # release.yml's promote job is in the same group (#1518): a hotfix or a manual-merge promotion can be replaced
  # while it waits behind a ramp or the Sunday step, after the tag job already ran.
  WORKFLOWS = %w[release-promote.yml play-rollout-ramp.yml release.yml].freeze
  # How far back a cancelled run is still reported. A replaced run is noticed by the next production run,
  # which is at most a day away on the ramp's schedule.
  WINDOW = 3 * 24 * 60 * 60
  RELEASE_TITLE = /\ARelease \d+\.\d+\.\d+\z/
  SLUG = %r{\A[\w.-]+/[\w.-]+\z}

  # The titles release-promote.yml's run-name gives each mode (#1339 review). The runs API returns no dispatch
  # inputs, so the title is the only record on the run of whether a dispatch was going to act. A rename in the
  # workflow must change these too; release-scripts-test.sh checks that the run-name carries each one.
  TITLE_SCHEDULED = "Release promote".freeze
  TITLE_DISPATCH = "Release promote: dispatch".freeze
  TITLE_DRY_RUN = "Release promote: dry run".freeze
  TITLE_REHEARSAL = "Release promote: rehearsal".freeze
  EVENTS = %w[schedule workflow_dispatch].freeze

  # `event` and `title` come from the run listing; `promote_skipped` from its jobs (a rehearsal skips `promote`).
  # `promote_started` is release.yml's own signal: its tag job may have run while its promote job was replaced.
  Run = Struct.new(:id, :workflow, :conclusion, :created_at, :url, :started, :event, :title, :promote_skipped,
                   :promote_started, keyword_init: true)

  # The runs could not be read or written. The message says what, never a token or a URL with one.
  class Unreadable < StandardError; end

  # `gh` through the shell-free argv: returns [stdout, exit status]. Tests pass a fake.
  RUNNER = lambda do |*args|
    out, _err, status = Open3.capture3("gh", *args)
    [out, status.exitstatus]
  end

  # A run that was cancelled before any of its jobs started, within the window, is not the running one, and would
  # have acted (a production run, see `acting?`). A run cancelled after it started is not replaced; it ran (and its
  # own step decides what it left undone).
  module_function

  def replaced(runs, current_id:, now:)
    runs.select do |run|
      run.id != current_id && run.conclusion == "cancelled" && stopped_before_acting?(run) &&
        in_window?(run.created_at, now) && acting?(run.workflow, run.event, run.title)
    end
  end

  # Whether the run never reached the step that would have acted. release.yml is judged by its promote job, since
  # its tag job may already have run; the production workflows by any job (a skipped one, such as a rehearsal's
  # `rehearse`, does not count as started).
  def stopped_before_acting?(run)
    return false if run.promote_skipped
    return !run.promote_started if run.workflow == "release.yml"

    !run.started
  end

  # Inclusive: a run exactly WINDOW old is still reported.
  def in_window?(created_at, now)
    now >= created_at && now - created_at <= WINDOW
  end

  # Whether a run of `workflow` was going to change production, judged from the listing alone (#1339 review). The
  # ramp has no inputs, so each of its runs acts. A release-promote schedule acts; a dispatch acts only when its
  # title says so: a dry run and a rehearsal change nothing, and a dispatch from before the run-name has no mode on
  # record, so it is not called missed. Any other event is not a production run.
  def acting?(workflow, event, title)
    # A merge into main promotes (a hotfix straight to production, a release from beta) unless it is auto-release.
    return event == "pull_request" if workflow == "release.yml"
    return false unless EVENTS.include?(event)
    return true if workflow == "play-rollout-ramp.yml"
    return true if event == "schedule"

    title == TITLE_DISPATCH
  end

  # The comment for one replaced run. The marker first, so a later run can tell it was already posted.
  def marker(run_id)
    "<!-- replaced-run:#{run_id} -->"
  end

  def notice(run)
    "#{marker(run.id)}\n" \
      "A production run was cancelled before it started: #{run.workflow} run [##{run.id}](#{run.url}) was cancelled " \
      "before its production step began, by hand or because a newer run took its place in the production group. What it " \
      "was going to do (the Sunday merge and promotion, or the daily rollout raise) did not happen, and nothing was " \
      "retried. A person decides whether it is still due: a production dispatch is re-run with `gh workflow run`, a " \
      "merge's promotion is re-run by re-running the `approve-production` job of that run, which asks for the approval " \
      "again (the merge itself is not repeated). Nothing " \
      "is dispatched automatically."
  end

  # The replaced runs whose comment is not already in `bodies` (the release issue's comments).
  def pending(targets, bodies)
    targets.reject { |run| bodies.any? { |body| body.include?(marker(run.id)) } }
  end

  # Run in the workflow: reads the runs of both production workflows, then posts what is new.
  module Cli
    module_function

    # Returns the exit status. Warnings go to err and never fail the step.
    def run(repo:, current_id:, now:, gh:, out:, err:)
      raise Unreadable, "not a repository: #{repo.inspect}" unless SLUG.match?(repo.to_s)

      targets = ReplacedRuns.replaced(runs(repo, gh, now), current_id: current_id, now: now)
      if targets.empty?
        out.puts "no production run was replaced recently"
        return 0
      end

      issues = release_issues(repo, gh)
      if issues.empty?
        err.puts "::warning::#{targets.size} replaced production run(s) found, but no open release issue to record them on"
        return 0
      end
      issues.each do |number|
        bodies = comment_bodies(repo, number, gh)
        ReplacedRuns.pending(targets, bodies).each do |run|
          _out, code = gh.call("issue", "comment", number.to_s, "-R", repo, "--body", ReplacedRuns.notice(run))
          raise Unreadable, "gh exited #{code} posting on the release issue ##{number}" unless code.zero?

          out.puts "recorded #{run.workflow} run #{run.id} on the release issue ##{number}"
        end
      end
      0
    rescue Unreadable => e
      err.puts "::warning::replaced production runs not recorded: #{e.message}"
      0
    end

    # The production runs of both workflows that have completed within the window, as Run values, with whether any
    # job started. A run outside the window is dropped before its jobs are read (#1339 review): its jobs would cost a
    # call each, and a failed one would stop the recent notices. The boundary is inclusive, as in `replaced`.
    def runs(repo, gh, now)
      ReplacedRuns::WORKFLOWS.flat_map do |workflow|
        lines = call!(gh, "api", "--paginate", "repos/#{repo}/actions/workflows/#{workflow}/runs?status=completed&per_page=50",
                      "--jq", ".workflow_runs[]|{id,conclusion,created_at,html_url,event,display_title}")
        lines.filter_map do |line|
          row = JSON.parse(line)
          created = Time.iso8601(row.fetch("created_at"))
          # Judged from the listing before any jobs are read: an old run, or one that would not have acted (a dry
          # run, a rehearsal), costs no call.
          next unless ReplacedRuns.in_window?(created, now)
          next unless ReplacedRuns.acting?(workflow, row["event"], row["display_title"])

          jobs = row["conclusion"] == "cancelled" ? jobs(repo, row.fetch("id"), gh) : []
          ReplacedRuns::Run.new(id: row.fetch("id"), workflow: workflow, conclusion: row["conclusion"],
                                created_at: created, url: row["html_url"], event: row["event"],
                                title: row["display_title"], started: jobs.any? { |job| started_job?(job) },
                                promote_skipped: promote_skipped?(jobs),
                                promote_started: jobs.any? { |job| promote_began?(job) })
        end
      end
    rescue JSON::ParserError, KeyError, ArgumentError
      raise Unreadable, "an unreadable run listing"
    end

    # A cancelled run's jobs, read only when it is recent and would have acted, to keep the calls few. A job counts
    # as started when it has a start time and was not skipped: a production run skips its `rehearse` job, and GitHub
    # stamps that skipped job with started_at although it never ran (observed live, #1339 review).
    def jobs(repo, run_id, gh)
      call!(gh, "api", "--paginate", "repos/#{repo}/actions/runs/#{run_id}/jobs",
            "--jq", ".jobs[]|{name,started_at,conclusion,runner_id}").map { |line| JSON.parse(line) }
    end

    def started_job?(job)
      !job["started_at"].nil? && job["conclusion"] != "skipped"
    end

    # Whether the run was never going to promote: a rehearsal, or an auto-release merge. A promote that release.yml
    # skipped because its approval was cancelled while it waited (#1983) was due, so it does not count as skipped.
    def promote_skipped?(jobs)
      return false if jobs.any? { |job| job["name"] == "approve-production" && job["conclusion"] == "cancelled" }

      jobs.any? { |job| job["name"] == "promote" && job["conclusion"] == "skipped" }
    end

    # Whether a release.yml promote job began executing. The Jobs API gives a job a started_at even when it was
    # cancelled while still queued (CodeRabbit round 4, #1518; checked against 40 real cancelled jobs: started_at set,
    # runner_id null, no steps), so the timestamp alone cannot tell. A runner taking the job is what starts it.
    def promote_began?(job)
      job["name"] == "promote" && !job["runner_id"].nil? && job["conclusion"] != "skipped"
    end

    # Numbers of the open issues labelled release whose title is "Release X.Y.Z".
    def release_issues(repo, gh)
      lines = call!(gh, "api", "--paginate", "repos/#{repo}/issues?labels=release&state=open&per_page=100",
                    "--jq", ".[]|select(.pull_request|not)|{number,title}")
      lines.map { |line| JSON.parse(line) }
           .select { |issue| ReplacedRuns::RELEASE_TITLE.match?(issue["title"].to_s) }
           .map { |issue| issue.fetch("number") }
    end

    # Each comment body of an issue, as a string.
    def comment_bodies(repo, number, gh)
      call!(gh, "api", "--paginate", "repos/#{repo}/issues/#{number}/comments", "--jq", ".[]|.body|@json")
        .map { |line| JSON.parse(line) }
    end

    # The non-empty lines of a gh reply. A failed call is Unreadable, with gh's own text left out.
    def call!(gh, *args)
      out, code = gh.call(*args)
      raise Unreadable, "gh exited #{code} reading #{args[1]}" unless code.zero?

      out.lines.map(&:strip).reject(&:empty?)
    end
  end
end

if $PROGRAM_NAME == __FILE__
  exit ReplacedRuns::Cli.run(repo: ENV["GITHUB_REPOSITORY"], current_id: ENV["GITHUB_RUN_ID"].to_i,
                             now: Time.now.utc, gh: ReplacedRuns::RUNNER, out: $stdout, err: $stderr)
end
