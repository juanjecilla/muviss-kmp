# A production run replaced before it started, made visible (#885).
#
# Both production workflows share the `play-promote` concurrency group: the Sunday step (release-promote.yml)
# and the daily ramp (play-rollout-ramp.yml). GitHub keeps one pending run per group, so a newer run that
# queues replaces an older one that has not started, and the older one is cancelled without running a job.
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
  WORKFLOWS = %w[release-promote.yml play-rollout-ramp.yml].freeze
  # How far back a cancelled run is still reported. A replaced run is noticed by the next production run,
  # which is at most a day away on the ramp's schedule.
  WINDOW = 3 * 24 * 60 * 60
  RELEASE_TITLE = /\ARelease \d+\.\d+\.\d+\z/
  SLUG = %r{\A[\w.-]+/[\w.-]+\z}

  Run = Struct.new(:id, :workflow, :conclusion, :created_at, :url, :started, keyword_init: true)

  # The runs could not be read or written. The message says what, never a token or a URL with one.
  class Unreadable < StandardError; end

  # `gh` through the shell-free argv: returns [stdout, exit status]. Tests pass a fake.
  RUNNER = lambda do |*args|
    out, _err, status = Open3.capture3("gh", *args)
    [out, status.exitstatus]
  end

  # A run that was cancelled before any of its jobs started, within the window, and is not the running one.
  # A run cancelled after it started is not replaced; it ran (and its own step decides what it left undone).
  module_function

  def replaced(runs, current_id:, now:)
    runs.select do |run|
      run.id != current_id && run.conclusion == "cancelled" && !run.started &&
        now >= run.created_at && now - run.created_at <= WINDOW
    end
  end

  # The comment for one replaced run. The marker first, so a later run can tell it was already posted.
  def marker(run_id)
    "<!-- replaced-run:#{run_id} -->"
  end

  def notice(run)
    "#{marker(run.id)}\n" \
      "A production run was replaced before it started: #{run.workflow} run [##{run.id}](#{run.url}) was cancelled " \
      "before any job began. GitHub keeps one pending run per production group, so a newer run replaced it. What it " \
      "was going to do (the Sunday merge and promotion, or the daily rollout raise) did not happen, and nothing was " \
      "retried. A person decides whether it is still due and re-runs it with `gh workflow run`. Nothing is " \
      "dispatched automatically. A cancellation by hand, rather than a replacement, reads the same way."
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
                      "--jq", ".workflow_runs[]|{id,conclusion,created_at,html_url}")
        lines.filter_map do |line|
          row = JSON.parse(line)
          created = Time.iso8601(row.fetch("created_at"))
          next unless now >= created && now - created <= ReplacedRuns::WINDOW

          started = row["conclusion"] == "cancelled" && started?(repo, row.fetch("id"), gh)
          ReplacedRuns::Run.new(id: row.fetch("id"), workflow: workflow, conclusion: row["conclusion"],
                                created_at: created, url: row["html_url"], started: started)
        end
      end
    rescue JSON::ParserError, KeyError, ArgumentError
      raise Unreadable, "an unreadable run listing"
    end

    # A cancelled run is asked for its jobs only when it is recent, to keep the calls few. A job counts as started
    # when it has a start time and was not skipped: a production run with no rehearsal skips its `rehearse` job, and
    # GitHub may stamp that job with started_at although it never ran (#1339 review).
    def started?(repo, run_id, gh)
      jobs = call!(gh, "api", "--paginate", "repos/#{repo}/actions/runs/#{run_id}/jobs",
                   "--jq", ".jobs[]|{started_at,conclusion}")
      jobs.map { |line| JSON.parse(line) }.any? { |job| !job["started_at"].nil? && job["conclusion"] != "skipped" }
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
