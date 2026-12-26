# Whether release.yml's approved promotion must stop because the staged production release was halted after the approval
# (owner's decision, 2026-12-26; #1983). A promotion approved after the halt still ships: the approver decided on it.
#
# Play records no halt time, so the order comes from two sources:
#   - The baseline: production as the approval job read it once it was approved. A release halted now and not halted in
#     it was halted after the approval, in the Play Console too.
#   - The baseline is read a minute or so after the approval, so a release halted in both may have been halted in
#     between. Then the times on GitHub decide: when the approval was given (the approval job's deployment stops
#     waiting) and when play-promote.yml's halts ran. A halt that ended at or after the approval refuses.
# Anything that cannot be read refuses. Nothing halted now asks GitHub nothing. What it cannot place is a halt in the
# Play Console between the approval and the baseline read: Play gives it no time and GitHub does not know of it.
#
#   ruby fastlane/approval_halt.rb BASELINE.json NOW.json   (GITHUB_REPOSITORY, GITHUB_RUN_ID, GITHUB_RUN_ATTEMPT, GH_TOKEN)
#     exit 0: the promotion may run; exit 1: halted after the approval; exit 2: usage, or something cannot be read.
require "json"
require "open3"
require "time"
require_relative "production_guard"

module ApprovalHalt
  # play-promote.yml's run-name: the runs API returns no dispatch inputs, so the title is the only record of the action.
  TITLE = "Play promote: ".freeze
  OTHER_ACTIONS = %w[promote rollout resume upload].freeze
  HALT_JOB = "promote-ungated".freeze
  APPROVAL_JOB = "approve-production".freeze
  WAITING = %w[waiting pending].freeze

  class Unreadable < StandardError; end

  RUNNER = lambda do |*args|
    out, _err, status = Open3.capture3("gh", *args)
    [out, status.exitstatus]
  end

  module_function

  # :clear, nothing is halted now; :after, it was not halted (or another release was) in the baseline; :same, the same
  # release is halted in both, so only the times can tell.
  def verdict(baseline, now)
    halted = halted_codes(now)
    return :clear if halted.nil?

    halted_codes(baseline) == halted ? :same : :after
  end

  def halted_codes(state)
    staged = state["staged"]
    staged["codes"].sort if staged && staged["status"] == ProductionGuard::HALTED
  end

  # A run that may be a halt: a title without a known action is not taken for another one.
  def maybe_halt?(title)
    !OTHER_ACTIONS.include?(title.to_s.delete_prefix(TITLE))
  end

  # Whether a halt job acted at or after `approved`. One no runner took did nothing; one that failed may have halted.
  def acted_since?(job, approved)
    return false unless job["name"] == HALT_JOB && job["runner_id"].to_i.positive?

    job["completed_at"].nil? || Time.iso8601(job["completed_at"]) >= approved
  end

  module Cli
    module_function

    def run(baseline_path, now_path, repo:, run_id:, attempt:, gh:, out:, err:)
      verdict = ApprovalHalt.verdict(state(baseline_path, "at the approval"), state(now_path, "now"))
      verdict = halted_since?(approved_at(repo, run_id, attempt, gh), repo, gh) ? :after : :before if verdict == :same
      if verdict == :after
        err.puts "::error::the staged production release was halted after this promotion was approved, so nothing is " \
                 "promoted. To ship over the halt, re-run the approve-production job of this run: it asks for a new approval."
        return 1
      end

      out.puts(verdict == :clear ? "no production release is halted" : "the production release was halted before the approval")
      0
    rescue Unreadable, JSON::ParserError, KeyError, ArgumentError, TypeError, SystemCallError => e
      err.puts "::error::could not tell whether production was halted after the approval " \
               "(#{e.is_a?(Unreadable) ? e.message : e.class}); the promotion is not run"
      2
    end

    def state(path, which)
      value = JSON.parse(File.read(path))
      raise Unreadable, "the production state #{which} is unreadable" unless ProductionGuard.readable?(value)

      value
    end

    # When the approval was given: the first status after `waiting` on the deployment of this attempt's approval job.
    # The job's own start is later, by as long as it waited for a runner.
    def approved_at(repo, run_id, attempt, gh)
      job = rows(gh, "repos/#{repo}/actions/runs/#{run_id}/attempts/#{attempt}/jobs?per_page=100", ".jobs[]|{id,name}")
            .find { |row| row["name"] == APPROVAL_JOB }
      raise Unreadable, "no approval job in this attempt" unless job

      link = "/actions/runs/#{run_id}/job/#{job.fetch('id')}"
      rows(gh, "repos/#{repo}/deployments?environment=production&per_page=50", ".[]|{id}", all: false).each do |deployment|
        given = rows(gh, "repos/#{repo}/deployments/#{deployment.fetch('id')}/statuses?per_page=100", ".[]|{state,created_at,log_url}")
                .select { |row| row["log_url"].to_s.end_with?(link) && !WAITING.include?(row["state"]) }
        return given.map { |row| Time.iso8601(row.fetch("created_at")) }.min unless given.empty?
      end
      raise Unreadable, "no approval time"
    end

    # Every run is listed, since a rerun keeps its creation date; only one that changed since the approval has its jobs
    # read, for all its attempts.
    def halted_since?(approved, repo, gh)
      rows(gh, "repos/#{repo}/actions/workflows/play-promote.yml/runs?per_page=100", ".workflow_runs[]|{id,display_title,updated_at,status}")
        .select { |run| ApprovalHalt.maybe_halt?(run["display_title"]) }
        .select { |run| run["status"] != "completed" || Time.iso8601(run.fetch("updated_at")) >= approved }
        .any? do |run|
          rows(gh, "repos/#{repo}/actions/runs/#{run.fetch('id')}/jobs?filter=all&per_page=100", ".jobs[]|{name,runner_id,completed_at}")
            .any? { |job| ApprovalHalt.acted_since?(job, approved) }
        end
    end

    def rows(gh, path, jq, all: true)
      out, code = gh.call("api", *("--paginate" if all), path, "--jq", jq)
      raise Unreadable, "gh exited #{code} reading #{path[%r{\Arepos/[^/]+/[^/]+/([\w/.-]+)}, 1]}" unless code.zero?

      out.lines.map(&:strip).reject(&:empty?).map { |line| JSON.parse(line) }
    end
  end
end

if $PROGRAM_NAME == __FILE__
  unless ARGV.size == 2
    warn "usage: approval_halt.rb BASELINE.json NOW.json"
    exit 2
  end
  exit ApprovalHalt::Cli.run(*ARGV, repo: ENV.fetch("GITHUB_REPOSITORY"), run_id: ENV.fetch("GITHUB_RUN_ID"),
                                    attempt: ENV.fetch("GITHUB_RUN_ATTEMPT"), gh: ApprovalHalt::RUNNER, out: $stdout, err: $stderr)
end
